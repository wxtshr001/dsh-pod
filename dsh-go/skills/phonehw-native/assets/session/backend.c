#include "phonehw_plugin.h"

#include <errno.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static int64_t total = 0;
static int64_t step = 1;
static int running = 0;

static int parse_step(const char *text, int64_t *value) {
    char *end = NULL;
    long long parsed;

    if (text == NULL || text[0] == '\0' || value == NULL) return 0;
    errno = 0;
    parsed = strtoll(text, &end, 10);
    if (errno == ERANGE || end == text || *end != '\0') return 0;
    *value = (int64_t)parsed;
    return 1;
}

static void write_output(char *output, unsigned capacity) {
    if (output == NULL || capacity == 0) return;
    (void)snprintf(output, (size_t)capacity,
                   "累计计数：%lld（步长 %lld）",
                   (long long)total, (long long)step);
}

static void advance(void) {
    if (step > 0 && total > INT64_MAX - step) {
        total = INT64_MAX;
    } else if (step < 0 && total < INT64_MIN - step) {
        total = INT64_MIN;
    } else {
        total += step;
    }
}

int phonehw_session(const PhoneHost *host, const char *event, const char *input,
                    const int16_t *pcm, unsigned frames, char *output,
                    unsigned capacity) {
    (void)host;
    (void)pcm;
    (void)frames;

    if (output != NULL && capacity > 0) output[0] = '\0';
    if (event == NULL) return 0;

    if (strcmp(event, "create") == 0) {
        total = 0;
        step = 1;
        running = 0;
        write_output(output, capacity);
    } else if (strcmp(event, "start") == 0 || strcmp(event, "resume") == 0) {
        running = 1;
        write_output(output, capacity);
    } else if (strcmp(event, "pause") == 0 || strcmp(event, "stop") == 0) {
        running = 0;
        write_output(output, capacity);
    } else if (strcmp(event, "destroy") == 0) {
        total = 0;
        step = 1;
        running = 0;
    } else if (strcmp(event, "event") == 0) {
        int64_t next_step;
        if (parse_step(input, &next_step)) {
            step = next_step;
            write_output(output, capacity);
        } else if (output != NULL && capacity > 0) {
            (void)snprintf(output, (size_t)capacity, "请输入有效的十进制步长。");
        }
    } else if (strcmp(event, "tick") == 0) {
        if (running) advance();
        write_output(output, capacity);
    }

    return 0;
}
