#include "phonehw_plugin.h"

#include <ctype.h>
#include <errno.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#ifndef VERSION
#define VERSION 1
#endif

#define MIDEA_CARRIER_HZ 38000u
#define MIDEA_HEADER_MARK_US 4480u
#define MIDEA_HEADER_SPACE_US 4480u
#define MIDEA_BIT_MARK_US 560u
#define MIDEA_ONE_SPACE_US 1680u
#define MIDEA_ZERO_SPACE_US 560u
#define MIDEA_MIN_GAP_US 5600u
#define MIDEA_MESSAGE_GAP_US 105600u
#define MIDEA_BITS 48u
#define MIDEA_MASK UINT64_C(0xFFFFFFFFFFFF)
#define MIDEA_TOGGLE_SWING UINT64_C(0xA201FFFFFF7C)
#define MIDEA_MAX_PULSES 400u

struct parsed_state {
    int power;
    int temp_c;
    int mode;
    int fan;
    int swing;
};

struct json_writer {
    char *buffer;
    unsigned capacity;
    unsigned used;
};

static void host_log(const PhoneHost *host, const char *message) {
    if (host && host->log)
        host->log(message);
}

static int parse_state(const char *input, struct parsed_state *state) {
    long values[5];
    const char *cursor = input;
    int i;

    if (!input || !state)
        return 0;

    for (i = 0; i < 5; ++i) {
        char *end;
        long value;

        while (*cursor && isspace((unsigned char)*cursor))
            ++cursor;
        if (!*cursor)
            return 0;

        errno = 0;
        value = strtol(cursor, &end, 10);
        if (end == cursor || errno == ERANGE)
            return 0;
        values[i] = value;
        cursor = end;

        if (i < 4 && !isspace((unsigned char)*cursor))
            return 0;
    }

    while (*cursor && isspace((unsigned char)*cursor))
        ++cursor;
    if (*cursor)
        return 0;

    if ((values[0] != 0 && values[0] != 1) ||
        values[1] < 16 || values[1] > 30 ||
        values[2] < 0 || values[2] > 4 ||
        values[3] < 0 || values[3] > 3 ||
        (values[4] != 0 && values[4] != 1))
        return 0;

    state->power = (int)values[0];
    state->temp_c = (int)values[1];
    state->mode = (int)values[2];
    state->fan = (int)values[3];
    state->swing = (int)values[4];
    return 1;
}

static uint8_t reverse_bits(uint8_t value) {
    value = (uint8_t)(((value & 0x55u) << 1) | ((value >> 1) & 0x55u));
    value = (uint8_t)(((value & 0x33u) << 2) | ((value >> 2) & 0x33u));
    return (uint8_t)((value << 4) | (value >> 4));
}

static uint8_t midea_checksum(const uint8_t state[6]) {
    uint8_t sum = 0;
    int i;

    /* IRremoteESP8266 reverses each of the first five bytes, sums modulo 256,
     * takes the two's complement, then reverses the result for byte zero. */
    for (i = 0; i < 5; ++i)
        sum = (uint8_t)(sum + reverse_bits(state[i]));
    return reverse_bits((uint8_t)(0u - sum));
}

static uint64_t make_state(const struct parsed_state *state) {
    static const uint8_t mode_code[5] = {2, 0, 1, 4, 3};
    uint8_t bytes[6];
    uint8_t temp_c;
    uint64_t raw = 0;
    int i;

    /* Midea supports 17..30 C; IRMideaAC::setTemp clamps a 16 C request to
     * its protocol minimum. The input contract still accepts 16..30. */
    temp_c = (uint8_t)(state->temp_c < 17 ? 17 : state->temp_c);

    bytes[0] = 0xA1; /* Command type 1 with the usual 0b10100 header. */
    bytes[1] = (uint8_t)((state->power ? 0x80u : 0u) |
                         ((unsigned)state->fan << 3) |
                         mode_code[state->mode]);
    /* Preserve bit 6 from the Midea reset frame (0x6F), clear Fahrenheit bit 5. */
    bytes[2] = (uint8_t)(0x40u | (temp_c - 17));
    bytes[3] = 0xFF; /* Sensor temperature disabled; off timer disabled. */
    bytes[4] = 0xFF; /* Off timer disabled; beep disabled. */
    bytes[5] = 0;
    bytes[5] = midea_checksum(bytes);

    for (i = 0; i < 6; ++i)
        raw = (raw << 8) | bytes[i];
    return raw;
}

static int append_frame(uint32_t *pattern, unsigned *count,
                        uint64_t message, uint32_t gap_us) {
    int bit;

    if (*count + 2u + MIDEA_BITS * 2u + 2u > MIDEA_MAX_PULSES)
        return 0;

    pattern[(*count)++] = MIDEA_HEADER_MARK_US;
    pattern[(*count)++] = MIDEA_HEADER_SPACE_US;
    for (bit = (int)MIDEA_BITS - 1; bit >= 0; --bit) {
        pattern[(*count)++] = MIDEA_BIT_MARK_US;
        pattern[(*count)++] = (message & (UINT64_C(1) << bit))
                                  ? MIDEA_ONE_SPACE_US
                                  : MIDEA_ZERO_SPACE_US;
    }
    pattern[(*count)++] = MIDEA_BIT_MARK_US;
    pattern[(*count)++] = gap_us;
    return 1;
}

static int append_message(uint32_t *pattern, unsigned *count,
                          uint64_t message) {
    if (!append_frame(pattern, count, message, MIDEA_MIN_GAP_US))
        return 0;
    return append_frame(pattern, count, (~message) & MIDEA_MASK,
                        MIDEA_MESSAGE_GAP_US);
}

/* Layout and timings: IRremoteESP8266 src/ir_Coolix.h and ir_Coolix.cpp. */
#define COOLIX_TEST_CODE UINT32_C(0xB2BFD0)
#define COOLIX_OFF UINT32_C(0xB27BE0)
#define COOLIX_SWING UINT32_C(0xB26BE0)
static uint32_t make_coolix_state(const struct parsed_state *state) {
    static const uint8_t mode_code[5] = {2, 0, 1, 1, 3};
    static const uint8_t fan_code[4] = {5, 4, 2, 1};
    static const uint8_t temp_code[14] = {0, 1, 3, 2, 6, 7, 5, 4, 12, 13, 9, 8, 10, 11};
    if (state->swing) return COOLIX_SWING; /* Standalone toggle; no power command. */
    if (!state->power) return COOLIX_OFF;
    unsigned fan = fan_code[state->fan];
    if (state->fan == 0 && (state->mode == 0 || state->mode == 2)) fan = 0;
    unsigned temp = state->mode == 3 ? 14u : temp_code[(state->temp_c < 17 ? 17 : state->temp_c) - 17];
    return UINT32_C(0xB21F00) | (fan << 13) | (temp << 4) | (mode_code[state->mode] << 2);
}

/* Each byte is followed by its inverse; send the entire frame twice. */
static void encode_coolix(uint32_t *pattern, unsigned *count, uint32_t message) {
    for (unsigned frame = 0; frame < 2; ++frame) {
        pattern[(*count)++] = 4692;
        pattern[(*count)++] = 4416;
        for (int shift = 16; shift >= 0; shift -= 8) {
            unsigned byte = (message >> shift) & 0xFFu;
            unsigned pair = (byte << 8) | (byte ^ 0xFFu);
            for (int bit = 15; bit >= 0; --bit) {
                pattern[(*count)++] = 552;
                pattern[(*count)++] = ((pair >> bit) & 1u) ? 1656 : 552;
            }
        }
        pattern[(*count)++] = 552;
        pattern[(*count)++] = frame == 0 ? 5244 : 105244;
    }
}

static int writer_appendf(struct json_writer *writer, const char *format, ...) {
    va_list args;
    int written;

    if (!writer || writer->used >= writer->capacity)
        return 0;
    va_start(args, format);
    written = vsnprintf(writer->buffer + writer->used,
                        writer->capacity - writer->used, format, args);
    va_end(args);
    if (written < 0 || (unsigned)written >= writer->capacity - writer->used)
        return 0;
    writer->used += (unsigned)written;
    return 1;
}

int phonehw_call(const PhoneHost *host, const char *input, char *output,
                 unsigned capacity) {
    struct parsed_state state = {0};
    struct json_writer writer;
    const int coolix_test = input &&
        (strcmp(input, "coolix-test") == 0 || strcmp(input, "coolix-test\n") == 0);
    const int coolix_state = input && strncmp(input, "coolix ", 7) == 0;
    const int agent = input && strncmp(input, "agent ", 6) == 0;
    const int coolix = coolix_test || coolix_state || agent;
    uint32_t pattern[MIDEA_MAX_PULSES];
    unsigned count = 0;
    unsigned duration_us = 0;
    unsigned i;
    uint64_t message;
    char diagnostic[160];

    if (output && capacity)
        output[0] = '\0';
    if (!host || host->abi != PHONEHW_PLUGIN_ABI || !output || !capacity) {
        host_log(host, "Midea plugin received an invalid host or output buffer");
        return -1;
    }
    if (agent) {
        /* The authorized operation accepts only a target temperature, never a toggle or raw frame. */
        const char *target = input + 6;
        if (strlen(target) != 2 || !isdigit((unsigned char)target[0]) || !isdigit((unsigned char)target[1]))
            return -1;
        state.temp_c = 10 * (target[0] - '0') + (target[1] - '0');
        if (state.temp_c < 17 || state.temp_c > 30)
            return -1;
        state.power = 1;
        state.mode = 1;
    } else if (!coolix_test && !parse_state(coolix_state ? input + 7 : input, &state)) {
        host_log(host, "Midea input must be: power temp mode fan swing (optional coolix prefix)");
        return -1;
    }
    if (coolix) {
        message = coolix_test ? COOLIX_TEST_CODE : make_coolix_state(&state);
        encode_coolix(pattern, &count, (uint32_t)message);
    } else {
        message = make_state(&state);
        if (!append_message(pattern, &count, message) ||
            (state.swing && !append_message(pattern, &count, MIDEA_TOGGLE_SWING))) {
            host_log(host, "Midea pattern buffer is too small");
            return -1;
        }
    }

    writer.buffer = output;
    writer.capacity = capacity;
    writer.used = 0;
    if (!writer_appendf(&writer, "{\"frequency\":%u,\"pattern\":[",
                        MIDEA_CARRIER_HZ))
        goto output_too_small;
    for (i = 0; i < count; ++i) {
        duration_us += pattern[i];
        if (!writer_appendf(&writer, "%s%u", i ? "," : "", pattern[i]))
            goto output_too_small;
    }
    if (!writer_appendf(&writer, "],\"version\":%d", VERSION))
        goto output_too_small;
    if ((agent || coolix_state) && !state.swing) {
        static const char *const modes[] = {"auto", "cool", "dry", "fan", "heat"};
        if (!writer_appendf(&writer, ",\"state\":{\"power\":%s,\"temp\":%d,\"mode\":\"%s\",\"fan\":%d}",
                            state.power ? "true" : "false", state.temp_c < 17 ? 17 : state.temp_c,
                            modes[state.mode], state.fan))
            goto output_too_small;
    }
    if (!writer_appendf(&writer, "}"))
        goto output_too_small;

    snprintf(diagnostic, sizeof(diagnostic),
             "%s pattern encoded v%d frame=%012llX carrier=%uHz pulses=%u duration=%uus swing=%d",
             coolix ? "COOLIX 24-bit" : "Midea 48-bit", VERSION,
             (unsigned long long)message, MIDEA_CARRIER_HZ, count,
             duration_us, state.swing);
    host_log(host, diagnostic);
    return 0;

output_too_small:
    output[0] = '\0';
    host_log(host, "Midea output buffer is too small");
    return -1;
}

#ifdef MIDEA_STANDALONE
static void standalone_log(const char *message) {
    fprintf(stderr, "%s\n", message);
}

int main(void) {
    PhoneHost host = {PHONEHW_PLUGIN_ABI, standalone_log, NULL};
    char input[256];
    char output[8192];

    if (!fgets(input, sizeof(input), stdin))
        return 2;
    if (phonehw_call(&host, input, output, (unsigned)sizeof(output)))
        return 2;
    puts(output);
    return 0;
}
#endif
