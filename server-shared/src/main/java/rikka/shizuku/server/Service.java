package rikka.shizuku.server;

import android.content.ComponentName;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.SELinux;
import android.os.SystemProperties;
import android.system.Os;

import androidx.annotation.CallSuper;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;

import moe.shizuku.server.IRemoteProcess;
import moe.shizuku.server.IShizukuApplication;
import moe.shizuku.server.IShizukuService;
import moe.shizuku.server.IShizukuServiceConnection;
import rikka.hidden.compat.PermissionManagerApis;
import rikka.rish.RishConfig;
import rikka.rish.RishService;
import rikka.shizuku.ShizukuApiConstants;
import rikka.shizuku.server.api.RemoteProcessHolder;
import rikka.shizuku.server.util.Logger;
import rikka.shizuku.server.util.OsUtils;
import rikka.shizuku.server.util.ProcessTree;
import rikka.shizuku.server.util.UserHandleCompat;

public abstract class Service<
        UserServiceMgr extends UserServiceManager,
        ClientMgr extends ClientManager<ConfigMgr>,
        ConfigMgr extends ConfigManager> extends IShizukuService.Stub {

    private final UserServiceMgr userServiceManager;
    private final ConfigMgr configManager;
    private final ClientMgr clientManager;
    private final RishService rishService;

    protected static final Logger LOGGER = new Logger("Service");

    public Service() {
        RishConfig.init(ShizukuApiConstants.BINDER_DESCRIPTOR, 30000);

        userServiceManager = onCreateUserServiceManager();
        configManager = onCreateConfigManager();
        clientManager = onCreateClientManager();
        rishService = new RishService() {

            @Override
            public void enforceCallingPermission(String func) {
                Service.this.enforceCallingPermission(func);
            }

            @Override
            protected String[] onCreateEnv(String[] env, int uid) {
                return ProcessTree.withOwner(env, uid);
            }
        };
    }

    public abstract UserServiceMgr onCreateUserServiceManager();

    public abstract ClientMgr onCreateClientManager();

    public abstract ConfigMgr onCreateConfigManager();

    public final UserServiceMgr getUserServiceManager() {
        return userServiceManager;
    }

    public final ClientMgr getClientManager() {
        return clientManager;
    }

    public ConfigMgr getConfigManager() {
        return configManager;
    }

    public boolean checkCallerManagerPermission(String func, int callingUid, int callingPid) {
        return false;
    }

    public final void enforceManagerPermission(String func) {
        int callingUid = Binder.getCallingUid();
        int callingPid = Binder.getCallingPid();

        if (callingPid == Os.getpid()) {
            return;
        }

        if (checkCallerManagerPermission(func, callingUid, callingPid)) {
            return;
        }

        String msg = "Permission Denial: " + func + " from pid="
                + Binder.getCallingPid()
                + " is not manager ";
        LOGGER.w(msg);
        throw new SecurityException(msg);
    }

    public boolean checkCallerPermission(String func, int callingUid, int callingPid, @Nullable ClientRecord clientRecord) {
        return false;
    }

    public final void enforceCallingPermission(String func) {
        enforceCallingPermissionForClient(func);
    }

    /**
     * Checks the caller as [enforceCallingPermission] does, and returns its client record, or
     * null when it has none, so that a caller which needs the record does not look it up again.
     */
    @Nullable
    private ClientRecord enforceCallingPermissionForClient(String func) {
        int callingUid = Binder.getCallingUid();
        int callingPid = Binder.getCallingPid();

        ClientRecord clientRecord = clientManager.findClient(callingUid, callingPid);

        if (callingUid == OsUtils.getUid()) {
            return clientRecord;
        }

        if (checkCallerPermission(func, callingUid, callingPid, clientRecord)) {
            return clientRecord;
        }

        if (clientRecord == null) {
            String msg = "Permission Denial: " + func + " from pid="
                    + Binder.getCallingPid()
                    + " is not an attached client";
            LOGGER.w(msg);
            throw new SecurityException(msg);
        }

        if (!clientRecord.allowed) {
            String msg = "Permission Denial: " + func + " from pid="
                    + Binder.getCallingPid()
                    + " requires permission";
            LOGGER.w(msg);
            throw new SecurityException(msg);
        }
        return clientRecord;
    }

    public final void transactRemote(Parcel data, Parcel reply, int flags) throws RemoteException {
        ClientRecord clientRecord = enforceCallingPermissionForClient("transactRemote");

        IBinder targetBinder = data.readStrongBinder();
        int targetCode = data.readInt();
        int targetFlags;

        int callingUid = Binder.getCallingUid();
        int callingPid = Binder.getCallingPid();

        if (clientRecord != null && clientRecord.apiVersion >= 13) {
            targetFlags = data.readInt();
        } else {
            targetFlags = flags;
        }

        if (targetBinder == null) {
            throw new RemoteException("target binder is null");
        }
        // A binder of this process comes back as the object itself, and a call to it would run
        // here as the server, past every check on who calls: forwarding is for other processes.
        if (targetBinder instanceof Binder) {
            LOGGER.w("transactRemote to a binder of the server itself refused, from uid=%d pid=%d", callingUid, callingPid);
            throw new SecurityException("Cannot forward a transaction to a binder of the server itself");
        }

        Parcel newData = Parcel.obtain();
        try {
            try {
                newData.appendFrom(data, data.dataPosition(), data.dataAvail());
            } catch (Throwable tr) {
                LOGGER.w(tr, "appendFrom");
                // Not an empty reply, which the client would read as a call that worked and
                // returned nothing.
                throw new IllegalStateException("Could not copy the call to forward: " + tr.getMessage());
            }
            long id = Binder.clearCallingIdentity();
            try {
                targetBinder.transact(targetCode, newData, reply, targetFlags);
            } finally {
                Binder.restoreCallingIdentity(id);
            }
        } finally {
            newData.recycle();
        }
    }

    @Override
    public final int getVersion() {
        enforceCallingPermission("getVersion");
        return ShizukuApiConstants.SERVER_VERSION;
    }

    @Override
    public final int getUid() {
        enforceCallingPermission("getUid");
        return Os.getuid();
    }

    @Override
    public final int checkPermission(String permission) throws RemoteException {
        enforceCallingPermission("checkPermission");
        return checkServerPermission(permission, Os.getuid());
    }

    /**
     * Whether the server's uid holds [permission]. A server whose platform changed the call
     * (Android 17) answers here with its own way of asking.
     */
    protected int checkServerPermission(String permission, int uid) throws RemoteException {
        return PermissionManagerApis.checkPermission(permission, uid);
    }

    @Override
    public final String getSELinuxContext() {
        enforceCallingPermission("getSELinuxContext");

        try {
            return SELinux.getContext();
        } catch (Throwable tr) {
            throw new IllegalStateException(tr.getMessage());
        }
    }

    @Override
    public final String getSystemProperty(String name, String defaultValue) {
        enforceCallingPermission("getSystemProperty");

        try {
            return SystemProperties.get(name, defaultValue);
        } catch (Throwable tr) {
            throw new IllegalStateException(tr.getMessage());
        }
    }

    @Override
    public final void setSystemProperty(String name, String value) {
        enforceCallingPermission("setSystemProperty");

        try {
            SystemProperties.set(name, value);
        } catch (Throwable tr) {
            throw new IllegalStateException(tr.getMessage());
        }
    }

    @Override
    public final int removeUserService(IShizukuServiceConnection conn, Bundle options) {
        enforceCallingPermission("removeUserService");

        return userServiceManager.removeUserService(conn, options);
    }

    @Override
    public final int addUserService(IShizukuServiceConnection conn, Bundle options) {
        enforceCallingPermission("addUserService");

        int callingUid = Binder.getCallingUid();
        int callingPid = Binder.getCallingPid();
        int callingApiVersion;

        ClientRecord clientRecord = clientManager.findClient(callingUid, callingPid);
        if (clientRecord == null) {
            callingApiVersion = ShizukuApiConstants.SERVER_VERSION;
        } else {
            callingApiVersion = clientRecord.apiVersion;
        }
        int result = userServiceManager.addUserService(conn, options, callingApiVersion);
        try {
            enforceCallingPermission("addUserService");
        } catch (SecurityException e) {
            // Revoked since the check above, and the revoke may have looked for this app's
            // services before this one was there. The package is the caller's own: it was
            // checked when the service was added.
            ComponentName component = options.getParcelable(ShizukuApiConstants.USER_SERVICE_ARG_COMPONENT);
            if (component != null) {
                userServiceManager.removeUserServicesForPackage(
                        UserHandleCompat.getUserId(callingUid), component.getPackageName());
            }
            throw e;
        }
        return result;
    }

    @Override
    public void attachUserService(IBinder binder, Bundle options) {
        userServiceManager.attachUserService(binder, options);
    }

    @Override
    public final boolean checkSelfPermission() {
        int callingUid = Binder.getCallingUid();
        int callingPid = Binder.getCallingPid();

        if (callingUid == OsUtils.getUid() || callingPid == OsUtils.getPid()) {
            return true;
        }

        return clientManager.requireClient(callingUid, callingPid).allowed;
    }

    @Override
    public final void requestPermission(int requestCode) {
        int callingUid = Binder.getCallingUid();
        int callingPid = Binder.getCallingPid();
        int userId = UserHandleCompat.getUserId(callingUid);

        if (callingUid == OsUtils.getUid() || callingPid == OsUtils.getPid()) {
            return;
        }

        ClientRecord clientRecord = clientManager.requireClient(callingUid, callingPid);

        if (clientRecord.allowed) {
            clientRecord.dispatchRequestPermissionResult(requestCode, true);
            return;
        }

        ConfigPackageEntry entry = configManager.find(callingUid);
        if (entry != null && entry.isDenied()) {
            clientRecord.dispatchRequestPermissionResult(requestCode, false);
            return;
        }

        showPermissionConfirmation(requestCode, clientRecord, callingUid, callingPid, userId);
    }

    public abstract void showPermissionConfirmation(
            int requestCode, @NonNull ClientRecord clientRecord, int callingUid, int callingPid, int userId);

    @Override
    public final boolean shouldShowRequestPermissionRationale() {
        int callingUid = Binder.getCallingUid();
        int callingPid = Binder.getCallingPid();

        if (callingUid == OsUtils.getUid() || callingPid == OsUtils.getPid()) {
            return true;
        }

        clientManager.requireClient(callingUid, callingPid);

        ConfigPackageEntry entry = configManager.find(callingUid);
        return entry != null && entry.isDenied();
    }

    @Override
    public final IRemoteProcess newProcess(String[] cmd, String[] env, String dir) {
        enforceCallingPermission("newProcess");

        // The command's name only: its arguments and environment may hold anything the app passes,
        // passwords and tokens among them, and the log is read by more than the server.
        LOGGER.d("newProcess: uid=%d, cmd=%s (%d args), %d env, dir=%s", Binder.getCallingUid(),
                cmd != null && cmd.length > 0 ? cmd[0] : null, cmd != null ? cmd.length : 0,
                env != null ? env.length : 0, dir);

        int callingUid = Binder.getCallingUid();
        java.lang.Process process;
        try {
            // Marked with its app, so that a revoke finds what it starts too, after it has ended.
            process = Runtime.getRuntime().exec(cmd, ProcessTree.withOwner(env, callingUid), dir != null ? new File(dir) : null);
        } catch (IOException e) {
            throw new IllegalStateException(e.getMessage());
        }

        ClientRecord clientRecord = clientManager.findClient(callingUid, Binder.getCallingPid());
        IBinder token = clientRecord != null ? clientRecord.client.asBinder() : null;

        RemoteProcessHolder holder = new RemoteProcessHolder(process, token, callingUid);
        synchronized (processes) {
            // Those that have ended are let go here, so the list stays as long as what runs.
            Iterator<RemoteProcessHolder> it = processes.iterator();
            while (it.hasNext()) {
                try {
                    if (!it.next().alive()) it.remove();
                } catch (Throwable e) {
                    it.remove();
                }
            }
            processes.add(holder);
        }
        try {
            enforceCallingPermission("newProcess");
        } catch (SecurityException e) {
            // Revoked since the check above, and the revoke may have looked for this app's
            // processes before this one was there.
            synchronized (processes) {
                processes.remove(holder);
            }
            holder.destroyWithDescendants();
            throw e;
        }
        return holder;
    }

    /**
     * Ends the processes that [uid] started through [newProcess] from a process of its own that
     * had not attached, once no process of the app is left. Those of one that had attached end
     * with it, and these had nothing to end them.
     */
    protected void destroyProcessesWithoutOwner(int uid) {
        List<RemoteProcessHolder> toEnd = new ArrayList<>();
        synchronized (processes) {
            Iterator<RemoteProcessHolder> it = processes.iterator();
            while (it.hasNext()) {
                RemoteProcessHolder holder = it.next();
                if (holder.getOwnerUid() == uid && !holder.hasOwner()) {
                    toEnd.add(holder);
                    it.remove();
                }
            }
        }
        for (RemoteProcessHolder holder : toEnd) {
            try {
                if (holder.alive()) {
                    LOGGER.i("destroy a process of uid %d, no process of which is left", uid);
                    holder.destroy();
                }
            } catch (Throwable e) {
                LOGGER.w(e, "destroy a process of uid %d", uid);
            }
        }
    }

    /** Every process started through [newProcess] that may still run. */
    private final List<RemoteProcessHolder> processes = new ArrayList<>();

    /**
     * Ends every process [uid] started through [newProcess], with what they started.
     * <p>
     * For a revoke: a process is otherwise ended only when the app process that started it dies,
     * and one started by an app process that never attached has nothing to end it at all.
     */
    public void destroyProcessesOfUid(int uid) {
        List<RemoteProcessHolder> toEnd = new ArrayList<>();
        synchronized (processes) {
            Iterator<RemoteProcessHolder> it = processes.iterator();
            while (it.hasNext()) {
                RemoteProcessHolder holder = it.next();
                if (holder.getOwnerUid() == uid) {
                    toEnd.add(holder);
                    it.remove();
                }
            }
        }
        List<Integer> rishPids = rishService.takeRunningPidsOfUid(uid);
        // Who is whose parent is read once for all of them.
        ProcessTree.Snapshot snapshot = toEnd.isEmpty() && rishPids.isEmpty() ? null : new ProcessTree.Snapshot();
        for (RemoteProcessHolder holder : toEnd) {
            try {
                holder.destroyWithDescendants(snapshot);
            } catch (Throwable e) {
                LOGGER.w(e, "destroy a process of uid %d", uid);
            }
        }
        for (int pid : rishPids) {
            snapshot.kill(pid);
        }
        // And what is left of them: background jobs whose parent has ended belong to init now,
        // and are found by the mark they inherited.
        int marked = ProcessTree.killOwnedBy(uid);
        if (!toEnd.isEmpty() || !rishPids.isEmpty() || marked > 0) {
            LOGGER.i("ended %d process(es), %d rish session(s) and %d other marked process(es) of uid %d",
                    toEnd.size(), rishPids.size(), marked, uid);
        }
    }

    @CallSuper
    @Override
    public boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
        if (code == ShizukuApiConstants.BINDER_TRANSACTION_transact) {
            data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR);
            transactRemote(data, reply, flags);
            return true;
        } else if (code == 14 /* attachApplication <= v12 */) {
            data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR);
            IBinder binder = data.readStrongBinder();
            String packageName = data.readString();
            Bundle args = new Bundle();
            args.putString(ShizukuApiConstants.ATTACH_APPLICATION_PACKAGE_NAME, packageName);
            args.putInt(ShizukuApiConstants.ATTACH_APPLICATION_API_VERSION, -1);
            attachApplication(IShizukuApplication.Stub.asInterface(binder), args);
            reply.writeNoException();
            return true;
        } else if (rishService.onTransact(code, data, reply, flags)) {
            return true;
        }
        return super.onTransact(code, data, reply, flags);
    }
}
