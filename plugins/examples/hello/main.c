#include "phonehw_plugin.h"
#include <stdio.h>
#include <string.h>
#include <unistd.h>
#ifndef VERSION
#define VERSION 1
#endif

int phonehw_call(const PhoneHost *host, const char *input, char *output, unsigned capacity) {
    if (host->abi != PHONEHW_PLUGIN_ABI) return 1;
    host->log("hello callback");
    if (!strcmp(input, "crash")) __builtin_trap();
    if (!strcmp(input, "timeout")) sleep(20);
    snprintf(output, capacity, "hello-v%d %s clock=%llu", VERSION, input,
             (unsigned long long)host->monotonic_ns());
    return 0;
}
