#include "phonehw.h"
#include <errno.h>
#include <stdio.h>
#include <string.h>

static size_t output(const void *bytes, size_t size, void *file) {
    return fwrite(bytes, 1, size, file);
}

int main(int argc, char **argv) {
    if (argc != 6 || strcmp(argv[1],"request") || strcmp(argv[2],"POST") ||
        strcmp(argv[3],"/v1/ui/open") || strcmp(argv[4],"--input-json")) return 2;
    char error[256] = {0};
    struct phonehw_request req = {.method=argv[2], .path=argv[3], .body=argv[5],
        .body_length=strlen(argv[5]), .write=output, .user=stdout, .timeout_ms=2500};
    int rc = phonehw_request(&req, error, sizeof(error));
    if (rc) fprintf(stderr, "status=%d %s\n", rc,
                    rc < 0 && !strcmp(error, strerror(ETIMEDOUT)) ? "host_timeout" : error);
    return rc != 0;
}
