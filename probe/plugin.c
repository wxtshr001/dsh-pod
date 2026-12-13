#include "phonehw.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static size_t print_result(const void *data, size_t n, void *user) {
    return fwrite(data, 1, n, user);
}

int main(int argc, char **argv) {
    static char data[1048577];
    char path[256], error[512] = {0};
    if (argc != 4 || strlen(argv[2]) != 64 || strlen(argv[3]) > 64) return 2;
    FILE *file = fopen(argv[1], "rb");
    if (!file) return 3;
    size_t size = fread(data, 1, sizeof(data), file);
    if (ferror(file) || size == sizeof(data)) return 4;
    fclose(file);
    snprintf(path, sizeof(path), "/v1/plugin/run?sha256=%s&input=%s", argv[2], argv[3]);
    struct phonehw_request req = {.method="POST", .path=path, .body=data, .body_length=size,
        .write=print_result, .user=stdout, .timeout_ms=20000};
    int rc = phonehw_request(&req, error, sizeof(error));
    if (rc) fprintf(stderr, "status=%d %s\n", rc, error);
    else puts("");
    return rc != 0;
}
