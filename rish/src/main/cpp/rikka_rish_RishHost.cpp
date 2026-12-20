#include <jni.h>
#include <unistd.h>
#include <termios.h>
#include <fcntl.h>
#include <cstdlib>
#include <cstring>
#include <sys/ioctl.h>
#include <sys/wait.h>
#include <sys/syscall.h>
#include <android/log.h>
#include <pthread.h>
#include <cerrno>
#include <csignal>
#include <cstdio>
#include <dirent.h>
#include <memory>
#include <mutex>
#include <condition_variable>
#include <unordered_map>
#include <vector>
#include "logging.h"
#include "pts.h"

/**
 * Closes every descriptor from [low] up, in a child between fork and exec. Read from
 * /proc/self/fd with getdents64 into a buffer on the stack: the parent has other threads, and
 * a child of such may call nothing that allocates. Descriptors the parent opened without
 * O_CLOEXEC, which are other clients' pipes among others, are otherwise left open in it.
 */
static void close_fds_from(int low) {
    struct linux_dirent64_ {
        unsigned long long d_ino;
        long long d_off;
        unsigned short d_reclen;
        unsigned char d_type;
        char d_name[];
    };
    int dir = open("/proc/self/fd", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (dir < 0) {
        // No /proc: as far as the usual limit goes.
        for (int fd = low; fd < 1024; fd++) close(fd);
        return;
    }
    alignas(8) char buf[4096];
    for (;;) {
        long n = syscall(SYS_getdents64, dir, buf, sizeof(buf));
        if (n <= 0) break;
        for (long off = 0; off < n;) {
            auto *d = reinterpret_cast<linux_dirent64_ *>(buf + off);
            off += d->d_reclen;
            int fd = 0;
            bool number = d->d_name[0] != '\0';
            for (const char *p = d->d_name; *p; p++) {
                if (*p < '0' || *p > '9') {
                    number = false;
                    break;
                }
                fd = fd * 10 + (*p - '0');
            }
            if (number && fd >= low && fd != dir) close(fd);
        }
    }
    close(dir);
}

/**
 * A forked process that has not been waited for yet, and the descriptor its window size is set
 * through.
 *
 * The descriptor is one of its own, closed here when the process has ended. The transfer threads
 * close theirs whenever their side is done, and a number kept elsewhere would by then belong to
 * whatever the server opened next.
 */
struct Child {
    bool reaped = false;
    int ptmx = -1;
    /** Signals being sent to its session now: it is not reaped until they are done. */
    int signalling = 0;
};

/** Guards the map and everything in it. */
static std::mutex g_children_mutex;
/** Told when a child's signalling ends. */
static std::condition_variable g_children_cv;
static std::unordered_map<pid_t, std::shared_ptr<Child>> g_children;

static int setWindowSize(pid_t pid, jlong size) {
    static_assert(sizeof(jlong) == sizeof(winsize));
    winsize w{};
    std::memcpy(&w, &size, sizeof(w));

    LOGD("setWindowSize %d %d %d %d", w.ws_row, w.ws_col, w.ws_xpixel, w.ws_ypixel);

    std::lock_guard<std::mutex> lock(g_children_mutex);
    auto it = g_children.find(pid);
    if (it == g_children.end() || it->second->ptmx < 0) {
        return -1;
    }
    if (ioctl(it->second->ptmx, TIOCSWINSZ, &w) == -1) {
        PLOGE("ioctl TIOCSWINSZ");
        return -1;
    }
    return 0;
}

static bool initVectorFromBlock(std::vector<const char *> &vector, const char *block, jsize blockLen, int count) {
    if (count == 0) {
        vector.push_back(nullptr);
        return true;
    }
    if (block == nullptr || blockLen <= 0) {
        return false;
    }
    const char *p = block;
    const char *end = block + blockLen;
    for (int i = 0; i < count; i++) {
        if (p >= end) {
            return false;
        }
        vector.push_back(p);
        const void *nul = std::memchr(p, '\0', (size_t) (end - p));
        if (nul == nullptr) {
            return false;
        }
        p = ((const char *) nul) + 1;
    }
    vector.push_back(nullptr);
    return true;
}

static bool isCStringWithin(const char *buf, jsize len) {
    return buf != nullptr && len > 0 && std::memchr(buf, '\0', (size_t) len) != nullptr;
}

/**
 * Sends [sig] to every process of the session [sid]: the shell started for a client leads one
 * of its own, and what it runs stays in it, in the shell's process group or, with job control,
 * in a group per job. Signalling the shell alone left those running after the client was gone.
 */
static void killSession(pid_t sid, int sig) {
    // The process itself too, which may not have made its session yet: until it has, the group
    // and the session are its parent's, and nothing below finds it.
    kill(sid, sig);
    kill(-sid, sig);
    DIR *dir = opendir("/proc");
    if (!dir) {
        return;
    }
    while (dirent *entry = readdir(dir)) {
        char *end;
        long pid = strtol(entry->d_name, &end, 10);
        if (*end != '\0' || pid <= 0) continue;

        char path[64];
        snprintf(path, sizeof(path), "/proc/%ld/stat", pid);
        FILE *file = fopen(path, "re");
        if (!file) continue;
        char buf[512];
        size_t n = fread(buf, 1, sizeof(buf) - 1, file);
        fclose(file);
        buf[n] = '\0';
        // After the name, which may hold anything: state, ppid, pgrp, session.
        char *paren = strrchr(buf, ')');
        int ppid, pgrp, session;
        char state;
        if (paren && sscanf(paren + 1, " %c %d %d %d", &state, &ppid, &pgrp, &session) == 4
                && session == sid) {
            kill((pid_t) pid, sig);
        }
    }
    closedir(dir);
}

static void closeFdIfOpen(int fd) {
    if (fd >= 0) {
        close(fd);
    }
}

static void setCloexec(int fd) {
    if (fd >= 0) {
        int flags = fcntl(fd, F_GETFD);
        if (flags != -1) {
            fcntl(fd, F_SETFD, flags | FD_CLOEXEC);
        }
    }
}

/** Throws, unless an exception is pending already: calling into JNI with one aborts the process. */
static void throwJava(JNIEnv *env, const char *className, const char *message) {
    if (env->ExceptionCheck()) {
        return;
    }
    jclass clazz = env->FindClass(className);
    if (clazz != nullptr) {
        env->ThrowNew(clazz, message);
    }
}

static const char *getBytes(JNIEnv *env, jbyteArray array) {
    return array ? (const char *) env->GetByteArrayElements(array, nullptr) : nullptr;
}

static jint RishHost_startHost(
        JNIEnv *env, jclass,
        jbyteArray argBlock, jint argc,
        jbyteArray envBlock, jint envc,
        jbyteArray dirBlock,
        jbyte tty,
        jint stdin_read, jint stdout_write, jint stderr_write) {

    bool in_tty = tty & ATTY_IN;
    bool out_tty = tty & ATTY_OUT;
    bool err_tty = tty & ATTY_ERR;

    // ptmx is the descriptor the window size is set through; each transfer has one of its own.
    int ptmx = -1, ptmx_in = -1, ptmx_out = -1, dev_null = -1;
    int stdin_pipe[2]{-1, -1}, stdout_pipe[2]{-1, -1}, stderr_pipe[2]{-1, -1};

    const char *pargBlock = nullptr, *penvBlock = nullptr, *pdir = nullptr;

    auto release_all = [&]() {
        if (pargBlock) env->ReleaseByteArrayElements(argBlock, (jbyte *) pargBlock, JNI_ABORT);
        if (penvBlock) env->ReleaseByteArrayElements(envBlock, (jbyte *) penvBlock, JNI_ABORT);
        if (pdir) env->ReleaseByteArrayElements(dirBlock, (jbyte *) pdir, JNI_ABORT);
    };

    // The three descriptors from the client were detached from their Java owners, so every way
    // out of here that did not start a process has to close them too.
    auto fail = [&](const char *className, const char *message) -> jint {
        for (int fd: {ptmx, ptmx_in, ptmx_out, dev_null,
                      stdin_pipe[0], stdin_pipe[1],
                      stdout_pipe[0], stdout_pipe[1],
                      stderr_pipe[0], stderr_pipe[1],
                      (int) stdin_read, (int) stdout_write, (int) stderr_write}) {
            closeFdIfOpen(fd);
        }
        release_all();
        throwJava(env, className, message);
        return -1;
    };
    constexpr const char *kIllegalArgument = "java/lang/IllegalArgumentException";
    constexpr const char *kIllegalState = "java/lang/IllegalStateException";

    constexpr jint kMaxCount = 4096;
    if (argc < 0 || argc > kMaxCount || envc < -1 || envc > kMaxCount) {
        return fail(kIllegalArgument, "Invalid argument count");
    }

    if (tty) {
        ptmx = open_ptmx();
        if (ptmx == -1) {
            return fail(kIllegalState, "Unable to open ptmx");
        }
        LOGD("ptmx %d", ptmx);

        if (in_tty) ptmx_in = fcntl(ptmx, F_DUPFD_CLOEXEC, 0);
        ptmx_out = fcntl(ptmx, F_DUPFD_CLOEXEC, 0);
        if (!out_tty) dev_null = open("/dev/null", O_WRONLY | O_CLOEXEC);
        if ((in_tty && ptmx_in == -1) || ptmx_out == -1 || (!out_tty && dev_null == -1)) {
            return fail(kIllegalState, "Unable to duplicate ptmx");
        }
    }

    LOGD("istty stdin %d stdout %d stderr %d", in_tty ? 1 : 0, out_tty ? 1 : 0, err_tty ? 1 : 0);

    if ((!in_tty && pipe2(stdin_pipe, O_CLOEXEC) == -1) ||
        (!out_tty && pipe2(stdout_pipe, O_CLOEXEC) == -1) ||
        (!err_tty && pipe2(stderr_pipe, O_CLOEXEC) == -1)) {
        return fail(kIllegalState, "Unable to create pipes");
    }

    bool has_env = envc > 0 && envBlock != nullptr;
    pargBlock = getBytes(env, argBlock);
    if (argBlock && !pargBlock) return fail(kIllegalState, "Unable to read argBlock");
    penvBlock = has_env ? getBytes(env, envBlock) : nullptr;
    if (has_env && !penvBlock) return fail(kIllegalState, "Unable to read envBlock");
    pdir = getBytes(env, dirBlock);
    if (dirBlock && !pdir) return fail(kIllegalState, "Unable to read dirBlock");

    jsize argLen = argBlock ? env->GetArrayLength(argBlock) : 0;
    jsize envLen = has_env ? env->GetArrayLength(envBlock) : 0;
    jsize dirLen = dirBlock ? env->GetArrayLength(dirBlock) : 0;

    std::vector<const char *> argv;
    argv.reserve((size_t) argc + 2);
    argv.push_back("/system/bin/sh");
    if (!initVectorFromBlock(argv, pargBlock, argLen, argc)) {
        return fail(kIllegalArgument, "Malformed argBlock");
    }

    std::vector<const char *> envv;
    if (envc > 0) {
        envv.reserve((size_t) envc + 1);
        if (!initVectorFromBlock(envv, penvBlock, envLen, envc)) {
            return fail(kIllegalArgument, "Malformed envBlock");
        }
    }

    if (pdir != nullptr && !isCStringWithin(pdir, dirLen)) {
        return fail(kIllegalArgument, "Malformed dirBlock");
    }

    // Not the arguments themselves: they may hold anything typed into the terminal, passwords
    // among them, and the log is read by more than the server.
    LOGD("starting %s with %d argument(s)", argc > 0 && argv[0] != nullptr ? argv[0] : "(null)", argc);

    setCloexec(stdin_read);
    setCloexec(stdout_write);
    setCloexec(stderr_write);

    auto pid = fork();
    if (pid == -1) {
        return fail(kIllegalState, "Unable to fork");
    }

    if (pid > 0) {
        release_all();

        auto child = std::make_shared<Child>();
        child->ptmx = ptmx;
        {
            std::lock_guard<std::mutex> lock(g_children_mutex);
            g_children[pid] = child;
        }

        // Asked of this child rather than of its pid, which may be another process's by then.
        // Its pid is not reaped while this runs (see RishHost_waitFor), so it can't be another's,
        // and the lock is not held over the look through /proc, which would hold up every other
        // session.
        //
        // A hangup comes first, then after a while a kill: a terminal's going away is what a
        // hangup says, and what the session put in the background, ignoring it, ends then too.
        // The child is not reaped in between, so its pid still names it and its session.
        auto signal_child = [pid, child](int sig, int then_kill_after_ms) {
            {
                std::lock_guard<std::mutex> lock(g_children_mutex);
                if (child->reaped) {
                    return;
                }
                child->signalling++;
            }
            LOGW("client dead, send signal %d to forked process", sig);
            killSession(pid, sig);
            if (then_kill_after_ms > 0) {
                usleep(then_kill_after_ms * 1000);
                killSession(pid, SIGKILL);
            }
            {
                std::lock_guard<std::mutex> lock(g_children_mutex);
                child->signalling--;
            }
            g_children_cv.notify_all();
        };
        // Only when what it writes can't reach the client: that is the client gone. Its output
        // coming to an end is not, as a command may close it and go on, or end with it; killing
        // it then took its exit code and what it wrote after, and looked through all of /proc
        // for each command run.
        auto on_client_gone = [signal_child]() { signal_child(SIGKILL, 0); };

        if (in_tty) {
            // The end of a terminal's input is the terminal going away, which is what a hangup
            // says. Closing this descriptor does not say it: the others keep the terminal open.
            transfer_async(stdin_read, ptmx_in, [signal_child]() { signal_child(SIGHUP, 500); });
        } else {
            transfer_async(stdin_read, stdin_pipe[1]);
            closeFdIfOpen(stdin_pipe[0]);
        }

        if (out_tty) {
            transfer_async(ptmx_out, stdout_write, nullptr, true, true, on_client_gone);
        } else {
            transfer_async(stdout_pipe[0], stdout_write, nullptr, true, true, on_client_gone);
            closeFdIfOpen(stdout_pipe[1]);
            if (tty) {
                // A terminal used for input or errors only still has output: the echo of what is
                // typed, and the errors of a client that did not ask for a pipe for them. With
                // nobody reading it the process blocks once the terminal's buffer is full.
                transfer_async(ptmx_out, dev_null);
            }
        }

        if (!err_tty) {
            transfer_async(stderr_pipe[0], stderr_write, nullptr, true, true, on_client_gone);
            closeFdIfOpen(stderr_pipe[1]);
        } else {
            closeFdIfOpen(stderr_write);
        }

        return pid;
    } else {
        if (setsid() < 0) {
            _exit(1);
        }

        if (pdir) {
            if (access(pdir, X_OK) == 0) {
                (void) chdir(pdir);
            }
        }

        int pts = -1;
        if (tty) {
            char pts_slave[PATH_MAX]{0};
            if (ptsname_r(ptmx, pts_slave, sizeof(pts_slave)) != 0) {
                _exit(1);
            }
            if ((pts = open(pts_slave, O_RDWR)) == -1) {
                _exit(1);
            }
        }

        if (in_tty) {
            dup2(pts, STDIN_FILENO);
        } else {
            dup2(stdin_pipe[0], STDIN_FILENO);
            closeFdIfOpen(stdin_pipe[0]);
            closeFdIfOpen(stdin_pipe[1]);
        }

        if (out_tty) {
            dup2(pts, STDOUT_FILENO);
        } else {
            dup2(stdout_pipe[1], STDOUT_FILENO);
            closeFdIfOpen(stdout_pipe[0]);
            closeFdIfOpen(stdout_pipe[1]);
        }

        if (err_tty) {
            dup2(pts, STDERR_FILENO);
        } else {
            dup2(stderr_pipe[1], STDERR_FILENO);
            closeFdIfOpen(stderr_pipe[0]);
            closeFdIfOpen(stderr_pipe[1]);
        }

        if (pts > STDERR_FILENO) close(pts);
        closeFdIfOpen(ptmx);
        closeFdIfOpen(stdin_read);
        closeFdIfOpen(stdout_write);
        closeFdIfOpen(stderr_write);
        // Only the session's own: not the server's other descriptors.
        close_fds_from(STDERR_FILENO + 1);

        if (!envv.empty()) {
            execvpe("/system/bin/sh", (char *const *) argv.data(), (char *const *) envv.data());
        } else {
            execvp("/system/bin/sh", (char *const *) argv.data());
        }
        _exit(1);
    }
}

static void RishHost_setWindowSize(JNIEnv *, jclass, jint pid, jlong size) {
    setWindowSize(pid, size);
}

static jint RishHost_waitFor(JNIEnv *, jclass, jint pid) {
    if (pid <= 0)
        return -1;

    // Waited for without being reaped first: once reaped, its pid may be given to another
    // process, and a signal meant for it would reach that one. It is marked as ended, and the
    // signals being sent to it are let finish, before it is reaped.
    siginfo_t info{};
    int r = TEMP_FAILURE_RETRY(waitid(P_PID, (id_t) pid, &info, WEXITED | WNOWAIT));
    int wait_errno = errno;

    {
        std::unique_lock<std::mutex> lock(g_children_mutex);
        auto it = g_children.find(pid);
        if (it != g_children.end()) {
            auto child = it->second;
            child->reaped = true;
            g_children_cv.wait(lock, [&child]() { return child->signalling == 0; });
            closeFdIfOpen(child->ptmx);
            child->ptmx = -1;
            g_children.erase(pid);
        }
    }

    int status = 0;
    int w = -1;
    if (r == 0) {
        w = TEMP_FAILURE_RETRY(waitpid(pid, &status, 0));
        wait_errno = errno;
    }

    if (w == -1) {
        errno = wait_errno;
        PLOGE("waitpid");
        return -1;
    }
    if (WIFSIGNALED(status)) {
        LOGD("killed by signal %d", WTERMSIG(status));
        // What a shell reports for a command that ended like this.
        return 128 + WTERMSIG(status);
    }
    LOGD("exited with %d", WEXITSTATUS(status));
    return WEXITSTATUS(status);
}

int rikka_rish_RishHost_registerNatives(JNIEnv *env) {
    auto clazz = env->FindClass("rikka/rish/RishHost");
    if (clazz == nullptr) {
        return JNI_ERR;
    }
    JNINativeMethod methods[] = {
            {"start",         "([BI[BI[BBIII)I", (void *) RishHost_startHost},
            {"setWindowSize", "(IJ)V",            (void *) RishHost_setWindowSize},
            {"waitFor",       "(I)I",             (void *) RishHost_waitFor},
    };
    return env->RegisterNatives(clazz, methods, sizeof(methods) / sizeof(methods[0]));
}
