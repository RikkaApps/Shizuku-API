package rikka.shizuku;

import static androidx.annotation.RestrictTo.Scope.LIBRARY_GROUP_PREFIX;
import static rikka.shizuku.ShizukuApiConstants.ATTACH_APPLICATION_API_VERSION;
import static rikka.shizuku.ShizukuApiConstants.ATTACH_APPLICATION_PACKAGE_NAME;
import static rikka.shizuku.ShizukuApiConstants.BIND_APPLICATION_PERMISSION_GRANTED;
import static rikka.shizuku.ShizukuApiConstants.BIND_APPLICATION_SERVER_PATCH_VERSION;
import static rikka.shizuku.ShizukuApiConstants.BIND_APPLICATION_SERVER_SECONTEXT;
import static rikka.shizuku.ShizukuApiConstants.BIND_APPLICATION_SERVER_UID;
import static rikka.shizuku.ShizukuApiConstants.BIND_APPLICATION_SERVER_VERSION;
import static rikka.shizuku.ShizukuApiConstants.BIND_APPLICATION_SHOULD_SHOW_REQUEST_PERMISSION_RATIONALE;
import static rikka.shizuku.ShizukuApiConstants.REQUEST_PERMISSION_REPLY_ALLOWED;

import android.content.ComponentName;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.RemoteException;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RestrictTo;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import moe.shizuku.server.IShizukuApplication;
import moe.shizuku.server.IShizukuService;

public class Shizuku {

    private static volatile IBinder binder;
    private static volatile IShizukuService service;

    private static volatile int serverUid = -1;
    private static volatile int serverApiVersion = -1;
    private static volatile int serverPatchVersion = -1;
    private static volatile String serverContext = null;
    private static volatile boolean permissionGranted = false;
    private static volatile boolean shouldShowRequestPermissionRationale = false;
    private static volatile boolean preV11 = false;
    /** Written from the binder thread that receives the server, read by every thread that
     *  registers a sticky listener, so it has to be visible across them. */
    private static volatile boolean binderReady = false;

    /**
     * What the server calls back, one for each binder it came with. Its calls are one-way, and
     * may arrive after that server died or was replaced: taken then, the old server's uid and
     * permission were reported as the new one's, or the binder as ready while there was none.
     */
    private static final class ShizukuApplication extends IShizukuApplication.Stub {

        private final IBinder of;

        ShizukuApplication(IBinder of) {
            this.of = of;
        }

        @Override
        public void bindApplication(Bundle data) {
            synchronized (BINDER_LOCK) {
                if (binder != of) return;
                serverUid = data.getInt(BIND_APPLICATION_SERVER_UID, -1);
                serverApiVersion = data.getInt(BIND_APPLICATION_SERVER_VERSION, -1);
                serverPatchVersion = data.getInt(BIND_APPLICATION_SERVER_PATCH_VERSION, -1);
                serverContext = data.getString(BIND_APPLICATION_SERVER_SECONTEXT);
                permissionGranted = data.getBoolean(BIND_APPLICATION_PERMISSION_GRANTED, false);
                shouldShowRequestPermissionRationale = data.getBoolean(BIND_APPLICATION_SHOULD_SHOW_REQUEST_PERMISSION_RATIONALE, false);
            }

            scheduleBinderReceivedListeners(of);
        }

        @Override
        public void dispatchRequestPermissionResult(int requestCode, Bundle data) {
            boolean allowed = data.getBoolean(REQUEST_PERMISSION_REPLY_ALLOWED, false);
            synchronized (BINDER_LOCK) {
                if (binder != of) return;
                permissionGranted = allowed;
                if (allowed) shouldShowRequestPermissionRationale = false;
            }
            scheduleRequestPermissionResultListener(requestCode, allowed ? PackageManager.PERMISSION_GRANTED : PackageManager.PERMISSION_DENIED);
        }

        @Override
        public void showPermissionConfirmation(int requestUid, int requestPid, String requestPackageName, int requestCode) {
            // non-app
        }
    }

    /** Guards the change from one binder to the next. Not held while the server is called. */
    private static final Object BINDER_LOCK = new Object();

    /** Guarded by [BINDER_LOCK]: the recipient linked to the current binder. */
    private static IBinder.DeathRecipient deathRecipient;

    /** Of one binder, so that a late report about an old one cannot take the new one away. */
    private static class BinderDeath implements IBinder.DeathRecipient {

        private final IBinder of;

        private BinderDeath(IBinder of) {
            this.of = of;
        }

        @Override
        public void binderDied() {
            synchronized (BINDER_LOCK) {
                if (binder != of) return;
                clearBinderLocked();
            }
            scheduleBinderDeadListeners();
        }
    }

    private static void clearBinderLocked() {
        binderReady = false;
        binder = null;
        service = null;
        deathRecipient = null;
        serverUid = -1;
        serverApiVersion = -1;
        serverPatchVersion = -1;
        serverContext = null;
        permissionGranted = false;
        shouldShowRequestPermissionRationale = false;
        preV11 = false;
    }

    private static boolean attachApplicationV13(IBinder binder, IShizukuApplication application, String packageName) throws RemoteException {
        boolean result;

        Bundle args = new Bundle();
        args.putInt(ATTACH_APPLICATION_API_VERSION, ShizukuApiConstants.SERVER_VERSION);
        args.putString(ATTACH_APPLICATION_PACKAGE_NAME, packageName);

        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken("moe.shizuku.server.IShizukuService");
            data.writeStrongBinder(application.asBinder());
            data.writeInt(1);
            args.writeToParcel(data, 0);
            result = binder.transact(18 /*IShizukuService.Stub.TRANSACTION_attachApplication*/, data, reply, 0);
            reply.readException();
        } finally {
            reply.recycle();
            data.recycle();
        }

        return result;
    }

    private static boolean attachApplicationV11(IBinder binder, IShizukuApplication application, String packageName) throws RemoteException {
        boolean result;

        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken("moe.shizuku.server.IShizukuService");
            data.writeStrongBinder(application.asBinder());
            data.writeString(packageName);
            result = binder.transact(14 /*IShizukuService.Stub.TRANSACTION_attachApplication*/, data, reply, 0);
            reply.readException();
        } finally {
            reply.recycle();
            data.recycle();
        }

        return result;
    }

    /**
     * Takes [newBinder] as the server's. Returns whether it is the binder held now: false for
     * one that arrived dead, which is not taken.
     */
    @RestrictTo(LIBRARY_GROUP_PREFIX)
    public static boolean onBinderReceived(@Nullable IBinder newBinder, String packageName) {
        synchronized (BINDER_LOCK) {
            if (binder == newBinder) return newBinder != null;

            // Its death is listened for before it is taken: one that arrived dead was taken
            // anyway, in place of the binder held before, and with no death to be told of, it
            // stayed for good, and those waiting for the server's death were never told.
            BinderDeath newDeathRecipient = null;
            if (newBinder != null) {
                newDeathRecipient = new BinderDeath(newBinder);
                try {
                    newBinder.linkToDeath(newDeathRecipient, 0);
                } catch (Throwable e) {
                    Log.w("ShizukuApplication", "binder received dead, not taken", e);
                    return false;
                }
            }

            if (binder != null && deathRecipient != null) {
                try {
                    binder.unlinkToDeath(deathRecipient, 0);
                } catch (Throwable ignored) {
                }
            }

            // What was known of the server before goes with it: kept, the new binder was ready
            // at once, with the old server's uid and permission, until the new one told its own.
            clearBinderLocked();
            if (newBinder != null) {
                binder = newBinder;
                service = IShizukuService.Stub.asInterface(newBinder);
                preV11 = false;
                deathRecipient = newDeathRecipient;
            }
        }

        if (newBinder == null) {
            scheduleBinderDeadListeners();
            return false;
        }

        boolean attached = true;
        IShizukuApplication application = new ShizukuApplication(newBinder);
        try {
            attached = attachApplicationV13(newBinder, application, packageName) || attachApplicationV11(newBinder, application, packageName);
            Log.i("ShizukuApplication", "attachApplication");
        } catch (Throwable e) {
            Log.w("ShizukuApplication", Log.getStackTraceString(e));
        }

        if (!attached) {
            synchronized (BINDER_LOCK) {
                if (binder != newBinder) return true;
                preV11 = true;
            }
            scheduleBinderReceivedListeners(newBinder);
        }
        return true;
    }

    public interface OnBinderReceivedListener {
        void onBinderReceived();
    }

    public interface OnBinderDeadListener {
        void onBinderDead();
    }

    public interface OnRequestPermissionResultListener {

        /**
         * Callback for the result from requesting permission.
         *
         * @param requestCode The code passed in {@link #requestPermission(int)}.
         * @param grantResult The grant result for which is either {@link android.content.pm.PackageManager#PERMISSION_GRANTED}
         *                    or {@link android.content.pm.PackageManager#PERMISSION_DENIED}.
         */
        void onRequestPermissionResult(int requestCode, int grantResult);
    }

    private static class ListenerHolder<T> {

        private final T listener;
        private final Handler handler;

        private ListenerHolder(@NonNull T listener, @Nullable Handler handler) {
            this.listener = listener;
            this.handler = handler;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (o == null || getClass() != o.getClass()) return false;
            ListenerHolder<?> that = (ListenerHolder<?>) o;
            return Objects.equals(listener, that.listener) && Objects.equals(handler, that.handler);
        }

        @Override
        public int hashCode() {
            return Objects.hash(listener, handler);
        }
    }

    private static final List<ListenerHolder<OnBinderReceivedListener>> RECEIVED_LISTENERS = new ArrayList<>();
    private static final List<ListenerHolder<OnBinderDeadListener>> DEAD_LISTENERS = new ArrayList<>();
    private static final List<ListenerHolder<OnRequestPermissionResultListener>> PERMISSION_LISTENERS = new ArrayList<>();
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());

    /**
     * Add a listener that will be called when binder is received.
     * <p>
     * Shizuku APIs can only be used when the binder is received, or a
     * {@link IllegalStateException} will be thrown.
     *
     * <p>Note:</p>
     * <ul>
     * <li>The listener will be called in main thread.</li>
     * <li>The listener could be called multiply times. For example, user restarts Shizuku when app is running.</li>
     * </ul>
     * <p>
     *
     * @param listener OnBinderReceivedListener
     */
    public static void addBinderReceivedListener(@NonNull OnBinderReceivedListener listener) {
        addBinderReceivedListener(listener, null);
    }

    /**
     * Add a listener that will be called when binder is received.
     * <p>
     * Shizuku APIs can only be used when the binder is received, or a
     * {@link IllegalStateException} will be thrown.
     *
     * <p>Note:</p>
     * <ul>
     * <li>The listener could be called multiply times. For example, user restarts Shizuku when app is running.</li>
     * </ul>
     * <p>
     *
     * @param listener OnBinderReceivedListener
     * @param handler  Where the listener would be called. If null, the listener will be called in main thread.
     */
    public static void addBinderReceivedListener(@NonNull OnBinderReceivedListener listener, @Nullable Handler handler) {
        addBinderReceivedListener(Objects.requireNonNull(listener), false, handler);
    }

    /**
     * Same to {@link #addBinderReceivedListener(OnBinderReceivedListener)} but only call the listener
     * immediately if the binder is already received.
     *
     * @param listener OnBinderReceivedListener
     */
    public static void addBinderReceivedListenerSticky(@NonNull OnBinderReceivedListener listener) {
        addBinderReceivedListenerSticky(Objects.requireNonNull(listener), null);
    }

    /**
     * Same to {@link #addBinderReceivedListener(OnBinderReceivedListener)} but only call the listener
     * immediately if the binder is already received.
     *
     * @param listener OnBinderReceivedListener
     * @param handler  Where the listener would be called. If null, the listener will be called in main thread.
     */
    public static void addBinderReceivedListenerSticky(@NonNull OnBinderReceivedListener listener, @Nullable Handler handler) {
        addBinderReceivedListener(Objects.requireNonNull(listener), true, handler);
    }

    private static void addBinderReceivedListener(@NonNull OnBinderReceivedListener listener, boolean sticky, @Nullable Handler handler) {
        boolean notifyNow;
        synchronized (RECEIVED_LISTENERS) {
            notifyNow = sticky && binderReady;
            RECEIVED_LISTENERS.add(new ListenerHolder<>(listener, handler));
        }
        if (notifyNow) {
            if (handler != null) {
                handler.post(listener::onBinderReceived);
            } else if (Looper.myLooper() == Looper.getMainLooper()) {
                listener.onBinderReceived();
            } else {
                MAIN_HANDLER.post(listener::onBinderReceived);
            }
        }
    }

    /**
     * Remove the listener added by {@link #addBinderReceivedListener(OnBinderReceivedListener)}
     * or {@link #addBinderReceivedListenerSticky(OnBinderReceivedListener)}.
     *
     * @param listener OnBinderReceivedListener
     * @return If the listener is removed.
     */
    public static boolean removeBinderReceivedListener(@NonNull OnBinderReceivedListener listener) {
        synchronized (RECEIVED_LISTENERS) {
            return RECEIVED_LISTENERS.removeIf(holder -> holder.listener == listener);
        }
    }

    /** Tells the listeners that [of] is ready, if it is still the binder held. */
    private static void scheduleBinderReceivedListeners(IBinder of) {
        List<ListenerHolder<OnBinderReceivedListener>> snapshot;
        // In this order only: the binder's lock, then the listeners'. Ready only while the
        // binder is the one held, so never with none.
        synchronized (BINDER_LOCK) {
            if (binder != of) return;
            synchronized (RECEIVED_LISTENERS) {
                binderReady = true;
                snapshot = new ArrayList<>(RECEIVED_LISTENERS);
            }
        }
        for (ListenerHolder<OnBinderReceivedListener> holder : snapshot) {
            if (holder.handler != null) {
                holder.handler.post(holder.listener::onBinderReceived);
            } else {
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    holder.listener.onBinderReceived();
                } else {
                    MAIN_HANDLER.post(holder.listener::onBinderReceived);
                }
            }
        }
    }

    /**
     * Add a listener that will be called when binder is dead.
     * <p>Note:</p>
     * <ul>
     * <li>The listener will be called in main thread.</li>
     * </ul>
     * <p>
     *
     * @param listener OnBinderDeadListener
     */
    public static void addBinderDeadListener(@NonNull OnBinderDeadListener listener) {
        addBinderDeadListener(listener, null);
    }

    /**
     * Add a listener that will be called when binder is dead.
     *
     * @param listener OnBinderDeadListener
     * @param handler  Where the listener would be called. If null, the listener will be called in main thread.
     */
    public static void addBinderDeadListener(@NonNull OnBinderDeadListener listener, @Nullable Handler handler) {
        synchronized (RECEIVED_LISTENERS) {
            DEAD_LISTENERS.add(new ListenerHolder<>(listener, handler));
        }
    }

    /**
     * Remove the listener added by {@link #addBinderDeadListener(OnBinderDeadListener)}.
     *
     * @param listener OnBinderDeadListener
     * @return If the listener is removed.
     */
    public static boolean removeBinderDeadListener(@NonNull OnBinderDeadListener listener) {
        synchronized (RECEIVED_LISTENERS) {
            return DEAD_LISTENERS.removeIf(holder -> holder.listener == listener);
        }
    }

    private static void scheduleBinderDeadListeners() {
        // A copy, as a listener called from here may remove itself or add another.
        List<ListenerHolder<OnBinderDeadListener>> snapshot;
        synchronized (RECEIVED_LISTENERS) {
            snapshot = new ArrayList<>(DEAD_LISTENERS);
        }
        for (ListenerHolder<OnBinderDeadListener> holder : snapshot) {
            if (holder.handler != null) {
                holder.handler.post(holder.listener::onBinderDead);
            } else {
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    holder.listener.onBinderDead();
                } else {
                    MAIN_HANDLER.post(holder.listener::onBinderDead);
                }
            }
        }
    }

    /**
     * Add a listener to receive the result of {@link #requestPermission(int)}.
     * <p>Note:</p>
     * <ul>
     * <li>The listener will be called in main thread.</li>
     * </ul>
     * <p>
     *
     * @param listener OnRequestPermissionResultListener
     */
    public static void addRequestPermissionResultListener(@NonNull OnRequestPermissionResultListener listener) {
        addRequestPermissionResultListener(listener, null);
    }

    /**
     * Add a listener to receive the result of {@link #requestPermission(int)}.
     *
     * @param listener OnRequestPermissionResultListener
     * @param handler  Where the listener would be called. If null, the listener will be called in main thread.
     */
    public static void addRequestPermissionResultListener(@NonNull OnRequestPermissionResultListener listener, @Nullable Handler handler) {
        synchronized (RECEIVED_LISTENERS) {
            PERMISSION_LISTENERS.add(new ListenerHolder<>(listener, handler));
        }
    }

    /**
     * Remove the listener added by {@link #addRequestPermissionResultListener(OnRequestPermissionResultListener)}.
     *
     * @param listener OnRequestPermissionResultListener
     * @return If the listener is removed.
     */
    public static boolean removeRequestPermissionResultListener(@NonNull OnRequestPermissionResultListener listener) {
        synchronized (RECEIVED_LISTENERS) {
            return PERMISSION_LISTENERS.removeIf(holder -> holder.listener == listener);
        }
    }

    private static void scheduleRequestPermissionResultListener(int requestCode, int result) {
        List<ListenerHolder<OnRequestPermissionResultListener>> snapshot;
        synchronized (RECEIVED_LISTENERS) {
            snapshot = new ArrayList<>(PERMISSION_LISTENERS);
        }
        for (ListenerHolder<OnRequestPermissionResultListener> holder : snapshot) {
            if (holder.handler != null) {
                holder.handler.post(() -> holder.listener.onRequestPermissionResult(requestCode, result));
            } else {
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    holder.listener.onRequestPermissionResult(requestCode, result);
                } else {
                    MAIN_HANDLER.post(() -> holder.listener.onRequestPermissionResult(requestCode, result));
                }
            }
        }
    }

    @NonNull
    protected static IShizukuService requireService() {
        // Read once: it can be cleared by the server's death between a check and a second read.
        IShizukuService s = service;
        if (s == null) {
            throw new IllegalStateException("binder haven't been received");
        }
        return s;
    }

    /**
     * Get the binder.
     * <p>
     * Normal apps should not use this method.
     */
    @Nullable
    public static IBinder getBinder() {
        return binder;
    }

    /**
     * Check if the binder is alive.
     * <p>
     * Normal apps should use listeners rather calling this method everytime.
     *
     * @see #addBinderReceivedListener(OnBinderReceivedListener)
     * @see #addBinderReceivedListenerSticky(OnBinderReceivedListener)
     * @see #addBinderDeadListener(OnBinderDeadListener)
     */
    public static boolean pingBinder() {
        IBinder b = binder;
        return b != null && b.pingBinder();
    }

    private static RuntimeException rethrowAsRuntimeException(RemoteException e) {
        return new RuntimeException(e);
    }

    /**
     * Call {@link IBinder#transact(int, Parcel, Parcel, int)} at remote service.
     * <p>
     * Use {@link ShizukuBinderWrapper} to wrap the original binder.
     *
     * @see ShizukuBinderWrapper
     */
    public static void transactRemote(@NonNull Parcel data, @Nullable Parcel reply, int flags) {
        try {
            requireService().asBinder().transact(ShizukuApiConstants.BINDER_TRANSACTION_transact, data, reply, flags);
        } catch (RemoteException e) {
            throw rethrowAsRuntimeException(e);
        }
    }

    /**
     * Start a new process at remote service, parameters are passed to {@link Runtime#exec(String, String[], java.io.File)}.
     * <br>From version 11, like "su", the process will be killed when the caller process is dead. If you have complicated
     * requirements, use {@link Shizuku#bindUserService(UserServiceArgs, ServiceConnection)}.
     * <p>
     * Note, you may need to read/write streams from RemoteProcess in different threads.
     * </p>
     *
     * @return RemoteProcess holds the binder of remote process
     * @deprecated This method should only be used when you are transitioning from "su".
     * Use {@link Shizuku#transactRemote(Parcel, Parcel, int)} for binder calls and {@link Shizuku#bindUserService(UserServiceArgs, ServiceConnection)}
     * for complicated requirements.
     * <p>This method is planned to be removed from Shizuku API 14.
     */
    private static ShizukuRemoteProcess newProcess(@NonNull String[] cmd, @Nullable String[] env, @Nullable String dir) {
        try {
            return new ShizukuRemoteProcess(requireService().newProcess(cmd, env, dir));
        } catch (RemoteException e) {
            throw rethrowAsRuntimeException(e);
        }
    }

    /**
     * Returns uid of remote service.
     *
     * @return uid
     * @throws IllegalStateException if called before binder is received
     */
    public static int getUid() {
        if (serverUid != -1) return serverUid;
        try {
            serverUid = requireService().getUid();
        } catch (RemoteException e) {
            throw rethrowAsRuntimeException(e);
        } catch (SecurityException e) {
            // Shizuku pre-v11 and permission is not granted
            return -1;
        }
        return serverUid;
    }

    /**
     * Returns remote service version.
     *
     * @return server version
     */
    public static int getVersion() {
        if (serverApiVersion != -1) return serverApiVersion;
        try {
            serverApiVersion = requireService().getVersion();
        } catch (RemoteException e) {
            throw rethrowAsRuntimeException(e);
        } catch (SecurityException e) {
            // Shizuku pre-v11 and permission is not granted
            return -1;
        }
        return serverApiVersion;
    }

    /**
     * Returns if the remote service version belows 11.
     *
     * @return If the remote service version belows 11
     */
    public static boolean isPreV11() {
        return preV11;
    }

    /**
     * Return latest service version when this library was released.
     *
     * @return Latest service version
     * @see Shizuku#getVersion()
     */
    public static int getLatestServiceVersion() {
        return ShizukuApiConstants.SERVER_VERSION;
    }

    /**
     * Returns SELinux context of Shizuku server process.
     *
     * <p>For adb, context should always be <code>u:r:shell:s0</code>.
     * <br>For root, context depends on su the user uses. E.g., context of Magisk is <code>u:r:magisk:s0</code>.
     * If the user's su does not allow binder calls between su and app, Shizuku will switch to context <code>u:r:shell:s0</code>.
     * </p>
     *
     * @return SELinux context
     * @since Added from version 6
     */
    public static String getSELinuxContext() {
        if (serverContext != null) return serverContext;
        try {
            serverContext = requireService().getSELinuxContext();
        } catch (RemoteException e) {
            throw rethrowAsRuntimeException(e);
        } catch (SecurityException e) {
            // Shizuku pre-v11 and permission is not granted
            return null;
        }
        return serverContext;
    }

    public static class UserServiceArgs {

        final ComponentName componentName;
        int versionCode = 1;
        String processName;
        String tag;
        boolean debuggable = false;
        boolean daemon = true;
        boolean use32BitAppProcess = false;

        public UserServiceArgs(@NonNull ComponentName componentName) {
            this.componentName = componentName;
        }

        /**
         * Daemon controls if the service should be run as daemon mode.
         * <br>Under non-daemon mode, the service will be stopped when the app process is dead.
         * <br>Under daemon mode, the service will run forever until {@link Shizuku#unbindUserService(UserServiceArgs, ServiceConnection, boolean)} is called.
         * <p>For upward compatibility reason, {@code daemon} is {@code true} by default.
         *
         * @param daemon Daemon
         */
        public UserServiceArgs daemon(boolean daemon) {
            this.daemon = daemon;
            return this;
        }

        /**
         * Tag is used to distinguish different services.
         * <p>If you want to obfuscate the user service class, you need to set a stable tag.
         * <p>Each user has its own services: the same package in a work profile does not share them.
         * (Servers older than this library shared them between all users.)
         *
         * @param tag Tag
         */
        public UserServiceArgs tag(@NonNull String tag) {
            this.tag = tag;
            return this;
        }

        /**
         * Version code is used to distinguish different services.
         * <p>Use a different version code when the service code is updated, so that
         * the Shizuku or Sui server can recreate the user service for you.
         *
         * @param versionCode Version code
         */
        public UserServiceArgs version(int versionCode) {
            this.versionCode = versionCode;
            return this;
        }

        /**
         * Set if the service is debuggable. The process can be found when "Show all processes" is enabled.
         * <p>Servers may ignore this for an app that is not debuggable itself.
         *
         * @param debuggable Debuggable
         */
        public UserServiceArgs debuggable(boolean debuggable) {
            this.debuggable = debuggable;
            return this;
        }

        /**
         * Set if the name suffix of the user service process. The final process name will like
         * <code>com.example:suffix</code>.
         *
         * @param processNameSuffix Name suffix
         */
        public UserServiceArgs processNameSuffix(String processNameSuffix) {
            this.processName = processNameSuffix;
            return this;
        }

        /**
         * Set if the 32-bits app_process should be used on 64-bits devices.
         * <p>This method will not work on 64-bits only devices.
         * <p>You should NEVER use this method unless if you have special requirements.
         * <p><strong>Reasons:</strong>
         * <p><a href="https://developer.android.com/distribute/best-practices/develop/64-bit">Google has required since August 2019 that all apps submitted to Google Play are 64-bit.</a>
         * <p><a href="https://www.arm.com/blogs/blueprint/64-bit">ARM announced that all Arm Cortex-A CPU mobile cores will be 64-bit only from 2023.</a>
         *
         * @param use32BitAppProcess Use 32bit app_process
         */
        private UserServiceArgs use32BitAppProcess(boolean use32BitAppProcess) {
            this.use32BitAppProcess = use32BitAppProcess;
            return this;
        }

        private Bundle forAdd() {
            Bundle options = new Bundle();
            options.putParcelable(ShizukuApiConstants.USER_SERVICE_ARG_COMPONENT, componentName);
            options.putBoolean(ShizukuApiConstants.USER_SERVICE_ARG_DEBUGGABLE, debuggable);
            options.putInt(ShizukuApiConstants.USER_SERVICE_ARG_VERSION_CODE, versionCode);
            options.putBoolean(ShizukuApiConstants.USER_SERVICE_ARG_DAEMON, daemon);
            options.putBoolean(ShizukuApiConstants.USER_SERVICE_ARG_USE_32_BIT_APP_PROCESS, use32BitAppProcess);
            options.putString(ShizukuApiConstants.USER_SERVICE_ARG_PROCESS_NAME,
                    Objects.requireNonNull(processName, "process name suffix must not be null"));
            if (tag != null) {
                options.putString(ShizukuApiConstants.USER_SERVICE_ARG_TAG, tag);
            }
            return options;
        }

        private Bundle forRemove(boolean remove) {
            Bundle options = new Bundle();
            options.putParcelable(ShizukuApiConstants.USER_SERVICE_ARG_COMPONENT, componentName);
            if (tag != null) {
                options.putString(ShizukuApiConstants.USER_SERVICE_ARG_TAG, tag);
            }
            options.putBoolean(ShizukuApiConstants.USER_SERVICE_ARG_REMOVE, remove);
            return options;
        }
    }

    /**
     * User Service is similar to <a href="https://developer.android.com/guide/components/bound-services">Bound Services</a>.
     * The difference is that the service runs in a different process and as
     * the identity (Linux UID) of root (UID 0) or shell (UID 2000, if the
     * backend is Shizuku and user starts Shizuku with adb).
     * <p>
     * The user service can run under "Daemon mode".
     * Under "Daemon mode" (default behavior), the service will run forever
     * until you call the "unbind" method. Under "Non-daemon mode", the service
     * will be stopped when the process which called the "bind" method is dead.
     * <p>
     * When the "unbind" method is called, the user service will NOT be killed.
     * You need to implement a "destroy" method in your service. The transaction
     * code for that method is {@code 16777115} (use {@code 16777114} in aidl).
     * In this method, you can do some cleanup jobs and call
     * {@link System#exit(int)} in the end.
     * <p>
     * If the backend is Shizuku, whether in daemon mode or not, user service
     * will be killed when Shizuku service is stopped or restarted.
     * Shizuku sends binder to all Shizuku apps. Therefore, you only need to
     * start the user service again.
     * <p>
     * <b>Use Android APIs in user service:</b>
     * <p>
     * There is no restrictions on non-SDK APIs in user service process.
     * However, it is not an valid Android application process. Therefore,
     * even you can acquire an {@code Context} instance, many APIs, such as
     * {@code Context#registerReceiver} and {@code Context#getContentResolver}
     * will not work. You will need to dig into Android source code to find
     * out how things works, so that you will be able to implement your service
     * safely and elegantly.
     * <p>
     * Be aware that, to let the UserService to use the latest code, "Run/Debug congfigurations" -
     * "Always install with package manager" in Android Studio should be checked.
     *
     * @see UserServiceArgs
     * @since Added from version 10
     */
    public static void bindUserService(@NonNull UserServiceArgs args, @NonNull ServiceConnection conn) {
        ShizukuServiceConnection connection = ShizukuServiceConnections.get(args);
        connection.addConnection(conn);
        try {
            requireService().addUserService(connection, args.forAdd());
        } catch (RemoteException e) {
            throw rethrowAsRuntimeException(e);
        }
    }

    /**
     * Similar to {@link Shizuku#bindUserService(UserServiceArgs, ServiceConnection)},
     * but does not start user service if it is not running.
     *
     * @return service version if the service is running, -1 if the service is not running.
     * For Shizuku pre-v13, version is always 0 if service is running.
     * @see Shizuku#bindUserService(UserServiceArgs, ServiceConnection)
     * @since Added from version 12
     */
    public static int peekUserService(@NonNull UserServiceArgs args, @NonNull ServiceConnection conn) {
        ShizukuServiceConnection connection = ShizukuServiceConnections.get(args);
        connection.addConnection(conn);
        int result;
        try {
            Bundle bundle = args.forAdd();
            bundle.putBoolean(ShizukuApiConstants.USER_SERVICE_ARG_NO_CREATE, true);
            result = requireService().addUserService(connection, bundle);
        } catch (RemoteException e) {
            throw rethrowAsRuntimeException(e);
        }

        boolean atLeast13 = !Shizuku.isPreV11() && Shizuku.getVersion() >= 13;
        if (atLeast13) {
            return result;
        }

        // On pre-13, 0 is running
        if (result == 0) {
            return 0;
        }
        // Others are not running
        return -1;
    }

    /**
     * Remove user service.
     * <p>
     * You need to implement a "destroy" method in your service,
     * or the service will not be killed.
     *
     * @param conn   With {@code remove} false, the connection to remove, or null for all of this
     *               process's connections to the service. The others stay connected, and a service
     *               that is not a daemon ends once none is left.
     * @param remove Remove (kill) the remote user service.
     * @see Shizuku#bindUserService(UserServiceArgs, ServiceConnection)
     */
    public static void unbindUserService(@NonNull UserServiceArgs args, @Nullable ServiceConnection conn, boolean remove) {
        if (remove) {
            try {
                requireService().removeUserService(null /* (unused) */, args.forRemove(true));
            } catch (RemoteException e) {
                throw rethrowAsRuntimeException(e);
            }
        } else {
            /*
             * When unbindUserService remove=false is called, although the ShizukuServiceConnection
             * instance is removed from ShizukuServiceConnections, it still exists (since its a Binder),
             * and it will still receive "connected" "died" from the service, and then call the callback
             * of its ServiceConnection connections[].
             * This finally leads to the ServiceConnection#onServiceConnected/onServiceDisconnected being
             * called multiple times after bindUserService is called later, which is not expected.
             */

            ShizukuServiceConnection connection = ShizukuServiceConnections.get(args);

            // The server knows one connection per service of this process, shared by all of its
            // ServiceConnections: it goes with the last of them.
            if (conn != null && !connection.removeConnection(conn)) {
                return;
            }

            /*
             * For newer versions of the server, we can just call removeUserService with remove=false.
             * This will not kill the service, but will remove the ShizukuServiceConnection instance
             * from the server.
             */
            if (Shizuku.getVersion() >= 14 || Shizuku.getVersion() == 13 && Shizuku.getServerPatchVersion() >= 4) {
                try {
                    requireService().removeUserService(connection, args.forRemove(false));
                } catch (RemoteException e) {
                    throw rethrowAsRuntimeException(e);
                }
            }

            /*
             * As a solution for older versions of the server, we can clear the connections[] here.
             */
            connection.clearConnections();
            ShizukuServiceConnections.remove(connection);
        }
    }

    /**
     * Check if remote service has specific permission.
     *
     * @param permission permission name
     * @return PackageManager.PERMISSION_DENIED or PackageManager.PERMISSION_GRANTED
     */
    public static int checkRemotePermission(String permission) {
        if (serverUid == 0) return PackageManager.PERMISSION_GRANTED;
        try {
            return requireService().checkPermission(permission);
        } catch (RemoteException e) {
            throw rethrowAsRuntimeException(e);
        }
    }

    /**
     * Request permission.
     * <p>
     * Different from runtime permission, you need to add a listener to receive
     * the result.
     *
     * @param requestCode Application specific request code to match with a result
     *                    reported to {@link OnRequestPermissionResultListener#onRequestPermissionResult(int, int)}.
     * @see #addRequestPermissionResultListener(OnRequestPermissionResultListener)
     * @see #removeRequestPermissionResultListener(OnRequestPermissionResultListener)
     * @since Added from version 11
     */
    public static void requestPermission(int requestCode) {
        try {
            requireService().requestPermission(requestCode);
        } catch (RemoteException e) {
            throw rethrowAsRuntimeException(e);
        }
    }

    /**
     * Check if self has permission.
     *
     * @return Either {@link android.content.pm.PackageManager#PERMISSION_GRANTED}
     * or {@link android.content.pm.PackageManager#PERMISSION_DENIED}.
     * @since Added from version 11
     */
    public static int checkSelfPermission() {
        // Asked each time: the user can allow or deny this app in the manager while it runs, and
        // a value kept from before said so until the app was restarted.
        try {
            permissionGranted = requireService().checkSelfPermission();
        } catch (RemoteException e) {
            throw rethrowAsRuntimeException(e);
        }
        return permissionGranted ? PackageManager.PERMISSION_GRANTED : PackageManager.PERMISSION_DENIED;
    }

    /**
     * Should show UI with rationale before requesting the permission.
     *
     * @since Added from version 11
     */
    public static boolean shouldShowRequestPermissionRationale() {
        // Asked each time, like checkSelfPermission: an app allowed since in the manager was told
        // forever to explain why it asks.
        try {
            shouldShowRequestPermissionRationale = requireService().shouldShowRequestPermissionRationale();
        } catch (RemoteException e) {
            throw rethrowAsRuntimeException(e);
        }
        return shouldShowRequestPermissionRationale;
    }

    // --------------------- non-app ----------------------

    @RestrictTo(LIBRARY_GROUP_PREFIX)
    public static void exit() {
        try {
            requireService().exit();
        } catch (RemoteException e) {
            throw rethrowAsRuntimeException(e);
        }
    }

    @RestrictTo(LIBRARY_GROUP_PREFIX)
    public static void attachUserService(@NonNull IBinder binder, @NonNull Bundle options) {
        try {
            requireService().attachUserService(binder, options);
        } catch (RemoteException e) {
            throw rethrowAsRuntimeException(e);
        }
    }

    @RestrictTo(LIBRARY_GROUP_PREFIX)
    public static void dispatchPermissionConfirmationResult(int requestUid, int requestPid, int requestCode, @NonNull Bundle data) {
        try {
            requireService().dispatchPermissionConfirmationResult(requestUid, requestPid, requestCode, data);
        } catch (RemoteException e) {
            throw rethrowAsRuntimeException(e);
        }
    }

    @RestrictTo(LIBRARY_GROUP_PREFIX)
    public static int getFlagsForUid(int uid, int mask) {
        try {
            return requireService().getFlagsForUid(uid, mask);
        } catch (RemoteException e) {
            throw rethrowAsRuntimeException(e);
        }
    }

    @RestrictTo(LIBRARY_GROUP_PREFIX)
    public static void updateFlagsForUid(int uid, int mask, int value) {
        try {
            requireService().updateFlagsForUid(uid, mask, value);
        } catch (RemoteException e) {
            throw rethrowAsRuntimeException(e);
        }
    }

    @RestrictTo(LIBRARY_GROUP_PREFIX)
    public static int getServerPatchVersion() {
        return serverPatchVersion;
    }
}
