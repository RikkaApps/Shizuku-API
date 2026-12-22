package rikka.rish;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.Map;
import java.util.List;
import java.util.Iterator;
import java.util.ArrayList;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

public abstract class RishService {

    private static final String TAG = "RishService";

    /** Debug lines only when asked for with setprop log.tag.<TAG> DEBUG. */
    private static final boolean DEBUG = Log.isLoggable(TAG, Log.DEBUG);

    /**
     * By the client's uid and pid (see [clientKey]). An ended one stays until its exit code has
     * been asked for.
     */
    private static final Map<Long, RishHost> HOSTS = new ConcurrentHashMap<>();

    /**
     * The calling client: its pid alone could be another app's by the time it asks, the first one
     * having ended without asking for its exit code.
     */
    private static long clientKey() {
        return (((long) Binder.getCallingUid()) << 32) | (Binder.getCallingPid() & 0xffffffffL);
    }

    /**
     * Every session still running, whoever opened it. [HOSTS] keeps only the last one of each
     * pid, which is all the window size and exit code are asked by, so a revoke ends these.
     */
    private static final Set<RishHost> RUNNING = ConcurrentHashMap.newKeySet();

    /**
     * How many binder threads may wait for an exit code at once: each waits up to ten seconds,
     * and the server has few of them for every client.
     */
    private static final int MAX_EXIT_CODE_WAITS = 6;
    private static final AtomicInteger EXIT_CODE_WAITS = new AtomicInteger();

    private static final long EXIT_CODE_KEPT_MS = 60 * 1000;

    private static final boolean IS_ROOT = Os.getuid() == 0;

    private void createHost(
            String[] args, String[] env, String dir,
            byte tty,
            ParcelFileDescriptor stdin, ParcelFileDescriptor stdout, ParcelFileDescriptor stderr) {

        RishConfig.requireLibrary();

        long client = clientKey();

        // Termux app set PATH and LD_PRELOAD to Termux's internal path.
        // Adb does not have sufficient permissions to access such places.

        // Under adb, users need to set RISH_PRESERVE_ENV=1 to preserve env.
        // Under root, keep env unless RISH_PRESERVE_ENV=0 is set.

        boolean allowEnv = IS_ROOT;
        if (env != null) {
            for (String e : env) {
                if ("RISH_PRESERVE_ENV=1".equals(e)) {
                    allowEnv = true;
                    break;
                } else if ("RISH_PRESERVE_ENV=0".equals(e)) {
                    allowEnv = false;
                    break;
                }
            }
        }
        if (!allowEnv) {
            env = null;
        }

        // The ones whose client never came back for the exit code.
        HOSTS.values().removeIf(old -> old.exitedLongerAgoThan(EXIT_CODE_KEPT_MS));
        RUNNING.removeIf(old -> !old.isRunning());

        final RishHost host = new RishHost(args, onCreateEnv(env, Binder.getCallingUid()), dir, tty, stdin, stdout, stderr);
        host.ownerUid = Binder.getCallingUid();
        // Started first: one that could not be started has no process to resize or ask about.
        host.start();
        RUNNING.add(host);
        HOSTS.put(client, host);
        if (DEBUG) Log.d(TAG, "Forked " + host.getPid());
        try {
            enforceCallingPermission("createHost");
        } catch (SecurityException e) {
            // Revoked since the check before this, and the revoke may have looked for this app's
            // sessions before this one was there.
            RUNNING.remove(host);
            HOSTS.remove(client, host);
            if (host.isRunning()) {
                killSession(host.getPid());
            }
            throw e;
        }
    }

    /** Ends a session just started: its shell, and what it has started in its own group. */
    private static void killSession(int pid) {
        for (int target : new int[]{-pid, pid}) {
            try {
                Os.kill(target, OsConstants.SIGKILL);
            } catch (ErrnoException ignored) {
                // Not a group of its own yet, or gone already.
            }
        }
    }

    private void setWindowSize(long size) {
        RishHost host = HOSTS.get(clientKey());
        if (host == null) {
            if (DEBUG) Log.d(TAG, "Not existing host created by " + Binder.getCallingPid());
            return;
        }

        host.setWindowSize(size);
    }

    private int getExitCode() {
        long client = clientKey();

        RishHost host = HOSTS.get(client);
        if (host == null) {
            if (DEBUG) Log.d(TAG, "Not existing host created by " + Binder.getCallingPid());
            return -1;
        }

        int exitCode;
        if (host.hasExited()) {
            exitCode = host.getExitCode();
        } else {
            if (EXIT_CODE_WAITS.incrementAndGet() > MAX_EXIT_CODE_WAITS) {
                EXIT_CODE_WAITS.decrementAndGet();
                throw new IllegalStateException("Too many waits for an exit code at once");
            }
            try {
                exitCode = host.getExitCode();
            } finally {
                EXIT_CODE_WAITS.decrementAndGet();
            }
        }
        HOSTS.remove(client, host);
        return exitCode;
    }

    /**
     * Takes away the sessions [uid] opened that still run, and returns their pids, for the caller
     * to end with what they started. For a revoke: a session otherwise ends only when its client
     * closes it, and anything it put in the background goes on after that.
     */
    public List<Integer> takeRunningPidsOfUid(int uid) {
        List<Integer> pids = new ArrayList<>();
        Iterator<RishHost> running = RUNNING.iterator();
        while (running.hasNext()) {
            RishHost host = running.next();
            if (host.ownerUid == uid) {
                if (host.isRunning()) {
                    pids.add(host.getPid());
                }
                running.remove();
            }
        }
        Iterator<Map.Entry<Long, RishHost>> it = HOSTS.entrySet().iterator();
        while (it.hasNext()) {
            RishHost host = it.next().getValue();
            if (host.ownerUid == uid) {
                if (host.isRunning() && !pids.contains(host.getPid())) {
                    pids.add(host.getPid());
                }
                it.remove();
            }
        }
        return pids;
    }

    /**
     * The environment of a session [uid] opens: [env] as the client sent it, or null to inherit
     * this process's. For the server to mark what it starts for each app.
     */
    protected String[] onCreateEnv(String[] env, int uid) {
        return env;
    }

    public abstract void enforceCallingPermission(String func);

    private static void closeQuietly(ParcelFileDescriptor fd) {
        if (fd == null) return;
        try {
            fd.close();
        } catch (Throwable ignored) {
        }
    }

    public boolean onTransact(int code, @NonNull Parcel data, @Nullable Parcel reply, int flags) {
        if (code == RishConfig.getTransactionCode(RishConfig.TRANSACTION_createHost)) {
            if (DEBUG) Log.d(TAG, "TRANSACTION_createHost");

            enforceCallingPermission("createHost");

            if (reply == null || (flags & IBinder.FLAG_ONEWAY) != 0) {
                return true;
            }

            ParcelFileDescriptor stdin = null;
            ParcelFileDescriptor stdout = null;
            ParcelFileDescriptor stderr = null;
            byte tty;
            String[] args;
            String[] env;
            String dir;
            try {
                data.enforceInterface(RishConfig.getInterfaceToken());
                tty = data.readByte();
                stdin = data.readFileDescriptor();
                stdout = data.readFileDescriptor();
                if ((tty & RishConstants.ATTY_ERR) == 0) {
                    stderr = data.readFileDescriptor();
                }
                args = data.createStringArray();
                env = data.createStringArray();
                dir = data.readString();
                createHost(args, env, dir, tty, stdin, stdout, stderr);
            } catch (RuntimeException e) {
                // A request that does not read whole, or a session that could not be made: the
                // descriptors it carried are not kept. Once handed to a session these are
                // detached, and closing them does nothing.
                closeQuietly(stdin);
                closeQuietly(stdout);
                closeQuietly(stderr);
                throw e;
            }
            reply.writeNoException();
            return true;
        } else if (code == RishConfig.getTransactionCode(RishConfig.TRANSACTION_setWindowSize)) {
            if (DEBUG) Log.d(TAG, "TRANSACTION_setWindowSize");

            enforceCallingPermission("setWindowSize");

            data.enforceInterface(RishConfig.getInterfaceToken());
            long size = data.readLong();
            setWindowSize(size);
            if (reply != null) {
                reply.writeNoException();
            }
            return true;
        } else if (code == RishConfig.getTransactionCode(RishConfig.TRANSACTION_getExitCode)) {
            if (DEBUG) Log.d(TAG, "TRANSACTION_getExitCode");

            enforceCallingPermission("getExitCode");

            data.enforceInterface(RishConfig.getInterfaceToken());
            int exitCode = getExitCode();
            if (reply != null) {
                reply.writeNoException();
                reply.writeInt(exitCode);
            }
            return true;
        }
        return false;
    }

}
