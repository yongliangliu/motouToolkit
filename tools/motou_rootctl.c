#define _GNU_SOURCE

/* Diagnostic client for motou-rootd. It has no privilege by itself; rootd
 * authenticates the kernel-reported peer UID before accepting a command. */

#include <arpa/inet.h>
#include <errno.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stddef.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

#define SOCKET_NAME "motou.rootd.v1"
#define REQUEST_MAGIC 0x4d545231u
#define RESPONSE_MAGIC 0x4d545232u
#define MAX_COMMAND (128u * 1024u)
#define MAX_OUTPUT (200u * 1024u)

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

int main(int argc, char **argv) {
    if (argc != 2 || argv[1][0] == '\0') {
        fprintf(stderr, "usage: motou-rootctl '<command>'\n");
        return 2;
    }
    size_t command_length = strlen(argv[1]);
    if (command_length > MAX_COMMAND) {
        fprintf(stderr, "motou-rootctl: command too large\n");
        return 2;
    }

    int fd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (fd < 0) {
        perror("motou-rootctl: socket");
        return 127;
    }
    struct sockaddr_un address;
    memset(&address, 0, sizeof(address));
    address.sun_family = AF_UNIX;
    address.sun_path[0] = '\0';
    memcpy(address.sun_path + 1, SOCKET_NAME, sizeof(SOCKET_NAME) - 1u);
    socklen_t address_length = (socklen_t) (offsetof(struct sockaddr_un, sun_path)
            + 1u + sizeof(SOCKET_NAME) - 1u);
    if (connect(fd, (struct sockaddr *) &address, address_length) != 0) {
        perror("motou-rootctl: connect");
        close(fd);
        return 127;
    }

    struct request_header request;
    request.magic = htonl(REQUEST_MAGIC);
    request.command_length = htonl((uint32_t) command_length);
    if (write_full(fd, &request, sizeof(request)) != 0
            || write_full(fd, argv[1], command_length) != 0) {
        perror("motou-rootctl: write");
        close(fd);
        return 127;
    }

    struct response_header response;
    if (read_full(fd, &response, sizeof(response)) != 0) {
        perror("motou-rootctl: read");
        close(fd);
        return 127;
    }
    uint32_t magic = ntohl(response.magic);
    int exit_code = (int) ntohl(response.exit_code);
    uint32_t flags = ntohl(response.flags);
    uint32_t output_length = ntohl(response.output_length);
    if (magic != RESPONSE_MAGIC || output_length > MAX_OUTPUT) {
        fprintf(stderr, "motou-rootctl: invalid response\n");
        close(fd);
        return 127;
    }

    unsigned char buffer[8192];
    uint32_t remaining = output_length;
    while (remaining > 0) {
        size_t wanted = remaining < sizeof(buffer) ? remaining : sizeof(buffer);
        if (read_full(fd, buffer, wanted) != 0) {
            perror("motou-rootctl: read output");
            close(fd);
            return 127;
        }
        if (write_full(STDOUT_FILENO, buffer, wanted) != 0) {
            close(fd);
            return 127;
        }
        remaining -= (uint32_t) wanted;
    }
    close(fd);
    if (flags & 1u) fprintf(stderr, "motou-rootctl: command timed out\n");
    if (flags & 2u) fprintf(stderr, "motou-rootctl: output truncated\n");
    return exit_code > 255 ? 255 : exit_code;
}
