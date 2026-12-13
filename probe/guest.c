#define _GNU_SOURCE
#include "phonehw.h"
#include <stdio.h>
#include <string.h>
#include <unistd.h>
#include <sys/wait.h>
#include <gnu/libc-version.h>
#define CHECK(expr)                                                                                        \
    do {                                                                                                   \
        if (!(expr)) {                                                                                     \
            fprintf(stderr, "FAIL line %d %s: %s\n", __LINE__, #expr, error);                              \
            return 1;                                                                                      \
        }                                                                                                  \
    } while (0)
static char error[256];
static char body[1048576];

static size_t count_bytes(const void *data, size_t length, void *user) {
    (void)data;
    *(size_t *)user += length;
    return length;
}

int main(int argc, char **argv) {
    CHECK(argc == 2);
    printf("glibc %s uid=%d\n", gnu_get_libc_version(), getuid());
    size_t count = 0;
    struct phonehw_request r = {.token = argv[1],
                                .method = "GET",
                                .path = "/v1/device/status",
                                .timeout_ms = 5000,
                                .write = count_bytes,
                                .user = &count};
    char saved = argv[1][42];
    argv[1][42] = 'X';
    CHECK(!phonehw_open(&r, error, sizeof(error)));
    argv[1][42] = saved;
    CHECK(!phonehw_request(&r, error, sizeof(error)) && count > 20);
    r.method = "POST";
    r.path = "/v1/plugin/run";
    CHECK(phonehw_request(&r, error, sizeof(error)) == 403 && strstr(error, "plugins_disabled"));
    puts("plugins disabled by default PASS");
    r.method = "GET";
    r.path = "/v1/not_found";
    CHECK(phonehw_request(&r, error, sizeof(error)) == 404 && strstr(error, "not_found"));
    r.path = "/v1/device/stream?seconds=1&interval_ms=250";
    CHECK(!phonehw_request(&r, error, sizeof(error)));
    printf("auth, status, 404, stream PASS (%zu bytes)\n", count);
    r.path = "/v1/device/stream?seconds=5&interval_ms=250";
    phonehw_session *s = phonehw_open(&r, error, sizeof(error));
    CHECK(s);
    struct phonehw_buffer b;
    CHECK(phonehw_next(s, &b, error, sizeof(error)) == 1);
    phonehw_close(s);
    r.path = "/v1/device/status";
    CHECK(!phonehw_request(&r, error, sizeof(error)));
    puts("early close and reconnect PASS");
    argv[1][0] = 'x';
    r.method = "POST";
    r.body = body;
    r.body_length = sizeof(body);
    body[sizeof(body) - 1] = 99;
    for (int mode = 0; mode <= 2; ++mode) {
        r.path = mode ? "/v1/video" : "/v1/audio";
        r.pool = mode;
        s = phonehw_open(&r, error, sizeof(error));
        CHECK(s);
        CHECK(phonehw_next(s, &b, error, sizeof(error)) == 1 && b.kind == PHONEHW_METADATA);
        CHECK(!phonehw_release(s));
        for (int i = 0; i < 24; ++i) {
            CHECK(phonehw_next(s, &b, error, sizeof(error)) == 1 && b.kind == PHONEHW_PACKET);
            CHECK(b.timestamp_ns == i * 20000000LL && b.size == (mode ? 3110400 : 640));
            if (!i) {
                CHECK(phonehw_next(s, &b, error, sizeof(error)) == -1);
                usleep(150000);
                if (mode == PHONEHW_DMA) {
                    int fd = dup(b.fd);
                    CHECK(fd >= 0);
                    char number[16];
                    snprintf(number, sizeof(number), "%d", fd);
                    fflush(stdout);
                    pid_t child = fork();
                    CHECK(child >= 0);
                    if (!child) {
                        execl("/tmp/vk_dma_import", "vk_dma_import", number, (char *)0);
                        _exit(127);
                    }
                    int status;
                    CHECK(waitpid(child, &status, 0) == child && WIFEXITED(status) &&
                          WEXITSTATUS(status) == 0);
                    close(fd);
                }
            }
            const unsigned char *bytes = b.data;
            for (size_t k = 4; k < b.size; ++k)
                CHECK(bytes[k] == i);
            CHECK(!phonehw_release(s));
        }
        CHECK(phonehw_next(s, &b, error, sizeof(error)) == 0);
        phonehw_close(s);
        printf("pool %d loan/hold/integrity PASS 24/24\n", mode);
    }
    return 0;
}

