#ifndef PHONEHW_H
#define PHONEHW_H
#include <stddef.h>
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif

typedef size_t (*phonehw_write_fn)(const void *, size_t, void *);
enum phonehw_pool { PHONEHW_SMALL, PHONEHW_VIDEO, PHONEHW_DMA };
struct phonehw_request {
    const char *method, *path, *token; /* NULL token uses environment or private token file */
    long timeout_ms;                   /* idle timeout, 0 selects 60 seconds */
    const void *body;
    size_t body_length;
    phonehw_write_fn write;
    void *user;
    int pool;
};
enum phonehw_kind { PHONEHW_BYTES = 1, PHONEHW_METADATA, PHONEHW_PACKET };
struct phonehw_buffer {
    const void *data;
    size_t size;
    int64_t timestamp_ns;
    int kind, fd; /* borrowed slot FD, never close. Only PHONEHW_DMA gives DMA-BUFs. */
};
typedef struct phonehw_session phonehw_session;

/* One reader per session. Open returns NULL on error. Next returns 1 for a loan,
 * 0 for end, >1 for a service error, -1 for a local error. Finish all CPU/GPU
 * access before release or close. A loan cannot outlive its session. */
phonehw_session *phonehw_open(const struct phonehw_request *, char *error, size_t size);
int phonehw_next(phonehw_session *, struct phonehw_buffer *, char *error, size_t size);
int phonehw_release(phonehw_session *);
void phonehw_close(phonehw_session *);
/* Copy/stream helper. Excludes metadata. Returns 0, a service error, or -1. */
int phonehw_request(const struct phonehw_request *, char *error, size_t size);

#ifdef __cplusplus
}
#endif
#endif
