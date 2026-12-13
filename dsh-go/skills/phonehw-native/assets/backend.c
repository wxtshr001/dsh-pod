#include "phonehw_plugin.h"
#include <stdio.h>
#include <stdlib.h>
#include <errno.h>

int phonehw_call(const PhoneHost *host, const char *input, char *output, unsigned capacity) {
    if (host->abi != PHONEHW_PLUGIN_ABI) return 1;
    char *end;
    errno = 0;
    long n = strtol(input, &end, 10);
    if (errno || end == input || *end || n < -10000 || n > 10000) {
        snprintf(output, capacity, "请输入 -10000 到 10000 之间的整数");
        return 0;
    }
    int len = snprintf(output, capacity, "%ld", n * n);
    return len < 0 || (unsigned)len >= capacity;
}