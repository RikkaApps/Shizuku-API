package rikka.shizuku.server;

import static rikka.shizuku.ShizukuApiConstants.USER_SERVICE_TRANSACTION_destroy;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteCallbackList;

import java.util.UUID;

import moe.shizuku.server.IShizukuServiceConnection;
import rikka.shizuku.server.util.HandlerUtil;
import rikka.shizuku.server.util.ProcessTree;
import rikka.shizuku.server.util.Logger;

public abstract class UserServiceRecord {

    private Runnable startTimeoutCallback;

    private class ConnectionList extends RemoteCallbackList<IShizukuServiceConnection> {

        @Override
        public void onCallbackDied(IShizukuServiceConnection callback) {
            if (!isUnused()) {
                return;
            }

            LOGGER.v("Remove service record %s since it does not run as a daemon and all connections are gone", logId());
            removeSelfIfUnused();
        }
    }

    protected static final Logger LOGGER = new Logger("UserServiceRecord");

    private final IBinder.DeathRecipient deathRecipient;
    public final int versionCode;
    public String token;

    /**
     * What the logs name this record by: not the token, which lets whoever has it attach a
     * service, and the logs are read by more than the server.
     */
    public String logId() {
        String t = token;
        return t != null && t.length() > 8 ? t.substring(0, 8) : String.valueOf(t);
    }
    public IBinder service;
    public final RemoteCallbackList<IShizukuServiceConnection> callbacks = new ConnectionList();
    public volatile boolean daemon;
    /** The pid of the service process, or -1 when it was not sent. */
    public volatile int pid = -1;

    /** The pid of the process started for it, which alone may attach; -1 when not known. */
    public volatile int startedPid = -1;

    /** The process started for it, ended with the record if it never attached. */
    public volatile java.lang.Process startedProcess;

    /** Set once the record is removed: a process started for it after that is ended at once. */
    public volatile boolean destroyed;

    /** How long a service has to exit by itself once it is asked to. */
    private static final long DESTROY_GRACE_MS = 5000;
    public volatile boolean starting;

    /** The user and package the service runs for, or -1 and null when not known. */
    public final int userId;
    public final String packageName;

    public UserServiceRecord(int versionCode, boolean daemon) {
        this(versionCode, daemon, -1, null);
    }

    public UserServiceRecord(int versionCode, boolean daemon, int userId, String packageName) {
        this.userId = userId;
        this.packageName = packageName;
        this.versionCode = versionCode;
        this.token = UUID.randomUUID().toString() + "-" + System.currentTimeMillis();
        this.deathRecipient = () -> {
            LOGGER.v("Binder for service record %s is dead", logId());
            removeSelf();
        };
        this.daemon = daemon;
    }

    public void setStartingTimeout(long timeoutMillis) {
        if (starting) {
            LOGGER.w("Service record %s is already starting", logId());
            return;
        }

        LOGGER.v("Set starting timeout for service record %s: %d", logId(), timeoutMillis);

        starting = true;
        startTimeoutCallback = () -> {
            if (starting) {
                LOGGER.w("Service record %s is not started in %d ms", logId(), timeoutMillis);
                removeSelf();
            }
        };
        HandlerUtil.getMainHandler().postDelayed(startTimeoutCallback, timeoutMillis);
    }

    public void setDaemon(boolean daemon) {
        this.daemon = daemon;
    }

    public void setBinder(IBinder binder) {
        LOGGER.v("Binder received for service record %s", logId());

        starting = false;
        Runnable timeout = startTimeoutCallback;
        startTimeoutCallback = null;
        if (timeout != null) {
            HandlerUtil.getMainHandler().removeCallbacks(timeout);
        }

        service = binder;

        try {
            binder.linkToDeath(deathRecipient, 0);
        } catch (Throwable tr) {
            LOGGER.w("linkToDeath %s", logId());
            service = null;
            removeSelf();
            return;
        }

        broadcastBinderReceived();
    }

    public void broadcastBinderReceived() {
        LOGGER.v("Broadcast binder received for service record %s", logId());

        int count = callbacks.beginBroadcast();
        for (int i = 0; i < count; i++) {
            try {
                callbacks.getBroadcastItem(i).connected(service);
            } catch (Throwable e) {
                LOGGER.w("Failed to call connected %s", logId());
            }
        }
        callbacks.finishBroadcast();
    }

    public void broadcastBinderDied() {
        LOGGER.v("Broadcast binder died for service record %s", logId());

        int count = callbacks.beginBroadcast();
        for (int i = 0; i < count; i++) {
            try {
                callbacks.getBroadcastItem(i).died();
            } catch (Throwable e) {
                LOGGER.w("Failed to call died %s", logId());
            }
        }
        callbacks.finishBroadcast();
    }

    public abstract void removeSelf();

    /** Whether nothing is connected to a service that only runs for its connections. */
    protected final boolean isUnused() {
        return !daemon && callbacks.getRegisteredCallbackCount() == 0;
    }

    private static boolean isRunning(java.lang.Process process) {
        try {
            process.exitValue();
            return false;
        } catch (IllegalThreadStateException e) {
            return true;
        }
    }

    protected void removeSelfIfUnused() {
        if (isUnused()) {
            removeSelf();
        }
    }

    public void destroy() {
        destroyed = true;
        starting = false;
        Runnable timeout = startTimeoutCallback;
        startTimeoutCallback = null;
        if (timeout != null) {
            HandlerUtil.getMainHandler().removeCallbacks(timeout);
        }

        if (service != null) {
            service.unlinkToDeath(deathRecipient, 0);
        }

        java.lang.Process process = startedProcess;
        startedProcess = null;
        if (service == null && process != null && isRunning(process)) {
            // Started and never attached: hung in the app's code, or the record went away first
            // (a timeout, a revoke, the app asking to remove it). Nothing would ever stop it, and
            // it runs with the server's privileges. Its pid is still its own while the process
            // has not been seen to end.
            LOGGER.w("Service record %s never attached; ending its process %d", logId(), startedPid);
            if (startedPid > 0) {
                ProcessTree.kill(startedPid);
            }
            process.destroy();
        }

        if (service != null && service.pingBinder()) {
            final IBinder destroyed = service;
            final int destroyedPid = pid;
            // Asked to stop, which is all the app's code is obliged to hear: one whose destroy()
            // does not exit would go on running with the server's privileges after a revoke.
            HandlerUtil.getMainHandler().postDelayed(() -> {
                if (destroyedPid > 0 && destroyed.pingBinder()) {
                    // The pid was sent with the binder: killed only if the server started it.
                    if (ProcessTree.isStartedForApp(destroyedPid)) {
                        LOGGER.w("Service record %s did not exit when asked; killing pid %d", logId(), destroyedPid);
                        ProcessTree.kill(destroyedPid);
                    } else {
                        LOGGER.w("Service record %s did not exit when asked; pid %d is not a user service, not killed", logId(), destroyedPid);
                    }
                }
            }, DESTROY_GRACE_MS);
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(service.getInterfaceDescriptor());
                service.transact(USER_SERVICE_TRANSACTION_destroy, data, reply, Binder.FLAG_ONEWAY);
            } catch (Throwable e) {
                LOGGER.w("Failed to call destroy %s", logId());
            } finally {
                data.recycle();
                reply.recycle();
            }
        }

        callbacks.kill();
    }
}
