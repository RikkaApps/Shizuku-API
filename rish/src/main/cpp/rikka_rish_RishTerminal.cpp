#include <jni.h>
#include <unistd.h>
#include <termios.h>
#include <fcntl.h>
#include <cstdlib>
#include <cstring>
#include <csignal>
#include <semaphore.h>
#include <atomic>
#include <memory>
#include <android/log.h>
#include <pthread.h>
#include "logging.h"
#include "pts.h"

static sem_t exit_sem;
static struct termios old_stdin{};
static std::atomic_bool tty_in_raw{false};

static int64_t getWindowSize(int fd) {
    static_assert(sizeof(jlong) == sizeof(winsize));
    winsize w{};

    if (ioctl(fd, TIOCGWINSZ, &w) == -1) {
        PLOGE("ioctl TIOCGWINSZ");
        return 0;
    }

    jlong screen_size = 0;
    std::memcpy(&screen_size, &w, sizeof(w));
    return screen_size;
}

static jbyte RishTerminal_prepare(JNIEnv *, jclass) {
    jbyte atty = 0;
    if (isatty(STDIN_FILENO)) atty |= ATTY_IN;
    if (isatty(STDOUT_FILENO)) atty |= ATTY_OUT;
    // Only together with the output: what the remote terminal prints comes back through the pipe
    // for the output, so errors on a terminal of their own need a pipe of their own, or they are
    // never shown ("rish -c command > file").
    if ((atty & ATTY_OUT) && isatty(STDERR_FILENO)) atty |= ATTY_ERR;

    LOGD("istty stdin %d stdout %d stderr %d", (atty & ATTY_IN) ? 1 : 0, (atty & ATTY_OUT) ? 1 : 0,
         (atty & ATTY_ERR) ? 1 : 0);

    if (atty != 0) {
        sigset_t winch;
        sigemptyset(&winch);
        sigaddset(&winch, SIGWINCH);
        pthread_sigmask(SIG_BLOCK, &winch, nullptr);
    }

    return atty;
}

static jint RishTerminal_start(
        JNIEnv *, jclass, jbyte tty,
        jint stdin_pipe, jint stdout_pipe, jint stderr_pipe) {

    int tty_fd;
    bool in_tty = tty & ATTY_IN;
    bool out_tty = tty & ATTY_OUT;
    bool err_tty = tty & ATTY_ERR;
    if (in_tty) {
        tty_fd = STDIN_FILENO;
    } else if (out_tty) {
        tty_fd = STDOUT_FILENO;
    } else if (err_tty) {
        tty_fd = STDERR_FILENO;
    } else {
        tty_fd = -1;
    }

    if (tty == ATTY_ALL) {
        if (make_tty_raw(tty_fd, old_stdin) == 0) {
            tty_in_raw.store(true);
        }
    }

    auto called = std::make_shared<std::atomic_bool>(false);
    auto func = [=]() {
        if (called->exchange(true)) {
            return;
        }

        LOGI("remote exit");

        if (tty_in_raw.exchange(false)) {
            restore_fd(tty_fd, old_stdin);
        }

        sem_post(&exit_sem);
    };

    // Done once both outputs are copied out: told by stdout alone, rish exited while stderr
    // still had output to write, which was lost.
    auto remaining = std::make_shared<std::atomic_int>(err_tty ? 1 : 2);
    auto output_done = [=]() {
        if (remaining->fetch_sub(1) == 1) {
            func();
        }
    };

    transfer_async(STDIN_FILENO, stdin_pipe, nullptr, false, true);
    transfer_async(stdout_pipe, STDOUT_FILENO, output_done, true, false);
    if (!err_tty) {
        transfer_async(stderr_pipe, STDERR_FILENO, output_done, true, false);
    }

    return tty_fd;
}

static jlong RishTerminal_waitForWindowSizeChange(JNIEnv *, jclass, jint fd) {
    sigset_t winch;
    sigemptyset(&winch);
    sigaddset(&winch, SIGWINCH);
    int sig = 0;
    if (sigwait(&winch, &sig) != 0) {
        PLOGE("sigwait SIGWINCH");
        return -1;
    }

    return (jlong) getWindowSize(fd);
}

static void RishTerminal_waitForProcessExit(JNIEnv *, jclass) {
    TEMP_FAILURE_RETRY(sem_wait(&exit_sem));
}

int rikka_rish_RishTerminal_registerNatives(JNIEnv *env) {
    sem_init(&exit_sem, 0, 0);

    auto clazz = env->FindClass("rikka/rish/RishTerminal");
    if (clazz == nullptr) {
        return JNI_ERR;
    }
    JNINativeMethod methods[] = {
            {"prepare",                 "()B",     (void *) RishTerminal_prepare},
            {"start",                   "(BIII)I", (void *) RishTerminal_start},
            {"waitForWindowSizeChange", "(I)J",    (void *) RishTerminal_waitForWindowSizeChange},
            {"waitForProcessExit",      "()V",     (void *) RishTerminal_waitForProcessExit},
    };
    return env->RegisterNatives(clazz, methods, sizeof(methods) / sizeof(methods[0]));
}
