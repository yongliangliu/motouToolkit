#define _GNU_SOURCE

/*
 * Local root command daemon for the user's MagicCast_M18C.
 *
 * Android's zygote drops the application capability bounding set, so a setuid
 * helper can reach euid 0 on this firmware without acquiring the capabilities
 * that make root useful.  This daemon is instead started directly by init's
 * flash_recovery service and therefore keeps the real root capability set.
 *
 * The abstract Unix socket is not a trust boundary by itself.  Every accepted
 * connection is authenticated with SO_PEERCRED against the current UID of
 * com.motou.remote from /data/system/packages.list.
 */

#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <grp.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stddef.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#define SOCKET_NAME "motou.rootd.v1"
#define PACKAGE_NAME "com.motou.remote"
#define PACKAGES_LIST "/data/system/packages.list"
#define PID_FILE "/data/local/tmp/motou-rootd.pid"

#define REQUEST_MAGIC 0x4d545231u   /* MTR1 */
#define RESPONSE_MAGIC 0x4d545232u  /* MTR2 */
#define MAX_COMMAND (128u * 1024u)
#define MAX_OUTPUT (200u * 1024u)
#define COMMAND_TIMEOUT_MS 15000

#define FLAG_TIMED_OUT 1u
#define FLAG_TRUNCATED 2u

static volatile sig_atomic_t stopping = 0;
static int listen_fd = -1;

struct request_header {
    uint32_t magic;
    uint32_t command_length;
};

struct response_header {
    uint32_t magic;
    uint32_t exit_code;
    uint32_t flags;
    uint32_t output_length;
};

struct command_result {
    int exit_code;
    uint32_t flags;
    unsigned char *output;
    size_t output_length;
};

static void log_line(const char *message) {
    time_t now = time(NULL);
    struct tm tm_value;
    char stamp[32] = "unknown-time";
    if (localtime_r(&now, &tm_value) != NULL) {
        (void) strftime(stamp, sizeof(stamp), "%Y-%m-%d %H:%M:%S", &tm_value);
    }
    fprintf(stderr, "%s motou-rootd[%ld]: %s\n", stamp, (long) getpid(), message);
    fflush(stderr);
}

static void on_signal(int signo) {
    (void) signo;
    stopping = 1;
    if (listen_fd >= 0) close(listen_fd);
}

static int set_close_on_exec(int fd) {
    int flags = fcntl(fd, F_GETFD);
    if (flags < 0) return -1;
    return fcntl(fd, F_SETFD, flags | FD_CLOEXEC);
}

static int read_full(int fd, void *buffer, size_t length) {
    unsigned char *cursor = (unsigned char *) buffer;
    while (length > 0) {
        ssize_t count = read(fd, cursor, length);
        if (count == 0) return -1;
        if (count < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        cursor += (size_t) count;
        length -= (size_t) count;
    }
    return 0;
}

static int write_full(int fd, const void *buffer, size_t length) {
    const unsigned char *cursor = (const unsigned char *) buffer;
    while (length > 0) {
        ssize_t count = write(fd, cursor, length);
        if (count < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        cursor += (size_t) count;
        length -= (size_t) count;
    }
    return 0;
}

static long long monotonic_millis(void) {
    struct timespec value;
    if (clock_gettime(CLOCK_MONOTONIC, &value) != 0) return 0;
    return (long long) value.tv_sec * 1000LL + value.tv_nsec / 1000000LL;
}

static uid_t package_uid(void) {
    FILE *input = fopen(PACKAGES_LIST, "re");
    if (input == NULL) input = fopen(PACKAGES_LIST, "r");
    if (input == NULL) return (uid_t) -1;

    char line[2048];
    char name[256];
    unsigned int uid_value = 0;
    uid_t result = (uid_t) -1;
    while (fgets(line, sizeof(line), input) != NULL) {
        if (sscanf(line, "%255s %u", name, &uid_value) == 2
                && strcmp(name, PACKAGE_NAME) == 0) {
            result = (uid_t) uid_value;
            break;
        }
    }
    fclose(input);
    return result;
}

static int send_response(int fd, int exit_code, uint32_t flags,
                         const void *output, size_t output_length) {
    struct response_header header;
    header.magic = htonl(RESPONSE_MAGIC);
    header.exit_code = htonl((uint32_t) exit_code);
    header.flags = htonl(flags);
    header.output_length = htonl((uint32_t) output_length);
    if (write_full(fd, &header, sizeof(header)) != 0) return -1;
    if (output_length > 0 && write_full(fd, output, output_length) != 0) return -1;
    return 0;
}

static void result_append(struct command_result *result,
                          const unsigned char *data, size_t length) {
    size_t available = MAX_OUTPUT - result->output_length;
    size_t copy_length = length < available ? length : available;
    if (copy_length > 0) {
        memcpy(result->output + result->output_length, data, copy_length);
        result->output_length += copy_length;
    }
    if (copy_length < length) result->flags |= FLAG_TRUNCATED;
}

static int run_command(const char *command, struct command_result *result) {
    int output_pipe[2];
    if (pipe(output_pipe) != 0) return -1;
    (void) set_close_on_exec(output_pipe[0]);
    (void) set_close_on_exec(output_pipe[1]);

    pid_t child = fork();
    if (child < 0) {
        close(output_pipe[0]);
        close(output_pipe[1]);
        return -1;
    }
    if (child == 0) {
        (void) setpgid(0, 0);
        close(output_pipe[0]);
        if (dup2(output_pipe[1], STDOUT_FILENO) < 0
                || dup2(output_pipe[1], STDERR_FILENO) < 0) {
            _exit(127);
        }
        close(output_pipe[1]);

        if (setgroups(0, NULL) != 0
                || setresgid(0, 0, 0) != 0
                || setresuid(0, 0, 0) != 0) {
            dprintf(STDERR_FILENO, "motou-rootd: cannot establish root identity: %s\n",
                    strerror(errno));
            _exit(126);
        }
        umask(022);
        if (chdir("/") != 0) _exit(126);
        /* Keep init's Android runtime variables (BOOTCLASSPATH, ANDROID_ROOT,
         * ANDROID_DATA, LD_LIBRARY_PATH, ...).  app_process/pm silently fails
         * on this YunOS build when those are removed.  The daemon itself is
         * launched only by a root-owned system script; remove loader hooks and
         * overwrite the values that affect shell command lookup. */
        unsetenv("LD_PRELOAD");
        unsetenv("LD_AUDIT");
        unsetenv("ENV");
        unsetenv("BASH_ENV");
        (void) setenv("PATH", "/sbin:/vendor/bin:/system/sbin:/system/bin:/system/xbin", 1);
        (void) setenv("HOME", "/", 1);
        (void) setenv("IFS", " \t\n", 1);
        execl("/system/bin/sh", "sh", "-c", command, (char *) NULL);
        dprintf(STDERR_FILENO, "motou-rootd: exec failed: %s\n", strerror(errno));
        _exit(127);
    }

    close(output_pipe[1]);
    (void) setpgid(child, child);
    int descriptor_flags = fcntl(output_pipe[0], F_GETFL);
    if (descriptor_flags >= 0) {
        (void) fcntl(output_pipe[0], F_SETFL, descriptor_flags | O_NONBLOCK);
    }

    int status = 0;
    int child_done = 0;
    int pipe_eof = 0;
    long long deadline = monotonic_millis() + COMMAND_TIMEOUT_MS;
    long long child_done_at = 0;
    unsigned char buffer[8192];

    while (!pipe_eof || !child_done) {
        if (!child_done) {
            pid_t waited = waitpid(child, &status, WNOHANG);
            if (waited == child) {
                child_done = 1;
                child_done_at = monotonic_millis();
            } else if (waited < 0 && errno != EINTR) {
                child_done = 1;
                child_done_at = monotonic_millis();
                status = 127 << 8;
            }
        }

        long long now = monotonic_millis();
        if (!child_done && now >= deadline) {
            result->flags |= FLAG_TIMED_OUT;
            (void) kill(-child, SIGKILL);
            (void) kill(child, SIGKILL);
            while (waitpid(child, &status, 0) < 0 && errno == EINTR) {}
            child_done = 1;
            child_done_at = monotonic_millis();
        }

        struct pollfd pfd;
        pfd.fd = output_pipe[0];
        pfd.events = POLLIN | POLLHUP;
        pfd.revents = 0;
        int poll_result = poll(&pfd, 1, 100);
        if (poll_result > 0 && (pfd.revents & (POLLIN | POLLHUP | POLLERR))) {
            while (1) {
                ssize_t count = read(output_pipe[0], buffer, sizeof(buffer));
                if (count > 0) {
                    result_append(result, buffer, (size_t) count);
                    continue;
                }
                if (count == 0) pipe_eof = 1;
                if (count < 0 && errno != EAGAIN && errno != EWOULDBLOCK && errno != EINTR)
                    pipe_eof = 1;
                break;
            }
        }

        /* A deliberately backgrounded child may keep the pipe open. */
        if (child_done && !pipe_eof && monotonic_millis() - child_done_at >= 250) break;
    }
    close(output_pipe[0]);

    if (result->flags & FLAG_TIMED_OUT) {
        result->exit_code = 124;
    } else if (WIFEXITED(status)) {
        result->exit_code = WEXITSTATUS(status);
    } else if (WIFSIGNALED(status)) {
        result->exit_code = 128 + WTERMSIG(status);
    } else {
        result->exit_code = 127;
    }
    return 0;
}

static void reject_client(int fd, const char *message) {
    (void) send_response(fd, 126, 0, message, strlen(message));
}

static void handle_client(int fd) {
    struct timeval timeout;
    timeout.tv_sec = 20;
    timeout.tv_usec = 0;
    (void) setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout));
    (void) setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &timeout, sizeof(timeout));
    (void) set_close_on_exec(fd);

    struct ucred credentials;
    socklen_t credentials_length = sizeof(credentials);
    if (getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &credentials, &credentials_length) != 0) {
        reject_client(fd, "motou-rootd: cannot authenticate peer\n");
        return;
    }
    uid_t expected_uid = package_uid();
    if (credentials.uid != 0
            && (expected_uid == (uid_t) -1 || credentials.uid != expected_uid)) {
        reject_client(fd, "motou-rootd: caller uid is not com.motou.remote\n");
        return;
    }

    struct request_header header;
    if (read_full(fd, &header, sizeof(header)) != 0) return;
    uint32_t magic = ntohl(header.magic);
    uint32_t command_length = ntohl(header.command_length);
    if (magic != REQUEST_MAGIC || command_length == 0 || command_length > MAX_COMMAND) {
        reject_client(fd, "motou-rootd: invalid request\n");
        return;
    }

    char *command = (char *) malloc((size_t) command_length + 1u);
    if (command == NULL) {
        reject_client(fd, "motou-rootd: out of memory\n");
        return;
    }
    if (read_full(fd, command, command_length) != 0) {
        free(command);
        return;
    }
    command[command_length] = '\0';
    if (memchr(command, '\0', command_length) != NULL) {
        free(command);
        reject_client(fd, "motou-rootd: command contains NUL\n");
        return;
    }

    struct command_result result;
    memset(&result, 0, sizeof(result));
    result.exit_code = 127;
    result.output = (unsigned char *) malloc(MAX_OUTPUT);
    if (result.output == NULL || run_command(command, &result) != 0) {
        const char *error_message = "motou-rootd: command launch failed\n";
        (void) send_response(fd, 127, 0, error_message, strlen(error_message));
    } else {
        (void) send_response(fd, result.exit_code, result.flags,
                             result.output, result.output_length);
    }
    free(result.output);
    free(command);
}

static int write_pid_file(void) {
    int fd = open(PID_FILE, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    if (fd < 0) return -1;
    char value[32];
    int length = snprintf(value, sizeof(value), "%ld\n", (long) getpid());
    int result = write_full(fd, value, (size_t) length);
    close(fd);
    return result;
}

int main(void) {
    if (getuid() != 0 || geteuid() != 0) {
        fprintf(stderr, "motou-rootd: must be started directly as root\n");
        return 126;
    }

    /* The launcher shell may ignore/block SIGCHLD for its own job control.  An
     * ignored SIGCHLD auto-reaps command children and makes waitpid report
     * ECHILD, so normalize it before serving requests. */
    signal(SIGCHLD, SIG_DFL);
    sigset_t child_signal;
    sigemptyset(&child_signal);
    sigaddset(&child_signal, SIGCHLD);
    (void) sigprocmask(SIG_UNBLOCK, &child_signal, NULL);
    signal(SIGPIPE, SIG_IGN);
    signal(SIGTERM, on_signal);
    signal(SIGINT, on_signal);
    umask(077);

    listen_fd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (listen_fd < 0) {
        perror("motou-rootd: socket");
        return 1;
    }
    (void) set_close_on_exec(listen_fd);

    struct sockaddr_un address;
    memset(&address, 0, sizeof(address));
    address.sun_family = AF_UNIX;
    address.sun_path[0] = '\0';
    memcpy(address.sun_path + 1, SOCKET_NAME, sizeof(SOCKET_NAME) - 1u);
    socklen_t address_length = (socklen_t) (offsetof(struct sockaddr_un, sun_path)
            + 1u + sizeof(SOCKET_NAME) - 1u);
    if (bind(listen_fd, (struct sockaddr *) &address, address_length) != 0) {
        perror("motou-rootd: bind");
        close(listen_fd);
        return 1;
    }
    if (listen(listen_fd, 4) != 0) {
        perror("motou-rootd: listen");
        close(listen_fd);
        return 1;
    }
    if (write_pid_file() != 0) log_line("warning: cannot write pid file");
    log_line("ready on abstract socket " SOCKET_NAME);

    while (!stopping) {
        int client_fd = accept(listen_fd, NULL, NULL);
        if (client_fd < 0) {
            if (errno == EINTR) continue;
            if (!stopping) log_line("accept failed");
            continue;
        }
        handle_client(client_fd);
        close(client_fd);
    }

    if (listen_fd >= 0) close(listen_fd);
    unlink(PID_FILE);
    log_line("stopped");
    return 0;
}
