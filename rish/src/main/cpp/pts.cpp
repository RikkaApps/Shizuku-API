#include <jni.h>
#include <unistd.h>
#include <termios.h>
#include <fcntl.h>
#include <cstdlib>
#include <android/log.h>
#include <pthread.h>
#include <sys/sendfile.h>
#include <poll.h>
#include <functional>
#include "logging.h"

int make_tty_raw(int fd, termios &old_termios) {
    struct termios termios{};

    if (tcgetattr(fd, &termios) < 0) {
        PLOGE("tcgetattr");
        return -1;
    }

    old_termios = termios;

    cfmakeraw(&termios);

    if (tcsetattr(fd, TCSANOW, &termios) < 0) {
        PLOGE("tcsetattr");
        return -1;
    }
    return 0;
}

int restore_fd(int fd, const termios &old_termios) {
    if (tcsetattr(fd, TCSANOW, &old_termios) < 0) {
        PLOGE("tcsetattr");
        return -1;
    }
    return 0;
}

/**
 * Waits until [fd] is ready. For a descriptor in non-blocking mode, which rish's terminal is when
 * another program there left it so: the mode is the open file's, shared by all that use it.
 */
static bool wait_ready(int fd, short events) {
    struct pollfd p = {fd, events, 0};
    if (TEMP_FAILURE_RETRY(poll(&p, 1, -1)) < 0) {
        PLOGE("poll");
        return false;
    }
    return true;
}

static bool would_block() {
    return errno == EAGAIN || errno == EWOULDBLOCK;
}

static int write_full(int fd, const void *buf, size_t count) {
    while (count > 0) {
        ssize_t size = write(fd, buf, count < SSIZE_MAX ? count : SSIZE_MAX);
        if (size < 0) {
            if (errno == EINTR)
                continue;
            if (would_block() && wait_ready(fd, POLLOUT))
                continue;
            return -1;
        }
        if (size == 0) {
            return -1;
        }
        buf = (const void *) ((uintptr_t) buf + size);
        count -= size;
    }
    return 0;
}

struct transfer_thread_data {
    int in;
    int out;
    bool close_in;
    bool close_out;
    std::function<void()> function;
    std::function<void()> on_write_error;
};

void transfer(int in, int out, bool close_in, bool close_out, const std::function<void()> &function,
              const std::function<void()> &on_write_error) {
    char buf[8192];
    int len;
    bool write_error = false;
    while (true) {
        if (on_write_error) {
            // Waits for output and for the client's side at once: a write alone finds out that
            // the client is gone, and a command that prints nothing would never be written for,
            // and would run on after its client was killed. The write end of a pipe reports an
            // error once nothing can read it.
            struct pollfd fds[2] = {{in, POLLIN, 0}, {out, 0, 0}};
            int n = TEMP_FAILURE_RETRY(poll(fds, 2, -1));
            if (n < 0) {
                PLOGE("poll");
                break;
            }
            if (fds[1].revents & (POLLERR | POLLHUP | POLLNVAL)) {
                write_error = true;
                break;
            }
            if (fds[0].revents == 0) {
                continue;
            }
        }
        len = TEMP_FAILURE_RETRY(read(in, buf, 8192));
        if (len < 0 && would_block() && wait_ready(in, POLLIN)) {
            continue;
        }
        if (len <= 0) {
            break;
        }
        if (write_full(out, buf, len) == -1) {
            write_error = true;
            break;
        }
    }

    if (close_in) close(in);
    if (close_out) close(out);
    if (write_error && on_write_error) on_write_error();
    if (function) function();
}

static void *transfer_thread(void *_data) {
    auto data = (transfer_thread_data *) _data;
    transfer(data->in, data->out, data->close_in, data->close_out, data->function, data->on_write_error);
    delete data;
    return nullptr;
}

void transfer_async(int in, int out, const std::function<void()> &function, bool close_in, bool close_out,
                    const std::function<void()> &on_write_error) {
    pthread_t pthread;
    pthread_attr_t attr;
    pthread_attr_init(&attr);
    pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
    auto *data = new transfer_thread_data{in, out, close_in, close_out, function, on_write_error};
    int rc = pthread_create(&pthread, &attr, transfer_thread, data);
    pthread_attr_destroy(&attr);
    if (rc != 0) {
        delete data;
        if (close_in && in >= 0) close(in);
        if (close_out && out >= 0) close(out);
        // Nothing will copy it: for the client, as good as gone.
        if (on_write_error) on_write_error();
        if (function) function();
    }
}

int open_ptmx() {
    int fd = open("/dev/ptmx", O_RDWR | O_CLOEXEC | O_NOCTTY);
    if (fd == -1) {
        return -1;
    }

    if (grantpt(fd) == -1) {
        PLOGE("grantpt");
        close(fd);
        return -1;
    }

    if (unlockpt(fd) == -1) {
        PLOGE("unlockpt");
        close(fd);
        return -1;
    }

    return fd;
}
