#include "phonehw_plugin.h"
#include <android/log.h>
#include <dlfcn.h>
#include <stdio.h>
#include <string.h>
#include <signal.h>
#include <sys/prctl.h>
#include <time.h>
#include <unistd.h>

static void log_line(const char *text) {
    __android_log_write(ANDROID_LOG_INFO, "PhoneHwPlugin", text);
}

static uint64_t monotonic_ns(void) {
    struct timespec now;
    clock_gettime(CLOCK_MONOTONIC, &now);
    return (uint64_t)now.tv_sec * 1000000000 + now.tv_nsec;
}

int run_session(void *lib, const PhoneHost *host, const char *name);

int main(int argc, char **argv) {
    int session = argc == 4 && !strcmp(argv[2], "--session");
    if (!session && argc != 3) return 2;
    if (session && prctl(PR_SET_PDEATHSIG, SIGKILL)) return 2;
    void *lib = dlopen(argv[1], RTLD_NOW | RTLD_LOCAL);
    if (!lib) { log_line(dlerror()); return 3; }
    const PhoneHost host = {PHONEHW_PLUGIN_ABI, log_line, monotonic_ns};
    if (session) return run_session(lib, &host, argv[3]);
    __typeof__(&phonehw_call) call = dlsym(lib, "phonehw_call");
    if (!call) { log_line(dlerror()); return 4; }
    char output[4096] = {0};
    int rc = call(&host, argv[2], output, sizeof(output));
    output[sizeof(output)-1] = 0;
    if (rc) { log_line(output); return 5; }
    printf("%d\n%s", getpid(), output);
    return 0;
}
