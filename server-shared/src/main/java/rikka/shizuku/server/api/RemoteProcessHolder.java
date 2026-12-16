package rikka.shizuku.server.api;

import rikka.shizuku.server.util.ProcessTree;

import android.os.Build;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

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

    @Override
    public int waitFor() {
        try {
            return process.waitFor();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        } finally {
            unlinkDeath();
        }
    }

    @Override
    public int exitValue() {
        return process.exitValue();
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
        // Only while it runs: once it has ended and been reaped, its pid may be someone else's.
        if (isRunning()) {
            ProcessTree.kill(pid);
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
