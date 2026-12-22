package rikka.shizuku.server.util;

import android.system.Os;
import android.system.OsConstants;

import java.io.File;
import java.io.FileInputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Ends a process together with everything it started.
 * <p>
 * Killing a process does not kill its children: a command run through {@code sh}, or anything
 * put in the background, is handed to init and keeps running with the server's privileges.
 */
public final class ProcessTree {

    private static final Logger LOGGER = new Logger("ProcessTree");

    private ProcessTree() {
    }

    /** The pid of a process started by {@link Runtime#exec}, or -1 when it can't be read. */
    public static int pidOf(Process process) {
        try {
            Field field = process.getClass().getDeclaredField("pid");
            field.setAccessible(true);
            return field.getInt(process);
        } catch (Throwable tr) {
            LOGGER.w(tr, "pid of %s", process.getClass().getName());
            return -1;
        }
    }

    /**
     * The real uid a process runs as, or -1 when it is gone.
     * <p>
     * From the "Uid:" line of its status, not from who owns its /proc files: those are reported
     * as root's for a process that made itself non-dumpable, which is one prctl away.
     */
    public static int uidOf(int pid) {
        String status = read(new File("/proc/" + pid + "/status"), 4096);
        if (status == null) {
            return -1;
        }
        for (String line : status.split("\n")) {
            if (line.startsWith("Uid:")) {
                String[] fields = line.substring(4).trim().split("\\s+");
                try {
                    return Integer.parseInt(fields[0]);
                } catch (NumberFormatException e) {
                    return -1;
                }
            }
        }
        return -1;
    }

    /**
     * Set on every process started for an app, with the app's uid: what that process starts
     * inherits it, so it is found again after its parent has ended and init has taken it over.
     */
    public static final String OWNER_ENV = "SHIZUKU_CLIENT_UID";

    /**
     * [env] for a process started for [uid]: the given one, or this process's own when null,
     * with [OWNER_ENV] set to [uid].
     */
    public static String[] withOwner(String[] env, int uid) {
        List<String> result = new ArrayList<>();
        if (env != null) {
            for (String entry : env) {
                if (entry != null && !entry.startsWith(OWNER_ENV + "=")) {
                    result.add(entry);
                }
            }
        } else {
            for (Map.Entry<String, String> entry : System.getenv().entrySet()) {
                if (!OWNER_ENV.equals(entry.getKey())) {
                    result.add(entry.getKey() + "=" + entry.getValue());
                }
            }
        }
        result.add(OWNER_ENV + "=" + uid);
        return result.toArray(new String[0]);
    }

    /**
     * Whether [pid] was started for an app: its environment has [OWNER_ENV]. For a pid that came
     * from outside, before it is killed: only those are ever ours to end.
     */
    public static boolean isStartedForApp(int pid) {
        if (pid <= 1 || pid == Os.getpid() || uidOf(pid) != Os.getuid()) {
            return false;
        }
        byte[] environ = readBytes(new File("/proc/" + pid + "/environ"), 256 * 1024);
        if (environ == null) {
            return false;
        }
        byte[] prefix = (OWNER_ENV + "=").getBytes(StandardCharsets.UTF_8);
        int start = 0;
        while (start < environ.length) {
            int end = start;
            while (end < environ.length && environ[end] != 0) end++;
            if (end - start > prefix.length) {
                boolean same = true;
                for (int i = 0; i < prefix.length; i++) {
                    if (environ[start + i] != prefix[i]) {
                        same = false;
                        break;
                    }
                }
                if (same) return true;
            }
            start = end + 1;
        }
        return false;
    }

    /**
     * Kills every process of this process's uid whose environment says it was started for [uid],
     * with SIGKILL, and returns how many. This one is never among them.
     */
    public static int killOwnedBy(int uid) {
        int myUid = Os.getuid();
        int myPid = Os.getpid();
        byte[] tag = (OWNER_ENV + "=" + uid).getBytes(StandardCharsets.UTF_8);
        int killed = 0;
        File[] entries = new File("/proc").listFiles();
        if (entries == null) {
            return 0;
        }
        for (File entry : entries) {
            int pid = parsePid(entry.getName());
            if (pid <= 0 || pid == myPid || uidOf(pid) != myUid) {
                continue;
            }
            byte[] environ = readBytes(new File(entry, "environ"), 256 * 1024);
            if (environ != null && hasEntry(environ, tag)) {
                try {
                    Os.kill(pid, OsConstants.SIGKILL);
                    killed++;
                } catch (Throwable ignored) {
                    // Gone already.
                }
            }
        }
        return killed;
    }

    /** Whether the NUL-separated [environ] holds exactly the entry [tag]. */
    private static boolean hasEntry(byte[] environ, byte[] tag) {
        int start = 0;
        while (start < environ.length) {
            int end = start;
            while (end < environ.length && environ[end] != 0) end++;
            if (end - start == tag.length) {
                boolean same = true;
                for (int i = 0; i < tag.length; i++) {
                    if (environ[start + i] != tag[i]) {
                        same = false;
                        break;
                    }
                }
                if (same) return true;
            }
            start = end + 1;
        }
        return false;
    }

    private static int parsePid(String name) {
        if (name.isEmpty() || !Character.isDigit(name.charAt(0))) {
            return -1;
        }
        try {
            return Integer.parseInt(name);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** Up to [max] bytes of [file], or null. Not java.nio.file: Android 7 has none. */
    private static byte[] readBytes(File file, int max) {
        try (FileInputStream in = new FileInputStream(file)) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int length;
            while (out.size() < max && (length = in.read(buffer)) > 0) {
                out.write(buffer, 0, length);
            }
            return out.toByteArray();
        } catch (Throwable tr) {
            return null;
        }
    }

    private static String read(File file, int max) {
        byte[] bytes = readBytes(file, max);
        return bytes != null ? new String(bytes, StandardCharsets.UTF_8) : null;
    }

    /**
     * Kills [pid] and all of its descendants that run as this process's uid, with SIGKILL.
     * <p>
     * The whole tree is read first, then killed: a parent killed first would hand its children
     * to init, and they could not be found through it anymore. Reads all of /proc: to end
     * several trees at once, take one [Snapshot] and kill each through it.
     */
    public static void kill(int pid) {
        if (pid <= 1 || pid == Os.getpid()) {
            return;
        }
        new Snapshot().kill(pid);
    }

    /**
     * Who is whose parent, read from /proc once. A revoke ends many processes, and reading all
     * of /proc for each one was most of its cost.
     */
    public static final class Snapshot {

        private final Map<Integer, List<Integer>> children = readChildren();

        /** As [ProcessTree.kill], with the parents as they were when this was taken. */
        public void kill(int pid) {
            int myPid = Os.getpid();
            // Never init, and never the server: one of its ancestors would reach it through here.
            if (pid <= 1 || pid == myPid) {
                return;
            }
            int myUid = Os.getuid();
            List<Integer> tree = new ArrayList<>();
            tree.add(pid);
            tree.addAll(descendantsOf(children, pid));
            for (int p : tree) {
                if (p <= 1 || p == myPid) {
                    continue;
                }
                // Not one that runs as someone else (su, run-as): not ours to end.
                if (uidOf(p) != myUid) {
                    continue;
                }
                try {
                    Os.kill(p, OsConstants.SIGKILL);
                } catch (Throwable ignored) {
                    // Gone already.
                }
            }
        }
    }

    /** Every process below [pid], read from /proc. */
    static List<Integer> descendantsOf(int pid) {
        return descendantsOf(readChildren(), pid);
    }

    /** Each pid's children, from every /proc/<pid>/stat. */
    private static Map<Integer, List<Integer>> readChildren() {
        Map<Integer, List<Integer>> children = new HashMap<>();
        File[] entries = new File("/proc").listFiles();
        if (entries != null) {
            for (File entry : entries) {
                int child = parsePid(entry.getName());
                if (child <= 0) {
                    continue;
                }
                int ppid = parentOf(entry);
                if (ppid > 0) {
                    List<Integer> list = children.get(ppid);
                    if (list == null) {
                        list = new ArrayList<>();
                        children.put(ppid, list);
                    }
                    list.add(child);
                }
            }
        }
        return children;
    }

    private static List<Integer> descendantsOf(Map<Integer, List<Integer>> children, int pid) {
        List<Integer> result = new ArrayList<>();
        java.util.Set<Integer> seen = new java.util.HashSet<>();
        List<Integer> queue = new ArrayList<>();
        queue.add(pid);
        seen.add(pid);
        for (int i = 0; i < queue.size(); i++) {
            List<Integer> list = children.get(queue.get(i));
            if (list == null) {
                continue;
            }
            for (int child : list) {
                // A loop in what was read while processes came and went must not run forever.
                if (seen.add(child)) {
                    result.add(child);
                    queue.add(child);
                }
            }
        }
        return result;
    }

    /** Whether [pid] is gone, or a zombie waiting to be reaped. */
    public static boolean hasEnded(int pid) {
        String stat = read(new File("/proc/" + pid + "/stat"), 1024);
        if (stat == null) {
            return true;
        }
        int end = stat.lastIndexOf(')');
        if (end < 0 || end + 2 >= stat.length()) {
            return false;
        }
        char state = stat.charAt(end + 2);
        return state == 'Z' || state == 'X';
    }

    /** The parent pid from /proc/<pid>/stat, or -1. The name in it may hold spaces and ')'. */
    private static int parentOf(File procEntry) {
        try {
            String stat = read(new File(procEntry, "stat"), 1024);
            if (stat == null) {
                return -1;
            }
            int end = stat.lastIndexOf(')');
            if (end < 0) {
                return -1;
            }
            String[] fields = stat.substring(end + 2).split(" ");
            // After the name: state, then the parent pid.
            return fields.length > 1 ? Integer.parseInt(fields[1]) : -1;
        } catch (Throwable tr) {
            return -1;
        }
    }
}
