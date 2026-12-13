#include "phonehw_plugin.h"

#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define FFT_SIZE 1024U
#define BAR_COUNT 48U
#define OUTPUT_SIZE 1024U

int phonehw_session(const PhoneHost *host, const char *event,
                    const char *input, const int16_t *pcm, unsigned frames,
                    char *output, unsigned capacity);

static unsigned checks;

static void check(int condition, const char *message) {
    ++checks;
    if (!condition) {
        fprintf(stderr, "FAIL: %s\n", message);
        exit(EXIT_FAILURE);
    }
}

static double field_number(const char *json, const char *field) {
    const char *position = strstr(json, field);
    check(position != NULL, "expected JSON field exists");
    return strtod(position + strlen(field), NULL);
}

static void read_bars(const char *json, double bars[BAR_COUNT]) {
    const char *position = strstr(json, "\"spectrum\":[");
    unsigned i;
    check(position != NULL, "spectrum array exists");
    position += strlen("\"spectrum\":[");
    for (i = 0U; i < BAR_COUNT; ++i) {
        char *end;
        bars[i] = strtod(position, &end);
        check(end != position, "spectrum value parses");
        check(bars[i] >= 0.0 && bars[i] <= 1.0,
              "spectrum value stays in 0..1");
        position = end;
        if (i + 1U < BAR_COUNT) {
            check(*position == ',', "spectrum values are comma-separated");
            ++position;
        }
    }
    check(*position == ']', "spectrum has exactly 48 values");
}

static void generate_tone(int16_t pcm[FFT_SIZE], double frequency,
                          double amplitude) {
    const double phase = 0.31;
    unsigned i;
    for (i = 0U; i < FFT_SIZE; ++i) {
        double value = amplitude * 32767.0 *
                       sin(2.0 * 3.14159265358979323846 * frequency *
                           (double)i / 16000.0 + phase);
        pcm[i] = (int16_t)lrint(value);
    }
}

static int call_pcm(const int16_t pcm[FFT_SIZE], unsigned frames,
                    char output[OUTPUT_SIZE], unsigned capacity) {
    return phonehw_session(NULL, "pcm", NULL, pcm, frames,
                           output, capacity);
}

static void test_tone(int16_t pcm[FFT_SIZE], double frequency,
                      unsigned expected_bar) {
    char output[OUTPUT_SIZE];
    double bars[BAR_COUNT];
    double peak;
    double db;
    double tallest = -1.0;
    unsigned tallest_index = 0U;
    unsigned i;

    generate_tone(pcm, frequency, 0.1);
    check(call_pcm(pcm, FFT_SIZE, output, sizeof(output)) == 0,
          "PCM tone succeeds");
    peak = field_number(output, "\"peak\":");
    db = field_number(output, "\"db\":");
    check(fabs(peak - frequency) < 1.0, "interpolated tone frequency is accurate");
    check(fabs(db - (-20.0)) < 0.3, "tone dBFS is calibrated");
    read_bars(output, bars);
    for (i = 0U; i < BAR_COUNT; ++i) {
        if (bars[i] > tallest) {
            tallest = bars[i];
            tallest_index = i;
        }
    }
    check(tallest_index == expected_bar, "tone appears in its linear spectrum band");
    check(fabs(tallest - 0.1) < 0.02, "spectrum bar reflects linear amplitude");
}

int main(void) {
    int16_t pcm[FFT_SIZE] = {0};
    char output[OUTPUT_SIZE];
    double bars[BAR_COUNT];
    unsigned i;

    check(phonehw_session(NULL, "create", NULL, NULL, 0U,
                          output, sizeof(output)) == 0 && output[0] == '\0',
          "create returns empty output");
    check(phonehw_session(NULL, "start", NULL, NULL, 0U,
                          output, sizeof(output)) == 0 && output[0] == '\0',
          "start returns empty output");
    check(phonehw_session(NULL, "pause", NULL, NULL, 0U,
                          output, sizeof(output)) == 0 && output[0] == '\0',
          "pause returns empty output");
    check(phonehw_session(NULL, "resume", NULL, NULL, 0U,
                          output, sizeof(output)) == 0 && output[0] == '\0',
          "resume returns empty output");
    check(phonehw_session(NULL, "stop", NULL, NULL, 0U,
                          output, sizeof(output)) == 0 && output[0] == '\0',
          "stop returns empty output");
    check(phonehw_session(NULL, "destroy", NULL, NULL, 0U,
                          output, sizeof(output)) == 0 && output[0] == '\0',
          "destroy returns empty output");
    check(phonehw_session(NULL, "tick", NULL, NULL, 0U,
                          output, sizeof(output)) == 0 && output[0] == '\0',
          "tick returns empty output");

    check(phonehw_session(NULL, "event", "0", NULL, 0U,
                          output, sizeof(output)) == 0,
          "minimum gain is accepted");
    check(call_pcm(pcm, FFT_SIZE, output, sizeof(output)) == 0,
          "silent PCM succeeds");
    check(field_number(output, "\"peak\":") == 0.0,
          "silence reports zero peak frequency");
    check(field_number(output, "\"db\":") == -120.0,
          "silence uses the dBFS floor");
    read_bars(output, bars);
    for (i = 0U; i < BAR_COUNT; ++i) {
        check(bars[i] == 0.0, "silence has empty spectrum bars");
    }

    test_tone(pcm, 440.0, 2U);
    test_tone(pcm, 1000.0, 6U);
    test_tone(pcm, 3000.0, 18U);

    check(phonehw_session(NULL, "event", "36", NULL, 0U,
                          output, sizeof(output)) == 0,
          "maximum gain is accepted");
    check(call_pcm(pcm, FFT_SIZE, output, sizeof(output)) == 0,
          "PCM succeeds at maximum gain");
    check(field_number(output, "\"gain\":") == 36.0,
          "configured gain is reported");
    read_bars(output, bars);
    check(bars[18] == 1.0, "display gain clips bars at one");

    check(phonehw_session(NULL, "event", "37", NULL, 0U,
                          output, sizeof(output)) != 0,
          "gain above range is rejected");
    check(phonehw_session(NULL, "event", "-1", NULL, 0U,
                          output, sizeof(output)) != 0,
          "negative gain is rejected");
    check(phonehw_session(NULL, "event", "x", NULL, 0U,
                          output, sizeof(output)) != 0,
          "nonnumeric gain is rejected");
    check(phonehw_session(NULL, "event", NULL, NULL, 0U,
                          output, sizeof(output)) != 0,
          "missing gain is rejected");
    check(phonehw_session(NULL, "unknown", NULL, NULL, 0U,
                          output, sizeof(output)) != 0,
          "unknown event is rejected");

    check(call_pcm(pcm, FFT_SIZE - 1U, output, sizeof(output)) != 0,
          "wrong PCM frame count is rejected");
    check(phonehw_session(NULL, "pcm", NULL, NULL, FFT_SIZE,
                          output, sizeof(output)) != 0,
          "missing PCM is rejected");
    check(call_pcm(pcm, FFT_SIZE, output, 1U) != 0 && output[0] == '\0',
          "undersized output buffer fails cleanly");
    check(call_pcm(pcm, FFT_SIZE, output, 0U) != 0,
          "zero output capacity is rejected");

    printf("FFT backend: %u checks passed\n", checks);
    return EXIT_SUCCESS;
}
