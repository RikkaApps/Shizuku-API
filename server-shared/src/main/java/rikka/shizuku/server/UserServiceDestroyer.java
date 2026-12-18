package rikka.shizuku.server;

import static rikka.shizuku.ShizukuApiConstants.USER_SERVICE_TRANSACTION_destroy;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import rikka.shizuku.server.util.HandlerUtil;
import rikka.shizuku.server.util.Logger;
import rikka.shizuku.server.util.ProcessTree;

/**
 * Asks a user service to stop, and kills it if it has not a few seconds later.
 * <p>
 * Nothing here waits on the service. Its binder is in a process that runs an app's code, and a
 * ping or a request for its interface waits for that process to answer: one that is stopped or
 * holds its binder threads never does. Asked under the user service lock, on the main handler,
 * or on the binder thread of an attach, that left every app's services, revokes, uninstalls and
 * the manager waiting with it, and the kill was never even scheduled. So whether the service is
 * there is read from the kernel ({@link IBinder#isBinderAlive()}), and the request to stop, which
 * needs its interface, is made on threads of its own.
 */
final class UserServiceDestroyer {

    private static final Logger LOGGER = new Logger("UserServiceDestroyer");

    /** How long a service has to exit by itself once it is asked to. */
    static final long GRACE_MS = 5000;

    /**
     * A thread for each request under way: one service that never answers keeps its own, not
     * the next one's.
     */
    private static final ExecutorService REQUESTS = Executors.newCachedThreadPool(r -> {
        Thread thread = new Thread(r, "user-service-destroy");
        thread.setDaemon(true);
        return thread;
    });

    private UserServiceDestroyer() {
    }

    /**
     * Asks [binder]'s service to stop, and kills [pid] if it is still there after [GRACE_MS]
     * and the server started it for an app. [what] names it in the log.
     */
    static void destroy(IBinder binder, int pid, String what) {
        if (binder == null || !binder.isBinderAlive()) {
            return;
        }

        // Scheduled first, whatever the request below does: the kill is what a service that
        // does not exit when asked gets.
        if (pid > 0) {
            HandlerUtil.getMainHandler().postDelayed(() -> {
                if (!binder.isBinderAlive()) {
                    return;
                }
                // The pid was sent with the binder: killed only if the server started it.
                if (ProcessTree.isStartedForApp(pid)) {
                    LOGGER.w("%s did not exit when asked; killing pid %d", what, pid);
                    ProcessTree.kill(pid);
                } else {
                    LOGGER.w("%s did not exit when asked; pid %d is not a user service, not killed", what, pid);
                }
            }, GRACE_MS);
        }

        REQUESTS.execute(() -> {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(binder.getInterfaceDescriptor());
                binder.transact(USER_SERVICE_TRANSACTION_destroy, data, reply, Binder.FLAG_ONEWAY);
            } catch (Throwable e) {
                LOGGER.w("Failed to call destroy on %s", what);
            } finally {
                data.recycle();
                reply.recycle();
            }
        });
    }
}
