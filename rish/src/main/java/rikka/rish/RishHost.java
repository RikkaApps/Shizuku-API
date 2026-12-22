package rikka.rish;

import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.util.Log;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public class RishHost {

    private static final String TAG = "RishHost";

    /** Debug lines only when asked for with setprop log.tag.<TAG> DEBUG. */
    private static final boolean DEBUG = Log.isLoggable(TAG, Log.DEBUG);

    /** Of a process that ended in a way nobody could tell. */
    private static final int EXIT_CODE_UNKNOWN = 255;

    private static final long NOT_EXITED = -1;

    /** How long to wait for a process that has closed its output to actually end. */
    private static final long EXIT_TIMEOUT_MS = 10 * 1000;

    // libcore/ojluni/src/main/java/java/lang/ProcessImpl.java

    /** The most the arguments or the environment may take: far more than a command line needs. */
    private static final int MAX_BLOCK_BYTES = 1024 * 1024;

    private static byte[] createCBytesForStringArray(String[] array) {
        if (array == null) {
            return null;
        }

        byte[][] bytes = new byte[array.length][];
        long count = bytes.length; // For added NUL bytes
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = array[i] != null ? array[i].getBytes() : new byte[0];
            count += bytes[i].length;
            if (count > MAX_BLOCK_BYTES) {
                throw new IllegalArgumentException("Arguments or environment too large");
            }
        }
        byte[] block = new byte[(int) count];
        int i = 0;
        for (byte[] arg : bytes) {
            System.arraycopy(arg, 0, block, i, arg.length);
            i += arg.length + 1;
            // No need to write NUL bytes explicitly
        }
        return block;
    }

    private static byte[] createCBytesForString(String s) {
        if (s == null) {
            return null;
        }

        byte[] bytes = s.getBytes();
        byte[] result = new byte[bytes.length + 1];
        System.arraycopy(bytes, 0,
                result, 0,
                bytes.length);
        result[result.length - 1] = (byte) 0;
        return result;
    }

    private static int detachFd(ParcelFileDescriptor pfd) {
        if (pfd == null) {
            return -1;
        }
        return pfd.detachFd();
    }

    private final String[] args;
    private final String[] env;
    private final String dir;
    private final byte tty;
    // Kept until start() hands them to the native code, so they are closed on any failure first.
    private final ParcelFileDescriptor stdin;
    private final ParcelFileDescriptor stdout;
    private final ParcelFileDescriptor stderr;
    private volatile int pid = -1;
    private volatile int exitCode = EXIT_CODE_UNKNOWN;
    private volatile long exitedAt = NOT_EXITED;
    private final CountDownLatch exited = new CountDownLatch(1);

    public RishHost(
            String[] args, String[] env, String dir,
            byte tty,
            ParcelFileDescriptor stdin, ParcelFileDescriptor stdout, ParcelFileDescriptor stderr) {

        this.args = args != null ? args : new String[0];
        this.env = env;
        this.dir = dir;
        this.tty = tty;
        this.stdin = stdin;
        this.stdout = stdout;
        this.stderr = stderr;
    }

    private static void closeQuietly(ParcelFileDescriptor pfd) {
        if (pfd != null) {
            try {
                pfd.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * Fork and execute, start transfer threads.
     */
    public void start() {
        if (DEBUG) Log.d(TAG, "start");


        byte[] argBlock;
        byte[] envBlock;
        byte[] dirBlock;
        try {
            argBlock = createCBytesForStringArray(args);
            envBlock = createCBytesForStringArray(env);
            dirBlock = createCBytesForString(dir);
        } catch (Throwable tr) {
            closeQuietly(stdin);
            closeQuietly(stdout);
            closeQuietly(stderr);
            throw tr;
        }

        // From here the native code owns the descriptors, and closes them if it fails.
        pid = start(
                argBlock, args.length,
                envBlock, env != null ? env.length : -1,
                dirBlock,
                tty, detachFd(stdin), detachFd(stdout), detachFd(stderr));
        if (pid <= 0) {
            throw new IllegalStateException("Unable to start rish host");
        }

        new Thread(() -> {
            try {
                int code = waitFor(pid);
                exitCode = code >= 0 ? code : EXIT_CODE_UNKNOWN;
            } finally {
                exitedAt = SystemClock.elapsedRealtime();
                exited.countDown();
            }
        }, "rish-wait-" + pid).start();
    }

    public int getPid() {
        return pid;
    }

    /** The uid of the app that opened the session, or -1. */
    volatile int ownerUid = -1;

    /** Whether the process has not ended yet, so its pid is still its own. */
    boolean isRunning() {
        return pid > 0 && exitedAt == NOT_EXITED;
    }

    /** Whether the process has ended and been waited for, so its exit code is known. */
    boolean hasExited() {
        return exitedAt != NOT_EXITED;
    }

    /** Whether the process ended more than [ms] milliseconds ago. */
    boolean exitedLongerAgoThan(long ms) {
        long at = exitedAt;
        return at != NOT_EXITED && SystemClock.elapsedRealtime() - at > ms;
    }

    /**
     * The exit code of the process.
     *
     * The client asks as soon as the output has ended, which is a moment before the process has
     * been waited for, so this waits for that.
     */
    public int getExitCode() {
        try {
            if (!exited.await(EXIT_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                Log.w(TAG, "Process " + pid + " has not exited yet");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return exitCode;
    }

    public void setWindowSize(long size) {
        if (DEBUG) Log.d(TAG, "setWindowSize");

        setWindowSize(pid, size);
    }

    private static native int start(
            byte[] argBlock, int argc,
            byte[] envBlock, int envc,
            byte[] dirBlock,
            byte tty, int stdin, int stdout, int stderr);

    private static native void setWindowSize(int pid, long size);

    private static native int waitFor(int pid);
}
