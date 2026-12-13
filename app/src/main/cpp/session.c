#define _GNU_SOURCE
#include "phonehw_plugin.h"
#include <android/sharedmem.h>
#include <arpa/inet.h>
#include <dlfcn.h>
#include <errno.h>
#include <stddef.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

static int transfer(int fd, void *buffer, size_t n, int sending) {
    char *p = buffer;
    while (n) {
        ssize_t count = sending ? write(fd, p, n) : read(fd, p, n);
        if (count < 0 && errno == EINTR) continue;
        if (count <= 0) return -1;
        p += count;
        n -= count;
    }
    return 0;
}

static int connect_host(const char *name) {
    struct sockaddr_un addr = {.sun_family = AF_UNIX};
    size_t len = strlen(name);
    if (len >= sizeof(addr.sun_path)) return -1;
    memcpy(addr.sun_path + 1, name, len);
    int server = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (server < 0 || bind(server, (struct sockaddr *)&addr,
            offsetof(struct sockaddr_un, sun_path) + 1 + len) || listen(server, 1)) return -1;
    alarm(5);
    int client = accept(server, NULL, NULL);
    alarm(0);
    close(server);
    struct ucred peer;
    socklen_t size = sizeof(peer);
    if (client < 0 || getsockopt(client, SOL_SOCKET, SO_PEERCRED, &peer, &size)
            || peer.uid != getuid() || peer.pid != getppid()) return -1;
    return client;
}

static int send_buffer(int fd, int memory) {
    char marker = 'S';
    struct iovec data = {&marker, 1};
    union { struct cmsghdr align; char bytes[CMSG_SPACE(sizeof(int))]; } control = {0};
    struct msghdr msg = {.msg_iov = &data, .msg_iovlen = 1, .msg_control = control.bytes,
                          .msg_controllen = sizeof(control.bytes)};
    struct cmsghdr *header = CMSG_FIRSTHDR(&msg);
    header->cmsg_level = SOL_SOCKET;
    header->cmsg_type = SCM_RIGHTS;
    header->cmsg_len = CMSG_LEN(sizeof(int));
    memcpy(CMSG_DATA(header), &memory, sizeof(memory));
    return sendmsg(fd, &msg, MSG_NOSIGNAL) == 1 ? 0 : -1;
}

/* Dedicated process. The reply returns ownership of the single PCM slot.
 * Exiting the process closes descriptors and drops its mapping on every path. */
int run_session(void *lib, const PhoneHost *host, const char *name) {
    __typeof__(&phonehw_session) call = dlsym(lib, "phonehw_session");
    if (!call) return 4;
    int fd = connect_host(name);
    if (fd < 0) return 6;
    int memory = ASharedMemory_create("phonehw-pcm", 2048);
    if (memory < 0) return 7;
    const int16_t *pcm = mmap(NULL, 2048, PROT_READ, MAP_SHARED, memory, 0);
    if (pcm == MAP_FAILED || send_buffer(fd, memory)) return 7;
    close(memory);
    const char *events[] = {"create","start","event","pause","resume","stop","destroy","pcm","tick"};
    for (;;) {
        uint32_t header[2];
        if (transfer(fd, header, sizeof(header), 0)) return 8;
        unsigned event = ntohl(header[0]), len = ntohl(header[1]);
        char input[4097], output[4096] = {0};
        if (event >= sizeof(events)/sizeof(*events) || len >= sizeof(input)
                || transfer(fd, input, len, 0)) return 8;
        input[len] = 0;
        int rc = call(host, events[event], input, event == 7 ? pcm : NULL,
                      event == 7 ? 1024 : 0, output, sizeof(output));
        size_t n = strnlen(output, sizeof(output));
        if (rc || n == sizeof(output)) return 9;
        uint32_t size = htonl(n);
        if (transfer(fd, &size, sizeof(size), 1) || transfer(fd, output, n, 1)) return 8;
        if (event == 6) return 0;
    }
}
