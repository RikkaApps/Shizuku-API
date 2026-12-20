package rikka.shizuku.server;

import static rikka.shizuku.ShizukuApiConstants.USER_SERVICE_TRANSACTION_destroy;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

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
     * A few threads for the requests: one service that never answers keeps one, not the next
     * one's. Bounded, with a short queue: services that never answer could otherwise hold a
     * thread each for good. A request dropped when all are taken loses nothing the kill below
     * does not do.
     */
    private static final ThreadPoolExecutor REQUESTS = new ThreadPoolExecutor(
            4, 4, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(16), r -> {
        Thread thread = new Thread(r, "user-service-destroy");
        thread.setDaemon(true);
        return thread;
    }, (r, executor) -> LOGGER.w("Too many user services did not answer; a stop request is dropped"));

    /** The kills after [GRACE_MS]: reading /proc for them is kept off the main thread. */
    private static final ScheduledExecutorService KILLS = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "user-service-kill");
        thread.setDaemon(true);
        return thread;
    });

    static {
        REQUESTS.allowCoreThreadTimeOut(true);
    }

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
            KILLS.schedule(() -> {
                // The proxy learns of a death only through a call or an obituary, so a service that
                // exited may still look alive here: its process says.
                if (!binder.isBinderAlive() || ProcessTree.hasEnded(pid)) {
                    return;
                }
                // The pid was sent with the binder: killed only if the server started it.
                if (ProcessTree.isStartedForApp(pid)) {
                    LOGGER.w("%s did not exit when asked; killing pid %d", what, pid);
                    ProcessTree.kill(pid);
                } else {
                    LOGGER.w("%s did not exit when asked; pid %d is not a user service, not killed", what, pid);
                }
            }, GRACE_MS, TimeUnit.MILLISECONDS);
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
