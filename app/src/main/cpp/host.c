#include "wire.h"
#include <android/sharedmem.h>
#include <fcntl.h>
#include <jni.h>
#include <linux/dma-heap.h>
#include <stdlib.h>
#include <string.h>

#define JNI(name) Java_io_github_localsensorbridge_SensorServer_##name

// SharedMemory.fromFileDescriptor is unavailable on Android 12.
JNIEXPORT jobject JNICALL JNI(mapPcm)(JNIEnv *env, jclass cls, jint fd) {
    (void)cls;
    if (ASharedMemory_getSize(fd) != 2048) return NULL;
    void *ptr = mmap(NULL, 2048, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (ptr == MAP_FAILED) return NULL;
    jobject view = (*env)->NewDirectByteBuffer(env, ptr, 2048);
    if (!view) munmap(ptr, 2048);
    return view;
}

JNIEXPORT void JNICALL JNI(unmapPcm)(JNIEnv *env, jclass cls, jobject buffer) {
    (void)cls;
    munmap((*env)->GetDirectBufferAddress(env, buffer), 2048);
}

typedef struct {
    int peer, dma, fd[SLOTS];
    uint32_t capacity, sent;
    Control *ctrl;
    void *slot[SLOTS];
} Session;

static int allocate(int dma, size_t size) {
    if (!dma)
        return ASharedMemory_create("phonehw", size);
    int heap = open("/dev/dma_heap/system", O_RDONLY | O_CLOEXEC);
    if (heap < 0)
        return -1;
    struct dma_heap_allocation_data req = {.len = size, .fd_flags = O_RDWR | O_CLOEXEC};
    int rc = ioctl(heap, DMA_HEAP_IOCTL_ALLOC, &req);
    close(heap);
    return rc < 0 ? -1 : (int)req.fd;
}
static void dispose(Session *s) {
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
JNIEXPORT void JNICALL JNI(disconnect)(JNIEnv *env, jclass cls, jlong handle) {
    (void)env;
    (void)cls;
    dispose((Session *)(intptr_t)handle);
}

static int offer(int peer, int fds[SLOTS + 1]) {
    char byte = '3';
    struct iovec data = {&byte, 1};
    union {
        struct cmsghdr align;
        char bytes[CMSG_SPACE(sizeof(int) * (SLOTS + 1))];
    } ancillary = {0};
    struct msghdr msg = {.msg_iov = &data,
                         .msg_iovlen = 1,
                         .msg_control = ancillary.bytes,
                         .msg_controllen = sizeof(ancillary.bytes)};
    struct cmsghdr *c = CMSG_FIRSTHDR(&msg);
    c->cmsg_level = SOL_SOCKET;
    c->cmsg_type = SCM_RIGHTS;
    c->cmsg_len = CMSG_LEN(sizeof(int) * (SLOTS + 1));
    memcpy(CMSG_DATA(c), fds, sizeof(int) * (SLOTS + 1));
    return sendmsg(peer, &msg, MSG_NOSIGNAL) == 1;
}

JNIEXPORT jlong JNICALL JNI(connectPool)(JNIEnv *env, jclass cls, jint peer, jint mode) {
    (void)env;
    (void)cls;
    Session *s = calloc(1, sizeof(*s));
    if (!s)
        return 0;
    s->peer = peer;
    s->capacity = mode ? LARGE : SMALL;
    s->dma = mode == 2;
    for (int i = 0; i < SLOTS; ++i)
        s->fd[i] = -1;
    int fds[SLOTS + 1];
    fds[0] = allocate(0, sizeof(Control));
    if (fds[0] < 0)
        goto fail;
    s->ctrl = mmap(NULL, sizeof(Control), PROT_READ | PROT_WRITE, MAP_SHARED, fds[0], 0);
    if (s->ctrl == MAP_FAILED)
        goto fail;
    for (int i = 0; i < SLOTS; ++i) {
        fds[i + 1] = s->fd[i] = allocate(s->dma, s->capacity);
        if (s->fd[i] < 0)
            goto fail;
        s->slot[i] = mmap(NULL, s->capacity, PROT_READ | PROT_WRITE, MAP_SHARED, s->fd[i], 0);
        if (s->slot[i] == MAP_FAILED)
            goto fail;
    }
    if (!offer(peer, fds))
        goto fail;
    close(fds[0]);
    return (jlong)(intptr_t)s;
fail:
    if (fds[0] >= 0)
        close(fds[0]);
    dispose(s);
    return 0;
}

JNIEXPORT jbyteArray JNICALL JNI(command)(JNIEnv *env, jclass cls, jlong handle) {
    (void)cls;
    Session *s = (Session *)(intptr_t)handle;
    Control *c = s->ctrl;
    if (wait_change(s->peer, &c->submitted, 0, now_ms() + 4000))
        return NULL;
    uint32_t p = c->path_len, b = c->body_len, method = c->method;
    if (!p || p > MAX_PATH_BYTES || b > MAX_BODY || method > 1 || (!method && b))
        return NULL;
    jbyteArray a = (*env)->NewByteArray(env, p + b + 3);
    if (!a)
        return NULL;
    jbyte head[] = {(jbyte)method, (jbyte)(p >> 8), (jbyte)p};
    (*env)->SetByteArrayRegion(env, a, 0, 3, head);
    (*env)->SetByteArrayRegion(env, a, 3, p, (jbyte *)c->path);
    if (b)
        (*env)->SetByteArrayRegion(env, a, 3 + p, b, (jbyte *)c->body);
    return a;
}

JNIEXPORT jboolean JNICALL JNI(emit)(JNIEnv *env, jclass cls, jlong handle, jint kind, jint code,
                                     jbyteArray bytes, jint offset, jint size, jlong timestamp) {
    (void)cls;
    Session *s = (Session *)(intptr_t)handle;
    Control *c = s->ctrl;
    if ((uint32_t)size > s->capacity || offset < 0 || offset > (*env)->GetArrayLength(env, bytes) - size ||
        !alive(s->peer))
        return JNI_FALSE;
    uint32_t r = acquire(&c->released);
    if (s->sent - r >= SLOTS &&
        (s->sent - r != SLOTS || wait_change(s->peer, &c->released, r, now_ms() + 5000)))
        return JNI_FALSE;
    uint32_t i = s->sent % SLOTS;
    if (size) {
        if (s->dma && sync_dma(s->fd[i], DMA_BUF_SYNC_START | DMA_BUF_SYNC_WRITE))
            return JNI_FALSE;
        (*env)->GetByteArrayRegion(env, bytes, offset, size, s->slot[i]);
        if (s->dma && sync_dma(s->fd[i], DMA_BUF_SYNC_END | DMA_BUF_SYNC_WRITE))
            return JNI_FALSE;
        if ((*env)->ExceptionCheck(env))
            return JNI_FALSE;
    }
    c->records[i] = (Record){kind, size, code, 0, timestamp};
    publish(&c->produced, ++s->sent);
    return JNI_TRUE;
}
