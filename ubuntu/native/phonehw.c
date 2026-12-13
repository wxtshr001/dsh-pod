#define _GNU_SOURCE
#include "phonehw.h"
#include "wire.h"
#include <fcntl.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <sys/un.h>

static int fail(char *error, size_t size, const char *message) {
    if (error && size)
        snprintf(error, size, "%s", message);
    return -1;
}

static int visible_ascii(const char *text) {
    for (const unsigned char *p = (const unsigned char *)text; *p; ++p) {
        if (*p <= 0x20 || *p > 0x7e)
            return 0;
    }
    return 1;
}

static int load_token_file(char *token, size_t size) {
    const char *path = getenv("PHONEHW_TOKEN_FILE");
    char default_path[PATH_MAX];
    if (!path || !*path) {
        const char *config = getenv("XDG_CONFIG_HOME");
        const char *home = getenv("HOME");
        if ((!config || !*config) && !home)
            return -1;
        int written = config && *config
                          ? snprintf(default_path, sizeof(default_path), "%s/phonehw/token", config)
                          : snprintf(default_path, sizeof(default_path), "%s/.config/phonehw/token", home);
        if (written < 0 || (size_t)written >= sizeof(default_path))
            return -1;
        path = default_path;
    }
    int fd = open(path, O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK);
    if (fd < 0)
        return -1;
    struct stat info;
    ssize_t count = -1;
    if (!fstat(fd, &info) && S_ISREG(info.st_mode) && info.st_uid == getuid() && !(info.st_mode & 077))
        count = read(fd, token, size - 1);
    close(fd);
    if (count <= 0 || (size_t)count == size - 1)
        return -1;
    if (memchr(token, '\0', (size_t)count))
        return -1;
    while (count > 0 && (token[count - 1] == '\n' || token[count - 1] == '\r'))
        --count;
    token[count] = '\0';
    return 0;
}

struct phonehw_session {
    int peer, pool, borrowed, done;
    int fd[SLOTS];
    uint32_t capacity, consumed;
    long timeout;
    Control *ctrl;
    void *slot[SLOTS];
};

static int receive_pool(phonehw_session *s) {
    char marker;
    struct iovec vec = {&marker, 1};
    union {
        struct cmsghdr header;
        char bytes[CMSG_SPACE(sizeof(int) * (SLOTS + 1))];
    } ancillary;
    struct msghdr msg = {.msg_iov = &vec,
                         .msg_iovlen = 1,
                         .msg_control = ancillary.bytes,
                         .msg_controllen = sizeof(ancillary)};
    if (recvmsg(s->peer, &msg, MSG_CMSG_CLOEXEC) != 1)
        return -1;
    struct cmsghdr *hdr = CMSG_FIRSTHDR(&msg);
    if (!hdr || hdr->cmsg_level != SOL_SOCKET || hdr->cmsg_type != SCM_RIGHTS)
        return -1;
    int *fds = (int *)CMSG_DATA(hdr);
    if (marker != '3' || hdr->cmsg_len != CMSG_LEN(sizeof(int) * (SLOTS + 1)) ||
        (msg.msg_flags & MSG_CTRUNC)) {
        for (size_t i = 0; i < (hdr->cmsg_len - CMSG_LEN(0)) / sizeof(int); ++i)
            close(fds[i]);
        return -1;
    }
    memcpy(s->fd, fds + 1, sizeof(s->fd));
    s->ctrl = mmap(NULL, sizeof(Control), PROT_READ | PROT_WRITE, MAP_SHARED, fds[0], 0);
    close(fds[0]);
    if (s->ctrl == MAP_FAILED)
        return -1;
    for (int i = 0; i < SLOTS; ++i) {
        s->slot[i] = mmap(NULL, s->capacity, PROT_READ, MAP_SHARED, s->fd[i], 0);
        if (s->slot[i] == MAP_FAILED)
            return -1;
    }
    return 0;
}

int phonehw_release(phonehw_session *s) {
    if (!s || !s->borrowed)
        return -1;
    if (s->pool == PHONEHW_DMA &&
        sync_dma(s->fd[s->consumed % SLOTS], DMA_BUF_SYNC_END | DMA_BUF_SYNC_READ))
        return -1;
    s->borrowed = 0;
    publish(&s->ctrl->released, ++s->consumed);
    return 0;
}

void phonehw_close(phonehw_session *s) {
    if (!s)
        return;
    if (s->borrowed)
        phonehw_release(s);
    if (s->peer >= 0)
        close(s->peer);
    if (s->ctrl && s->ctrl != MAP_FAILED)
        munmap(s->ctrl, sizeof(Control));
    for (int i = 0; i < SLOTS; ++i) {
        if (s->slot[i] && s->slot[i] != MAP_FAILED)
            munmap(s->slot[i], s->capacity);
        if (s->fd[i] >= 0)
            close(s->fd[i]);
    }
    free(s);
}

phonehw_session *phonehw_open(const struct phonehw_request *r, char *error, size_t size) {
    if (error && size)
        *error = 0;
    if (!r || !r->method || !r->path || (strcmp(r->method, "GET") && strcmp(r->method, "POST")) ||
        strncmp(r->path, "/v1/", 4) || !visible_ascii(r->path) || strlen(r->path) > MAX_PATH_BYTES ||
        r->body_length > MAX_BODY || (r->body_length && (!r->body || !strcmp(r->method, "GET"))) ||
        r->timeout_ms < 0 || r->timeout_ms > INT_MAX || r->pool < 0 || r->pool > PHONEHW_DMA) {
        fail(error, size, "Invalid phonehw request");
        return NULL;
    }
    char stored[4096];
    const char *token = r->token;
    if (!token) {
        token = getenv("PHONEHW_TOKEN");
        if (!token || !*token)
            token = getenv("PHONE_SENSOR_TOKEN");
        if ((!token || !*token) && !load_token_file(stored, sizeof(stored)))
            token = stored;
    }
    if (!token || strlen(token) != 43 || !visible_ascii(token)) {
        fail(error, size, "Run phonehw configure with the 43-character session token");
        return NULL;
    }
    phonehw_session *s = calloc(1, sizeof(*s));
    if (!s) {
        fail(error, size, "Out of memory");
        return NULL;
    }
    s->pool = r->pool;
    s->capacity = r->pool ? LARGE : SMALL;
    s->timeout = r->timeout_ms ? r->timeout_ms : 60000;
    for (int i = 0; i < SLOTS; ++i)
        s->fd[i] = -1;
    s->peer = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    struct sockaddr_un addr = {.sun_family = AF_UNIX};
    int n = snprintf(addr.sun_path + 1, sizeof(addr.sun_path) - 1, "phonehw.%.16s", token);
    long ms = s->timeout < 4000 ? s->timeout : 4000;
    struct timeval tv = {ms / 1000, (ms % 1000) * 1000};
    if (s->peer < 0 || setsockopt(s->peer, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv)) ||
        setsockopt(s->peer, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv)) ||
        connect(s->peer, (struct sockaddr *)&addr, offsetof(struct sockaddr_un, sun_path) + 1 + n)) {
        fail(error, size, "Cannot connect: check the same-app bridge and current token");
        goto bad;
    }
    char hello[32] = "PHW3";
    hello[4] = (char)r->pool;
    memcpy(hello + 5, token + 16, 27);
    if (send(s->peer, hello, sizeof(hello), MSG_NOSIGNAL) != sizeof(hello) || receive_pool(s)) {
        fail(error, size, "Pool unavailable: check UID, token, protocol and requested buffer type");
        goto bad;
    }
    Control *c = s->ctrl;
    c->method = !strcmp(r->method, "POST");
    c->path_len = strlen(r->path);
    c->body_len = r->body_length;
    memcpy(c->path, r->path, strlen(r->path));
    if (r->body_length)
        memcpy(c->body, r->body, r->body_length);
    publish(&c->submitted, 1);
    return s;
bad:
    phonehw_close(s);
    return NULL;
}

int phonehw_next(phonehw_session *s, struct phonehw_buffer *out, char *error, size_t size) {
    if (!s || !out || s->borrowed)
        return fail(error, size, "Invalid session or outstanding loan");
    if (s->done)
        return 0;
    if (wait_change(s->peer, &s->ctrl->produced, s->consumed, now_ms() + s->timeout))
        return fail(error, size, strerror(errno));
    uint32_t i = s->consumed % SLOTS;
    Record item = s->ctrl->records[i];
    if (item.size > s->capacity || item.kind < BYTES || item.kind > ERROR_RECORD ||
        acquire(&s->ctrl->produced) - s->consumed > SLOTS)
        return fail(error, size, "Invalid shared record");
    if (item.kind == END) {
        s->done = 1;
        return 0;
    }
    if (s->pool == PHONEHW_DMA && sync_dma(s->fd[i], DMA_BUF_SYNC_START | DMA_BUF_SYNC_READ))
        return fail(error, size, "DMA-BUF read sync failed");
    s->borrowed = 1;
    if (item.kind == ERROR_RECORD) {
        if (error && size)
            snprintf(error, size, "%.*s", (int)item.size, (char *)s->slot[i]);
        s->done = 1;
        phonehw_release(s);
        return item.status >= 400 && item.status <= 599 ? (int)item.status : -1;
    }
    *out = (struct phonehw_buffer){s->slot[i], item.size, item.timestamp, item.kind, s->fd[i]};
    return 1;
}

int phonehw_request(const struct phonehw_request *r, char *error, size_t size) {
    phonehw_session *s = phonehw_open(r, error, size);
    if (!s)
        return -1;
    int rc;
    struct phonehw_buffer buffer;
    while ((rc = phonehw_next(s, &buffer, error, size)) == 1) {
        if (buffer.kind != META && r->write && r->write(buffer.data, buffer.size, r->user) != buffer.size) {
            rc = fail(error, size, "Reader cancelled");
            break;
        }
        if (phonehw_release(s)) {
            rc = fail(error, size, "Buffer release failed");
            break;
        }
    }
    phonehw_close(s);
    return rc;
}
