#pragma once
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif

#define PHONEHW_PLUGIN_ABI 1
typedef struct {
    uint32_t abi;
    void (*log)(const char *message);
    uint64_t (*monotonic_ns)(void);
} PhoneHost;

/* One call per process. Return zero and a NUL-terminated UTF-8 result. */
int phonehw_call(const PhoneHost *host, const char *input, char *output, unsigned capacity);

/* Optional resident entry. PCM is borrowed only during the pcm callback
 * (mono, 16 kHz, signed int16). Empty output means no payload. */
int phonehw_session(const PhoneHost *host, const char *event, const char *input,
                    const int16_t *pcm, unsigned frames, char *output, unsigned capacity);

#ifdef __cplusplus
}
#endif
