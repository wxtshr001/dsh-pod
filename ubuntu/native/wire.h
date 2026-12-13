#pragma once
#include <errno.h>
#include <stddef.h>
#include <stdint.h>
#include <poll.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <time.h>
#include <unistd.h>
#include <linux/dma-buf.h>

// PHW3, little-endian. No pointers or libc-specific synchronization types.
enum { SLOTS = 4, SMALL = 65536, LARGE = 4194304, MAX_PATH_BYTES = 8192, MAX_BODY = 1048576 };
enum { BYTES = 1, META, PACKET, END, ERROR_RECORD };
typedef struct {
    uint32_t kind, size, status, reserved;
    int64_t timestamp;
} Record;
typedef struct {
    _Alignas(64) uint32_t submitted;
    _Alignas(64) uint32_t produced;
    _Alignas(64) uint32_t released;
    _Alignas(64) Record records[SLOTS];
    uint32_t method, path_len, body_len;
    char path[MAX_PATH_BYTES];
    char body[MAX_BODY];
} Control;
_Static_assert(sizeof(Record) == 24 && offsetof(Control, path) == 300, "PHW3 layout");
_Static_assert(__atomic_always_lock_free(4, 0), "requires atomic 32-bit words");

static inline int64_t now_ms(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (int64_t)t.tv_sec * 1000 + t.tv_nsec / 1000000;
}
static inline uint32_t acquire(uint32_t *word) { return __atomic_load_n(word, __ATOMIC_ACQUIRE); }
static inline void publish(uint32_t *word, uint32_t value) {
    __atomic_store_n(word, value, __ATOMIC_RELEASE);
    syscall(SYS_futex, word, 1 /* FUTEX_WAKE */, 1, NULL, NULL, 0);
}
static inline int alive(int fd) {
    struct pollfd peer = {.fd = fd, .events = POLLIN};
    int rc = poll(&peer, 1, 0);
    if (!rc || (rc < 0 && errno == EINTR))
        return 1;
    errno = EPIPE;
    return 0;
}
// Recheck the sequence after peer close: a terminal record may already be visible.
static inline int wait_change(int fd, uint32_t *word, uint32_t old, int64_t deadline) {
    while (acquire(word) == old) {
        int64_t remaining = deadline - now_ms();
        if (remaining <= 0) {
            errno = ETIMEDOUT;
            return -1;
        }
        if (!alive(fd))
            return acquire(word) == old ? -1 : 0;
        struct timespec slice = {0, (remaining < 100 ? remaining : 100) * 1000000};
        if (syscall(SYS_futex, word, 0 /* FUTEX_WAIT */, old, &slice, NULL, 0) < 0 && errno != EAGAIN &&
            errno != EINTR && errno != ETIMEDOUT)
            return -1;
    }
    return 0;
}
static inline int sync_dma(int fd, uint64_t flags) {
    struct dma_buf_sync sync = {.flags = flags};
    int rc;
    do {
        rc = ioctl(fd, DMA_BUF_IOCTL_SYNC, &sync);
    } while (rc < 0 && errno == EINTR);
    return rc;
}
