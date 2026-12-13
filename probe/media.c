#include "phonehw.h"
#include <jni.h>
#include <stdio.h>
#include <string.h>

JNIEXPORT jstring JNICALL Java_io_github_localsensorbridge_Probe_media(JNIEnv *env, jclass cls,
                                                                       jstring token) {
    (void)cls;
    const char *key = (*env)->GetStringUTFChars(env, token, NULL);
    char error[512] = "No data", report[256] = "";
    int counts[2] = {0};
    for (int video = 0; video < 2; ++video) {
        struct phonehw_request r = {
            .token = key,
            .method = "POST",
            .timeout_ms = 10000,
            .pool = video,
            .path = video ? "/v1/camera/frames?width=640&height=480&seconds=2&fps=15"
                          : "/v1/microphone/blocks?seconds=1&rate=16000&channels=1&block_ms=20"};
        phonehw_session *s = phonehw_open(&r, error, sizeof(error));
        if (!s)
            break;
        struct phonehw_buffer b;
        int rc, meta = 0;
        int64_t last = 0;
        while ((rc = phonehw_next(s, &b, error, sizeof(error))) == 1) {
            if (b.kind == PHONEHW_METADATA && !meta) {
                meta = memmem(b.data, b.size, video ? "i420" : "s16le", video ? 4 : 5) != NULL;
                if (!meta)
                    break;
            } else if (meta && b.kind == PHONEHW_PACKET && b.size == (video ? 460800 : 640) &&
                       b.timestamp_ns > last) {
                ++counts[video];
                last = b.timestamp_ns;
            } else {
                snprintf(error, sizeof(error), "bad record %d size %zu timestamp %lld prev %lld", b.kind,
                         b.size, (long long)b.timestamp_ns, (long long)last);
                break;
            }
            if (phonehw_release(s))
                break;
        }
        phonehw_close(s);
        if (rc != 0 || counts[video] < (video ? 2 : 50))
            break;
        if (video)
            snprintf(report, sizeof(report), "PASS AudioRecord %d blocks Camera2 %d frames", counts[0],
                     counts[1]);
    }
    (*env)->ReleaseStringUTFChars(env, token, key);
    if (!*report)
        snprintf(report, sizeof(report), "FAIL audio=%d video=%d %.180s", counts[0], counts[1], error);
    return (*env)->NewStringUTF(env, report);
}
