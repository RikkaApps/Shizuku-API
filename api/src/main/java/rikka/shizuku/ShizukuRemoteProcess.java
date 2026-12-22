package rikka.shizuku;

import android.os.Binder;
import android.os.DeadObjectException;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.Parcelable;
import android.os.RemoteException;
import android.util.ArraySet;
import android.util.Log;

import java.io.InputStream;
import java.io.OutputStream;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import moe.shizuku.server.IRemoteProcess;

public class ShizukuRemoteProcess extends Process implements Parcelable {

    private static final Set<ShizukuRemoteProcess> CACHE = Collections.synchronizedSet(new ArraySet<>());

    private static final String TAG = "ShizukuRemoteProcess";

    /**
     * Never cleared, also not when the remote process dies: a call on a dead binder fails with a
     * RemoteException that every method here handles, while a field cleared from a binder thread
     * failed with a NullPointerException in whichever method was running.
     */
    private final IRemoteProcess remote;
    private OutputStream os;
    private InputStream is;
    private InputStream es;

    private volatile IBinder.DeathRecipient deathRecipient;

    /** Released when the server says the process has ended, or is gone itself. */
    private final CountDownLatch exited = new CountDownLatch(1);
    /** What the server calls then. Asked for once, and held here for as long as this is. */
    private IBinder exitCallback;
    private boolean exitCallbackTaken;

    ShizukuRemoteProcess(IRemoteProcess remote) {
        this.remote = remote;

        // The reference to the binder object must be hold. Added before the death is listened for,
        // or a process that dies in between would be removed first and then stay in here.
        CACHE.add(this);

        // Held by this object, which the cache holds: recent Android versions may hold a death
        // recipient only weakly, and once collected this object would stay in the cache for good.
        deathRecipient = () -> {
            Log.v(TAG, "remote process is dead");

            CACHE.remove(ShizukuRemoteProcess.this);
            exited.countDown();
        };
        try {
            this.remote.asBinder().linkToDeath(deathRecipient, 0);
        } catch (RemoteException e) {
            Log.e(TAG, "linkToDeath", e);
            CACHE.remove(this);
        }
    }

    /** Takes this out of the cache, and stops watching for the remote's death, now done with. */
    private void release() {
        CACHE.remove(this);
        IBinder.DeathRecipient recipient = deathRecipient;
        if (recipient != null) {
            deathRecipient = null;
            try {
                remote.asBinder().unlinkToDeath(recipient, 0);
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    public synchronized OutputStream getOutputStream() {
        if (os == null) {
            try {
                os = new ParcelFileDescriptor.AutoCloseOutputStream(remote.getOutputStream());
            } catch (RemoteException e) {
                throw new RuntimeException(e);
            }
        }
        return os;
    }

    @Override
    public synchronized InputStream getInputStream() {
        if (is == null) {
            try {
                is = new ParcelFileDescriptor.AutoCloseInputStream(remote.getInputStream());
            } catch (RemoteException e) {
                throw new RuntimeException(e);
            }
        }
        return is;
    }

    @Override
    public synchronized InputStream getErrorStream() {
        if (es == null) {
            try {
                es = new ParcelFileDescriptor.AutoCloseInputStream(remote.getErrorStream());
            } catch (RemoteException e) {
                throw new RuntimeException(e);
            }
        }
        return es;
    }

    /** How long to sleep between two looks at the remote process, at most. */
    private static final long POLL_MAX_MS = 200;

    /** As [POLL_MAX_MS], when the server tells of the end: only in case that gets lost. */
    private static final long CALLBACK_POLL_MS = 30 * 1000;

    /** Whether the server will release [exited] at the end of the process; asked of it once. */
    private synchronized boolean notifiedOfExit() {
        if (exitCallback == null) {
            exitCallback = new Binder() {
                @Override
                protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
                    if (code == IBinder.FIRST_CALL_TRANSACTION) {
                        exited.countDown();
                        return true;
                    }
                    return super.onTransact(code, data, reply, flags);
                }
            };
            try {
                exitCallbackTaken = remote.notifyExit(exitCallback);
            } catch (Throwable e) {
                Log.v(TAG, "notifyExit", e);
            }
        }
        return exitCallbackTaken;
    }

    /**
     * Waits a moment for the process to end, [leftMs] at most; [sleep] is how long the last wait
     * was. A command that ends at once is looked at a few times, and the server is asked to tell
     * of the end only of one that goes on. An older server can't: it is asked again and again.
     */
    private long pause(long sleep, long leftMs) throws InterruptedException {
        if (sleep >= 40 && notifiedOfExit() && exited.getCount() > 0) {
            exited.await(Math.min(CALLBACK_POLL_MS, leftMs), TimeUnit.MILLISECONDS);
            return sleep;
        }
        Thread.sleep(Math.min(sleep, leftMs));
        return Math.min(sleep * 2, POLL_MAX_MS);
    }

    /**
     * Waits for the process to end.
     * <p>
     * Told by the server, or asked at intervals, rather than with one blocking call: a blocking
     * call keeps one of the server's few binder threads for as long as the process runs, and once
     * a handful of apps wait on long commands, the server stops answering anyone.
     */
    @Override
    public int waitFor() throws InterruptedException {
        try {
            long sleep = 5;
            while (remote.alive()) {
                sleep = pause(sleep, Long.MAX_VALUE);
            }
            int code = remote.exitValue();
            release();
            return code;
        } catch (RemoteException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public int exitValue() {
        try {
            // Throws while the process runs. Ended, it is done with: an app that asks alive() and
            // exitValue() rather than waiting would otherwise leave it in the cache for good,
            // with the server's side of it.
            int code = remote.exitValue();
            release();
            return code;
        } catch (RemoteException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public void destroy() {
        release();
        try {
            remote.destroy();
        } catch (DeadObjectException e) {
            // The server is gone, and the process with it.
            Log.v(TAG, "destroy: remote process is already dead");
        } catch (RemoteException e) {
            throw new RuntimeException(e);
        }
    }

    public boolean alive() {
        try {
            boolean alive = remote.alive();
            if (!alive) {
                release();
            }
            return alive;
        } catch (DeadObjectException e) {
            release();
            return false;
        } catch (RemoteException e) {
            throw new RuntimeException(e);
        }
    }

    /** Like {@link #waitFor()}, for at most {@code timeout}. */
    public boolean waitForTimeout(long timeout, TimeUnit unit) throws InterruptedException {
        try {
            long deadline = System.nanoTime() + unit.toNanos(timeout);
            long sleep = 5;
            while (remote.alive()) {
                long left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (left <= 0) {
                    return false;
                }
                sleep = pause(sleep, left);
            }
            release();
            return true;
        } catch (RemoteException e) {
            throw new RuntimeException(e);
        }
    }

    public IBinder asBinder() {
        return remote.asBinder();
    }

    private ShizukuRemoteProcess(Parcel in) {
        remote = IRemoteProcess.Stub.asInterface(in.readStrongBinder());
    }

    public static final Creator<ShizukuRemoteProcess> CREATOR = new Creator<ShizukuRemoteProcess>() {
        @Override
        public ShizukuRemoteProcess createFromParcel(Parcel in) {
            return new ShizukuRemoteProcess(in);
        }

        @Override
        public ShizukuRemoteProcess[] newArray(int size) {
            return new ShizukuRemoteProcess[size];
        }
    };

    @Override
    public int describeContents() {
        return 0;
    }

    @Override
    public void writeToParcel(Parcel dest, int flags) {
        dest.writeStrongBinder(remote.asBinder());
    }
}
