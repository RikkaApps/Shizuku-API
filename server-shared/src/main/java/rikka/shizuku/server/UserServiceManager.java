package rikka.shizuku.server;

import static rikka.shizuku.ShizukuApiConstants.USER_SERVICE_ARG_COMPONENT;
import static rikka.shizuku.ShizukuApiConstants.USER_SERVICE_ARG_DAEMON;
import static rikka.shizuku.ShizukuApiConstants.USER_SERVICE_ARG_DEBUGGABLE;
import static rikka.shizuku.ShizukuApiConstants.USER_SERVICE_ARG_NO_CREATE;
import static rikka.shizuku.ShizukuApiConstants.USER_SERVICE_ARG_PROCESS_NAME;
import static rikka.shizuku.ShizukuApiConstants.USER_SERVICE_ARG_REMOVE;
import static rikka.shizuku.ShizukuApiConstants.USER_SERVICE_ARG_TAG;
import static rikka.shizuku.ShizukuApiConstants.USER_SERVICE_ARG_USE_32_BIT_APP_PROCESS;
import static rikka.shizuku.ShizukuApiConstants.USER_SERVICE_ARG_VERSION_CODE;

import android.annotation.SuppressLint;
import android.content.ComponentName;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.text.format.DateUtils;
import android.util.ArrayMap;

import java.io.File;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

import moe.shizuku.server.IShizukuServiceConnection;
import rikka.hidden.compat.PackageManagerApis;
import rikka.shizuku.ShizukuApiConstants;
import rikka.shizuku.server.util.ProcessTree;
import rikka.shizuku.server.util.HandlerUtil;
import rikka.shizuku.server.util.AbiUtil;
import rikka.shizuku.server.util.Logger;
import rikka.shizuku.server.util.UserHandleCompat;

public abstract class UserServiceManager {

    protected static final Logger LOGGER = new Logger("UserServiceManager");

    private final Executor executor = Executors.newSingleThreadExecutor();
    private final Map<String, UserServiceRecord> userServiceRecords = Collections.synchronizedMap(new ArrayMap<>());
    private final Map<String, List<UserServiceRecord>> packageUserServiceRecords = Collections.synchronizedMap(new ArrayMap<>());

    public UserServiceManager() {
    }

    /**
     * The package, or null. A server whose platform changed the call (Android 17) looks it up
     * here with its own way of asking.
     */
    @SuppressLint("UnsafeOptInUsageError")
    protected PackageInfo getPackageInfo(String packageName, long flags, int userId) {
        return PackageManagerApis.getPackageInfoNoThrow(packageName, flags, userId);
    }

    public PackageInfo ensureCallingPackageForUserService(String packageName, int appId, int userId) {
        PackageInfo packageInfo = getPackageInfo(packageName, 0x00002000 /*PackageManager.MATCH_UNINSTALLED_PACKAGES*/, userId);
        if (packageInfo == null || packageInfo.applicationInfo == null) {
            throw new SecurityException("unable to find package " + packageName);
        }

        if (UserHandleCompat.getAppId(packageInfo.applicationInfo.uid) != appId) {
            throw new SecurityException("package " + packageName + " is not owned by " + appId);
        }
        return packageInfo;
    }

    /**
     * A null check that stays in a minified build: the manager's R8 rules may take away a call to
     * Objects.requireNonNull whose result is unused, and these guard what apps send.
     */
    private static void checkNotNull(Object value, String message) {
        if (value == null) {
            throw new IllegalArgumentException(message);
        }
    }

    /**
     * The key of a service. The user is part of it: the same package in a work profile is another
     * app, with another uid and its own services.
     */
    private static String serviceKey(int userId, String packageName, String tag, String className) {
        return packageKey(userId, packageName) + ":" + (tag != null ? tag : className);
    }

    private static String packageKey(int userId, String packageName) {
        return userId + ":" + packageName;
    }

    public int removeUserService(IShizukuServiceConnection conn, Bundle options) {
        checkNotNull(options, "options is null");
        ComponentName componentName = Objects.requireNonNull(options.getParcelable(USER_SERVICE_ARG_COMPONENT), "component is null");

        int uid = Binder.getCallingUid();
        int appId = UserHandleCompat.getAppId(uid);
        int userId = UserHandleCompat.getUserId(uid);

        String packageName = componentName.getPackageName();
        ensureCallingPackageForUserService(packageName, appId, userId);

        String className = Objects.requireNonNull(componentName.getClassName(), "class is null");
        String tag = options.getString(USER_SERVICE_ARG_TAG);
        String key = serviceKey(userId, packageName, tag, className);

        // API < 13.1.4 will not send USER_SERVICE_ARG_REMOVE, true by default
        boolean remove = true;
        if (options.containsKey(USER_SERVICE_ARG_REMOVE)) {
            remove = options.getBoolean(USER_SERVICE_ARG_REMOVE);
        }

        synchronized (this) {
            UserServiceRecord record = getUserServiceRecordLocked(key);
            if (record == null) return 1;
            if (remove) {
                removeUserServiceLocked(record);
            } else if (conn != null) {
                record.callbacks.unregister(conn);
                // The last connection of a service that runs only for its connections: with none
                // left, no death would ever end it, and it ran on until the server did.
                if (record.isUnused()) {
                    removeUserServiceLocked(record);
                }
            }
        }
        return 0;
    }

    private void removeUserServiceLocked(UserServiceRecord record) {
        if (userServiceRecords.values().remove(record)) {
            Iterator<List<UserServiceRecord>> lists = packageUserServiceRecords.values().iterator();
            while (lists.hasNext()) {
                List<UserServiceRecord> list = lists.next();
                list.remove(record);
                if (list.isEmpty()) {
                    lists.remove();
                }
            }
            record.destroy();
            onUserServiceRecordRemoved(record);
        }
    }

    public int addUserService(IShizukuServiceConnection conn, Bundle options, int callingApiVersion) {
        checkNotNull(conn, "connection is null");
        checkNotNull(options, "options is null");

        int uid = Binder.getCallingUid();
        int appId = UserHandleCompat.getAppId(uid);
        int userId = UserHandleCompat.getUserId(uid);

        ComponentName componentName = Objects.requireNonNull(options.getParcelable(USER_SERVICE_ARG_COMPONENT), "component is null");
        String packageName = Objects.requireNonNull(componentName.getPackageName(), "package is null");
        PackageInfo packageInfo = ensureCallingPackageForUserService(packageName, appId, userId);

        String className = Objects.requireNonNull(componentName.getClassName(), "class is null");
        String sourceDir = Objects.requireNonNull(packageInfo.applicationInfo.sourceDir, "apk path is null");

        int versionCode = options.getInt(USER_SERVICE_ARG_VERSION_CODE, 1);
        String tag = options.getString(USER_SERVICE_ARG_TAG);
        String processNameSuffix = options.getString(USER_SERVICE_ARG_PROCESS_NAME);
        // Only for an app that is debuggable itself: the debugger's port of its service runs any
        // code with the server's privileges, which no released app needs to open.
        boolean debug = options.getBoolean(USER_SERVICE_ARG_DEBUGGABLE, false)
                && (packageInfo.applicationInfo.flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
        boolean noCreate = options.getBoolean(USER_SERVICE_ARG_NO_CREATE, false);
        boolean daemon = options.getBoolean(USER_SERVICE_ARG_DAEMON, true);
        boolean use32Bits = options.getBoolean(USER_SERVICE_ARG_USE_32_BIT_APP_PROCESS, false);
        String key = serviceKey(userId, packageName, tag, className);

        synchronized (this) {
            UserServiceRecord record = getUserServiceRecordLocked(key);
            if (noCreate) {
                if (record != null) {
                    record.callbacks.register(conn);

                    if (record.service != null && record.service.isBinderAlive()) {
                        record.broadcastBinderReceived();

                        if (callingApiVersion >= 13) {
                            return record.versionCode;
                        } else {
                            return 0;
                        }
                    }
                }

                if (callingApiVersion >= 13) {
                    return -1;
                } else {
                    return 1;
                }
            } else {
                UserServiceRecord newRecord = createUserServiceRecordIfNeededLocked(record, key, userId, versionCode, daemon, packageInfo);
                newRecord.callbacks.register(conn);

                if (newRecord.service != null && newRecord.service.isBinderAlive()) {
                    newRecord.broadcastBinderReceived();
                } else if (!newRecord.starting) {
                    newRecord.setStartingTimeout(DateUtils.SECOND_IN_MILLIS * 30);

                    Runnable runnable = () -> startUserService(newRecord, key, newRecord.token, packageName, className, processNameSuffix, uid, use32Bits, debug);
                    executor.execute(runnable);
                    return 0;
                }
                return 0;
            }
        }
    }

    private UserServiceRecord getUserServiceRecordLocked(String key) {
        return userServiceRecords.get(key);
    }

    private UserServiceRecord createUserServiceRecordIfNeededLocked(
            UserServiceRecord record, String key, int userId, int versionCode, boolean daemon, PackageInfo packageInfo) {

        if (record != null) {
            if (record.versionCode != versionCode) {
                LOGGER.v("Remove service record %s (%s) because version code not matched (old=%d, new=%d)", key, record.logId(), record.versionCode, versionCode);
            } else if (!record.starting && (record.service == null || !record.service.isBinderAlive())) {
                LOGGER.v("Service in record %s (%s) is dead", key, record.logId());
            } else {
                LOGGER.i("Found existing service record %s (%s)", key, record.logId());

                if (record.daemon != daemon) {
                    record.setDaemon(daemon);
                }
                return record;
            }

            removeUserServiceLocked(record);
        }

        record = new UserServiceRecord(versionCode, daemon, userId, packageInfo.packageName) {

            @Override
            public void removeSelf() {
                synchronized (UserServiceManager.this) {
                    removeUserServiceLocked(this);
                }
            }

            @Override
            protected void removeSelfNotStarted() {
                // Under the lock a service attaches under, and connections are added under: one
                // that came at the last moment stays, and nobody is told twice.
                synchronized (UserServiceManager.this) {
                    if (service != null || destroyed) {
                        return;
                    }
                    super.removeSelfNotStarted();
                }
            }

            @Override
            protected void removeSelfIfUnused() {
                // Asked again under the lock that a new connection is registered under: one that
                // arrived since the last one died keeps the service.
                synchronized (UserServiceManager.this) {
                    if (isUnused()) {
                        removeUserServiceLocked(this);
                    }
                }
            }
        };

        String packageKey = packageKey(userId, packageInfo.packageName);
        List<UserServiceRecord> list = packageUserServiceRecords.get(packageKey);
        if (list == null) {
            list = Collections.synchronizedList(new ArrayList<>());
            packageUserServiceRecords.put(packageKey, list);
        }
        list.add(record);

        onUserServiceRecordCreated(record, packageInfo);

        userServiceRecords.put(key, record);
        LOGGER.i("New service record %s (%s): version=%d, daemon=%s, apk=%s", key, record.logId(), versionCode, Boolean.toString(daemon), packageInfo.applicationInfo.sourceDir);
        return record;
    }

    private void startUserService(
            UserServiceRecord record, String key, String token, String packageName,
            String classname, String processNameSuffix, int callingUid, boolean use32Bits, boolean debug) {

        LOGGER.v("Starting process for service record %s (%s)...", key, record.logId());

        java.lang.Process process = null;
        try {
            // Queued before a revoke, a removal or its timeout took the record away: nothing
            // would end a process started now, which would run the app's code with the server's
            // privileges after it lost them.
            synchronized (this) {
                if (record.destroyed) {
                    LOGGER.i("Service record %s (%s) was removed before it started", key, record.logId());
                    return;
                }
            }
            // Inside the try: what it throws would otherwise end the whole server, since nothing
            // catches it on the executor's thread.
            ProcessBuilder builder = newUserServiceProcess(record, key, packageName, classname, processNameSuffix, callingUid, use32Bits && AbiUtil.has32Bit(), debug);
            File devNull = new File("/dev/null");
            // Marked with its app, as every process started for one (see ProcessTree.OWNER_ENV).
            builder.environment().put(ProcessTree.OWNER_ENV, String.valueOf(callingUid));
            process = builder
                    .redirectOutput(devNull)
                    .redirectError(devNull)
                    .start();
            int pid = pidOf(process);
            // Published under the lock the record is removed under: removed while the process
            // was starting, it never saw the process, which is ended here before it is given its
            // token, so the app's code is never loaded.
            synchronized (this) {
                if (record.destroyed) {
                    LOGGER.i("Service record %s (%s) was removed while it started; ending pid %d", key, record.logId(), pid);
                    if (pid > 0) {
                        ProcessTree.kill(pid);
                    }
                    process.destroy();
                    return;
                }
                record.startedPid = pid;
                record.startedProcess = process;
            }
            // The token goes through the process's input, read once and closed: on its command
            // line, any process could read it from /proc while the service was starting, and
            // attach its own binder in its place.
            try (OutputStream os = process.getOutputStream()) {
                os.write((token + "\n").getBytes());
            }
            watchStart(record, process);
        } catch (Throwable e) {
            if (process != null) {
                process.destroy();
            }
            LOGGER.w(e, "Failed to start user service %s (%s)", key, record.logId());
            record.removeSelfNotStarted();
        }
    }

    /** How often a process that has not attached its service yet is looked at. */
    private static final long START_WATCH_INTERVAL_MS = 200;

    /**
     * Until [record]'s service attaches or its time is up, looks whether [process] still runs. One
     * that ended, as its class is missing or its constructor threw, attaches nothing: kept, the
     * record answered every new bind for the rest of that time, with no process started for it.
     */
    private static void watchStart(UserServiceRecord record, java.lang.Process process) {
        Thread thread = new Thread(() -> {
            while (record.starting && !record.destroyed) {
                try {
                    int code = process.exitValue();
                    LOGGER.w("Process of service record %s ended with %d before it attached", record.logId(), code);
                    record.removeSelfNotStarted();
                    return;
                } catch (IllegalThreadStateException e) {
                    // Still running.
                }
                try {
                    Thread.sleep(START_WATCH_INTERVAL_MS);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }, "user-service-start-" + record.logId());
        thread.setDaemon(true);
        thread.start();
    }

    /**
     * The service's process, run as it is, with no shell in between: what it is given is its
     * arguments as they are, never a command line to be parsed. Without the token, which
     * [startUserService] writes to the process's input.
     */
    public abstract ProcessBuilder newUserServiceProcess(
            UserServiceRecord record, String key, String packageName,
            String classname, String processNameSuffix, int callingUid, boolean use32Bits, boolean debug);

    /** The pid of [process], or -1 when it can't be read. */
    private static int pidOf(java.lang.Process process) {
        try {
            java.lang.reflect.Field field = process.getClass().getDeclaredField("pid");
            field.setAccessible(true);
            return field.getInt(process);
        } catch (Throwable tr) {
            LOGGER.w(tr, "pid of %s", process);
            return -1;
        }
    }

    private void destroyOrphanBinder(IBinder binder, int pid) {
        // As for a record's service, without waiting on it: the caller is a binder thread, and
        // for the manager, the one thread that attaches every app's services.
        // Only for a process the server started for an app: anything else of the server's uid
        // could attach a binder here that never answers, and keep a thread for each.
        if (pid <= 0 || !ProcessTree.isStartedForApp(pid)) {
            LOGGER.w("Orphaned user service from pid %d, which the server did not start: not asked to stop", pid);
            return;
        }
        UserServiceDestroyer.destroy(binder, pid, "Orphaned user service");
    }

    public void attachUserService(IBinder binder, Bundle options) {
        checkNotNull(binder, "binder is null");
        checkNotNull(options, "options is null");
        String token = Objects.requireNonNull(options.getString(ShizukuApiConstants.USER_SERVICE_ARG_TOKEN), "token is null");

        boolean orphan = false;
        boolean replay = false;
        boolean wrongPid = false;
        synchronized (this) {
            Map.Entry<String, UserServiceRecord> entry = null;
            for (Map.Entry<String, UserServiceRecord> e : userServiceRecords.entrySet()) {
                if (e.getValue().token.equals(token)) {
                    entry = e;
                    break;
                }
            }
            if (entry == null) {
                orphan = true;
            } else if (entry.getValue().service != null) {
                // A token is good for one attach, that of the process started for it. Taken
                // again, the binder its app is connected to would be replaced by the caller's.
                replay = true;
            } else if (entry.getValue().startedPid > 0
                    && options.getInt(ShizukuApiConstants.USER_SERVICE_ARG_PID, -1) != entry.getValue().startedPid) {
                // Only from the process started for it: one that got the token some other way
                // is not the service.
                wrongPid = true;
            } else {
                LOGGER.v("Received binder for service record %s", entry.getValue().logId());
                entry.getValue().pid = options.getInt(ShizukuApiConstants.USER_SERVICE_ARG_PID, -1);
                entry.getValue().startedProcess = null;
                entry.getValue().setBinder(binder);
            }
        }
        if (wrongPid) {
            LOGGER.w("Received binder for a service record from pid %d, not the one started for it, refused",
                    options.getInt(ShizukuApiConstants.USER_SERVICE_ARG_PID, -1));
            throw new SecurityException("Not the process started for this user service");
        }
        if (replay) {
            LOGGER.w("Received a second binder for a service record that has one, refused");
            throw new IllegalStateException("User service token already used");
        }
        if (orphan) {
            LOGGER.w("Received binder for an unknown or expired token; destroying the attaching service");
            destroyOrphanBinder(binder, options.getInt(ShizukuApiConstants.USER_SERVICE_ARG_PID, -1));
            // For the caller to tell: what attached was refused, not taken.
            throw new IllegalArgumentException("Unknown or expired user service token");
        }
    }

    public void onUserServiceRecordCreated(UserServiceRecord record, PackageInfo packageInfo) {

    }

    public void onUserServiceRecordRemoved(UserServiceRecord record) {

    }

    public void removeUserServicesForPackage(int userId, String packageName) {
        List<UserServiceRecord> snapshot;
        synchronized (this) {
            List<UserServiceRecord> list = packageUserServiceRecords.remove(packageKey(userId, packageName));
            snapshot = list != null ? new ArrayList<>(list) : null;
        }
        if (snapshot != null) {
            for (UserServiceRecord record : snapshot) {
                record.removeSelf();
                LOGGER.i("Remove user service %s for package %s of user %d", record.logId(), packageName, userId);
            }
        }
    }

}
