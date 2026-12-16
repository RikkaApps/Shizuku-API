#include <jni.h>
#include <unistd.h>
#include <termios.h>
#include <fcntl.h>
#include <cstdlib>
#include <cstring>
#include <wait.h>
#include <android/log.h>
#include <pthread.h>
#include <atomic>
#include <memory>
#include <mutex>
#include <unordered_map>
#include <vector>
#include "logging.h"
#include "pts.h"

static std::mutex g_children_mutex;
static std::unordered_map<pid_t, std::shared_ptr<std::atomic_bool>> g_active_children;

static int setWindowSize(int ptmx, jlong size) {
    if (ptmx < 0) {
        return -1;
    }
    static_assert(sizeof(jlong) == sizeof(winsize));
    winsize w{};
    std::memcpy(&w, &size, sizeof(w));

    LOGD("setWindowSize %d %d %d %d", w.ws_row, w.ws_col, w.ws_xpixel, w.ws_ypixel);

    if (ioctl(ptmx, TIOCSWINSZ, &w) == -1) {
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

static jintArray RishHost_startHost(
        JNIEnv *env, jclass,
        jbyteArray argBlock, jint argc,
        jbyteArray envBlock, jint envc,
        jbyteArray dirBlock,
        jbyte tty,
        jint stdin_read, jint stdout_write, jint stderr_write) {

    constexpr jint kMaxCount = 4096;
    if (argc < 0 || argc > kMaxCount || envc < -1 || envc > kMaxCount) {
        env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"), "Invalid argument count");
        return nullptr;
    }

    bool in_tty = tty & ATTY_IN;
    bool out_tty = tty & ATTY_OUT;
    bool err_tty = tty & ATTY_ERR;

    int ptmx = -1;
    if (tty) {
        ptmx = open_ptmx();
        if (ptmx == -1) {
            env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), "Unable to open ptmx");
            return nullptr;
        }
        LOGD("ptmx %d", ptmx);
    }

    int stdin_pipe[2]{-1, -1}, stdout_pipe[2]{-1, -1}, stderr_pipe[2]{-1, -1};

    auto cleanup_fds = [&]() {
        closeFdIfOpen(ptmx);
        closeFdIfOpen(stdin_pipe[0]);
        closeFdIfOpen(stdin_pipe[1]);
        closeFdIfOpen(stdout_pipe[0]);
        closeFdIfOpen(stdout_pipe[1]);
        closeFdIfOpen(stderr_pipe[0]);
        closeFdIfOpen(stderr_pipe[1]);
    };

    LOGD("istty stdin %d stdout %d stderr %d", (tty & ATTY_IN) ? 1 : 0, (tty & ATTY_OUT) ? 1 : 0, (tty & ATTY_ERR) ? 1 : 0);

    if ((!in_tty && pipe2(stdin_pipe, O_CLOEXEC) == -1) ||
        (!out_tty && pipe2(stdout_pipe, O_CLOEXEC) == -1) ||
        (!err_tty && pipe2(stderr_pipe, O_CLOEXEC) == -1)) {
        cleanup_fds();
        closeFdIfOpen(stdin_read);
        closeFdIfOpen(stdout_write);
        closeFdIfOpen(stderr_write);
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), "Unable to create pipes");
        return nullptr;
    }

    const char *pargBlock = argBlock ? (const char *) env->GetByteArrayElements(argBlock, nullptr) : nullptr;
    jsize argLen = argBlock ? env->GetArrayLength(argBlock) : 0;
    const char *penvBlock = (envc > 0 && envBlock) ? (const char *) env->GetByteArrayElements(envBlock, nullptr) : nullptr;
    jsize envLen = (envc > 0 && envBlock) ? env->GetArrayLength(envBlock) : 0;
    const char *pdir = dirBlock ? (const char *) env->GetByteArrayElements(dirBlock, nullptr) : nullptr;
    jsize dirLen = dirBlock ? env->GetArrayLength(dirBlock) : 0;

    auto release_all = [&]() {
        if (pargBlock) env->ReleaseByteArrayElements(argBlock, (jbyte *) pargBlock, JNI_ABORT);
        if (penvBlock) env->ReleaseByteArrayElements(envBlock, (jbyte *) penvBlock, JNI_ABORT);
        if (pdir) env->ReleaseByteArrayElements(dirBlock, (jbyte *) pdir, JNI_ABORT);
    };

    std::vector<const char *> argv;
    argv.reserve((size_t) argc + 2);
    argv.push_back("/system/bin/sh");
    if (!initVectorFromBlock(argv, pargBlock, argLen, argc)) {
        release_all();
        cleanup_fds();
        closeFdIfOpen(stdin_read);
        closeFdIfOpen(stdout_write);
        closeFdIfOpen(stderr_write);
        env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"), "Malformed argBlock");
        return nullptr;
    }

    std::vector<const char *> envv;
    if (envc > 0) {
        envv.reserve((size_t) envc + 1);
        if (!initVectorFromBlock(envv, penvBlock, envLen, envc)) {
            release_all();
            cleanup_fds();
            closeFdIfOpen(stdin_read);
            closeFdIfOpen(stdout_write);
            closeFdIfOpen(stderr_write);
            env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"), "Malformed envBlock");
            return nullptr;
        }
    }

    if (pdir != nullptr && !isCStringWithin(pdir, dirLen)) {
        release_all();
        cleanup_fds();
        closeFdIfOpen(stdin_read);
        closeFdIfOpen(stdout_write);
        closeFdIfOpen(stderr_write);
        env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"), "Malformed dirBlock");
        return nullptr;
    }

    for (int i = 0; i < argc + 1; ++i) {
        LOGD("arg%d=%s", i, argv[i]);
    }

    setCloexec(stdin_read);
    setCloexec(stdout_write);
    setCloexec(stderr_write);

    auto pid = fork();
    if (pid == -1) {
        release_all();
        cleanup_fds();
        closeFdIfOpen(stdin_read);
        closeFdIfOpen(stdout_write);
        closeFdIfOpen(stderr_write);
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), "Unable to fork");
        return nullptr;
    }

    if (pid > 0) {
        release_all();

        auto reaped = std::make_shared<std::atomic_bool>(false);
        {
            std::lock_guard<std::mutex> lock(g_children_mutex);
            g_active_children[pid] = reaped;
        }

        auto called = std::make_shared<std::atomic_bool>(false);
        auto func = [pid, called, reaped]() {
            if (called->exchange(true)) {
                return;
            }
            std::lock_guard<std::mutex> lock(g_children_mutex);
            if (!reaped->load()) {
                LOGW("client dead, kill forked process");
                kill(pid, SIGKILL);
            }
        };

        int ptmx_in = -1;
        if (in_tty) {
            if (out_tty) {
                ptmx_in = fcntl(ptmx, F_DUPFD_CLOEXEC, 0);
                if (ptmx_in == -1) ptmx_in = dup(ptmx);
                transfer_async(stdin_read, ptmx_in);
            } else {
                transfer_async(stdin_read, ptmx);
            }
        } else {
            transfer_async(stdin_read, stdin_pipe[1]);
            closeFdIfOpen(stdin_pipe[0]);
        }

        if (out_tty) {
            transfer_async(ptmx, stdout_write, func);
        } else {
            transfer_async(stdout_pipe[0], stdout_write, func);
            closeFdIfOpen(stdout_pipe[1]);
            if (ptmx != -1 && !in_tty) {
                close(ptmx);
                ptmx = -1;
            }
        }

        if (!err_tty) {
            transfer_async(stderr_pipe[0], stderr_write);
            closeFdIfOpen(stderr_pipe[1]);
        }

        auto result = env->NewIntArray(2);
        if (result == nullptr) {
            return nullptr;
        }
        env->SetIntArrayRegion(result, 0, 1, &pid);
        env->SetIntArrayRegion(result, 1, 1, &ptmx);
        return result;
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

        closeFdIfOpen(pts);
        closeFdIfOpen(ptmx);
        closeFdIfOpen(stdin_read);
        closeFdIfOpen(stdout_write);
        closeFdIfOpen(stderr_write);

        if (!envv.empty()) {
            execvpe("/system/bin/sh", (char *const *) argv.data(), (char *const *) envv.data());
        } else {
            execvp("/system/bin/sh", (char *const *) argv.data());
        }
        _exit(1);
    }
}

static void RishHost_setWindowSize(JNIEnv *, jclass, jint ptmx, jlong size) {
    setWindowSize(ptmx, size);
}

static jint RishHost_waitFor(JNIEnv *, jclass, jint pid) {
    if (pid <= 0)
        return -1;

    auto mark_reaped = [pid]() {
        std::lock_guard<std::mutex> lock(g_children_mutex);
        auto it = g_active_children.find(pid);
        if (it != g_active_children.end()) {
            it->second->store(true);
            g_active_children.erase(it);
        }
    };

    int status;
    int w;
    do {
        w = TEMP_FAILURE_RETRY(waitpid(pid, &status, 0));
        if (w == -1) {
            mark_reaped();
            if (errno == ECHILD) {
                return 0;
            }
            PLOGE("waitpid");
            return -1;
        }

        if (WIFEXITED(status)) {
            mark_reaped();
            LOGD("exited with %d", WEXITSTATUS(status));
            return WEXITSTATUS(status);
        } else if (WIFSIGNALED(status)) {
            mark_reaped();
            LOGD("killed by signal %d", WTERMSIG(status));
            return 0;
        }
    } while (!WIFEXITED(status) && !WIFSIGNALED(status));

    mark_reaped();
    return -1;
}

int rikka_rish_RishHost_registerNatives(JNIEnv *env) {
    auto clazz = env->FindClass("rikka/rish/RishHost");
    if (clazz == nullptr) {
        return JNI_ERR;
    }
    JNINativeMethod methods[] = {
            {"start",         "([BI[BI[BBIII)[I", (void *) RishHost_startHost},
            {"setWindowSize", "(IJ)V",            (void *) RishHost_setWindowSize},
            {"waitFor",       "(I)I",             (void *) RishHost_waitFor},
    };
    return env->RegisterNatives(clazz, methods, sizeof(methods) / sizeof(methods[0]));
}
