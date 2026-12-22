package rikka.shizuku.server.api;

import rikka.shizuku.server.util.ProcessTree;

import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;

import androidx.annotation.Nullable;

import java.io.IOException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import moe.shizuku.server.IRemoteProcess;
import rikka.shizuku.server.util.Logger;
import rikka.shizuku.server.util.ParcelFileDescriptorUtil;

public class RemoteProcessHolder extends IRemoteProcess.Stub {

    private static final Logger LOGGER = new Logger("RemoteProcessHolder");

    private final Process process;
    private final IBinder token;
    /** The uid of the app that started it, or -1. */
    private final int ownerUid;
    private final int pid;
    private DeathRecipient deathRecipient;

    /**
     * Which streams have been handed out. Once each: the pipe is closed here as it is written to
     * the reply, so keeping it only returned a closed one to a second caller, and a second pipe on
     * the same stream would have two threads taking turns at its bytes.
     */
    private boolean inTaken;
    private boolean outTaken;
    private boolean errTaken;

    public RemoteProcessHolder(Process process, IBinder token) {
        this(process, token, -1);
    }

    public RemoteProcessHolder(Process process, IBinder token, int ownerUid) {
        this.process = process;
        this.token = token;
        this.ownerUid = ownerUid;
        this.pid = ProcessTree.pidOf(process);

        if (token != null) {
            try {
                deathRecipient = () -> {
                    try {
                        if (alive()) {
                            destroy();
                            LOGGER.i("destroy process because the owner is dead");
                        }
                    } catch (Throwable e) {
                        LOGGER.w(e, "failed to destroy process");
                    }
                };
                token.linkToDeath(deathRecipient, 0);
            } catch (Throwable e) {
                // The owner is already gone, so its death will not be reported and nobody is left
                // to end the process.
                LOGGER.w(e, "linkToDeath; destroy process because the owner is dead");
                deathRecipient = null;
                destroy();
            }
        }
    }

    /** Whether the app's process that started it was known, and its death ends this one. */
    public boolean hasOwner() {
        return token != null;
    }

    private synchronized void unlinkDeath() {
        DeathRecipient recipient = deathRecipient;
        if (token != null && recipient != null) {
            deathRecipient = null;
            try {
                token.unlinkToDeath(recipient, 0);
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    public synchronized ParcelFileDescriptor getOutputStream() {
        if (outTaken) {
            throw new IllegalStateException("output stream was already taken");
        }
        try {
            ParcelFileDescriptor pipe = ParcelFileDescriptorUtil.pipeTo(process.getOutputStream());
            outTaken = true;
            return pipe;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public synchronized ParcelFileDescriptor getInputStream() {
        if (inTaken) {
            throw new IllegalStateException("input stream was already taken");
        }
        try {
            ParcelFileDescriptor pipe = ParcelFileDescriptorUtil.pipeFrom(process.getInputStream());
            inTaken = true;
            return pipe;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public synchronized ParcelFileDescriptor getErrorStream() {
        if (errTaken) {
            throw new IllegalStateException("error stream was already taken");
        }
        try {
            ParcelFileDescriptor pipe = ParcelFileDescriptorUtil.pipeFrom(process.getErrorStream());
            errTaken = true;
            return pipe;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * How many calls may wait for a process at once. Each holds one of the server's binder
     * threads (about 15, shared by every app) until its process ends, and once they are all
     * taken the server answers nobody. Clients built with the current library ask alive()
     * instead; this is for those built with an older one.
     */
    private static final int MAX_BLOCKING_WAITS = 6;

    private static final AtomicInteger BLOCKING_WAITS = new AtomicInteger();

    /** Takes one of the blocking waits, or throws when they are all in use. */
    private static void takeBlockingWait() {
        if (BLOCKING_WAITS.incrementAndGet() > MAX_BLOCKING_WAITS) {
            BLOCKING_WAITS.decrementAndGet();
            LOGGER.w("refused a blocking wait from uid %d: %d already in progress", Binder.getCallingUid(), MAX_BLOCKING_WAITS);
            throw new IllegalStateException("Too many processes are being waited for at once; poll alive() instead");
        }
    }

    @Override
    public int waitFor() {
        // One that has ended already takes no thread.
        if (!isRunning()) {
            unlinkDeath();
            return process.exitValue();
        }
        takeBlockingWait();
        try {
            return process.waitFor();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        } finally {
            BLOCKING_WAITS.decrementAndGet();
            unlinkDeath();
        }
    }

    /**
     * The exit value, once the process has ended. The owner's death is not watched for anymore
     * then: clients that poll alive() and exitValue() instead of waiting never called what let
     * it go, and the owner's binder kept this holder and its process for as long as the app ran.
     */
    @Override
    public int exitValue() {
        int value = process.exitValue();
        unlinkDeath();
        return value;
    }

    public int getOwnerUid() {
        return ownerUid;
    }

    /**
     * Ends the process with everything it started, for a revoke. [destroy] ends only the process
     * itself, which is what clients expect when they or their app end: some start a daemon on
     * purpose with {@code sh -c "... &"}.
     */
    public void destroyWithDescendants() {
        destroyWithDescendants(null);
    }

    /** As [destroyWithDescendants], reading the tree from [snapshot] when there is one. */
    public void destroyWithDescendants(@Nullable ProcessTree.Snapshot snapshot) {
        // Only while it runs: once it has ended and been reaped, its pid may be someone else's.
        if (isRunning()) {
            if (snapshot != null) {
                snapshot.kill(pid);
            } else {
                ProcessTree.kill(pid);
            }
        }
        destroy();
    }

    @Override
    public void destroy() {
        unlinkDeath();
        try {
            process.getOutputStream().close();
        } catch (Throwable ignored) {
        }
        try {
            process.getInputStream().close();
        } catch (Throwable ignored) {
        }
        try {
            process.getErrorStream().close();
        } catch (Throwable ignored) {
        }
        process.destroy();
    }

    private boolean exitNotified;

    @Override
    public boolean notifyExit(IBinder callback) {
        if (callback == null) return false;
        synchronized (this) {
            // One thread for each process at most.
            if (exitNotified) return false;
            exitNotified = true;
        }
        try {
            Thread thread = new Thread(null, () -> {
                while (true) {
                    try {
                        process.waitFor();
                        break;
                    } catch (InterruptedException ignored) {
                    }
                }
                Parcel data = Parcel.obtain();
                try {
                    callback.transact(IBinder.FIRST_CALL_TRANSACTION, data, null, IBinder.FLAG_ONEWAY);
                } catch (Throwable ignored) {
                    // The app is gone.
                } finally {
                    data.recycle();
                }
            }, "process-exit-" + pid, 64 * 1024);
            thread.setDaemon(true);
            thread.start();
            return true;
        } catch (Throwable e) {
            LOGGER.w(e, "notifyExit");
            return false;
        }
    }

    private boolean isRunning() {
        try {
            process.exitValue();
            return false;
        } catch (IllegalThreadStateException e) {
            return true;
        }
    }

    @Override
    public boolean alive() throws RemoteException {
        try {
            this.exitValue();
            return false;
        } catch (IllegalThreadStateException e) {
            return true;
        }
    }

    @Override
    public boolean waitForTimeout(long timeout, String unitName) throws RemoteException {
        TimeUnit unit = TimeUnit.valueOf(unitName);
        if (!isRunning()) {
            unlinkDeath();
            return true;
        }
        takeBlockingWait();
        try {
            return waitForTimeoutInternal(timeout, unit);
        } finally {
            BLOCKING_WAITS.decrementAndGet();
        }
    }

    private boolean waitForTimeoutInternal(long timeout, TimeUnit unit) throws RemoteException {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                boolean exited = process.waitFor(timeout, unit);
                if (exited) {
                    unlinkDeath();
                }
                return exited;
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
        long startTime = System.nanoTime();
        long rem = unit.toNanos(timeout);

        do {
            try {
                exitValue();
                unlinkDeath();
                return true;
            } catch (IllegalThreadStateException ex) {
                if (rem > 0) {
                    try {
                        Thread.sleep(
                                Math.min(TimeUnit.NANOSECONDS.toMillis(rem) + 1, 100));
                    } catch (InterruptedException e) {
                        throw new IllegalStateException();
                    }
                }
            }
            rem = unit.toNanos(timeout) - (System.nanoTime() - startTime);
        } while (rem > 0);
        return false;
    }
}
