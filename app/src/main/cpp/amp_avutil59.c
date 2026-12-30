#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <android/log.h>

#define LOG_TAG "AmpAvUtil59"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

/*
 * Minimal FFmpeg 7.x (libavutil major 59) ABI-compatible shim for NDI SDK 6.2.1.
 * Exact offsets verified against libndi.so (arm64-v8a):
 *   +0..+63   : uint8_t *data[8]
 *   +64..+95  : int linesize[8]
 *   +96..+103 : uint8_t **extended_data
 *   +104      : int width
 *   +108      : int height
 *   +112      : int nb_samples
 *   +116      : int format
 *   +120..135 : pict_type / aspect / padding
 *   +136      : int64_t pts
 *   +144      : int64_t pkt_dts
 *   +512      : internal owned buffer pointer (for safe cleanup)
 *   +520      : internal owned buffer capacity
 */
typedef struct AmpAVFrame {
    uint8_t *data[8];         /* 0..63 */
    int32_t  linesize[8];     /* 64..95 */
    uint8_t **extended_data;  /* 96..103 */
    int32_t  width;           /* 104 */
    int32_t  height;          /* 108 */
    int32_t  nb_samples;      /* 112 */
    int32_t  format;          /* 116 */
    int32_t  pict_type;       /* 120 */
    int32_t  sar_num;         /* 124 */
    int32_t  sar_den;         /* 128 */
    int32_t  _pad0;           /* 132 */
    int64_t  pts;             /* 136 */
    int64_t  pkt_dts;         /* 144 */
    uint8_t  _reserved[512 - 152];
    uint8_t *owned_buf;       /* 512 */
    size_t   owned_cap;       /* 520 */
    uint8_t  _tail[496];      /* total 1024 bytes */
} AmpAVFrame;

typedef struct AmpAVChannelLayout {
    int32_t  order;
    int32_t  nb_channels;
    uint64_t mask;
    void    *opaque;
} AmpAVChannelLayout;

__attribute__((visibility("default")))
AmpAVFrame *av_frame_alloc(void) {
    AmpAVFrame *f = (AmpAVFrame *)calloc(1, sizeof(AmpAVFrame));
    if (f) {
        f->extended_data = f->data;
        f->format = -1;
    }
    return f;
}

__attribute__((visibility("default")))
void av_frame_free(AmpAVFrame **frame) {
    if (!frame || !*frame) return;
    AmpAVFrame *f = *frame;
    if (f->owned_buf) {
        free(f->owned_buf);
        f->owned_buf = NULL;
        f->owned_cap = 0;
    }
    free(f);
    *frame = NULL;
}

__attribute__((visibility("default")))
void av_channel_layout_default(AmpAVChannelLayout *ch_layout, int nb_channels) {
    if (!ch_layout) return;
    memset(ch_layout, 0, sizeof(*ch_layout));
    ch_layout->order = 1; /* AV_CHANNEL_ORDER_NATIVE */
    ch_layout->nb_channels = nb_channels;
    if (nb_channels == 1) {
        ch_layout->mask = 0x4ULL; /* MONO */
    } else if (nb_channels == 2) {
        ch_layout->mask = 0x3ULL; /* STEREO */
    } else if (nb_channels > 0 && nb_channels < 64) {
        ch_layout->mask = (1ULL << nb_channels) - 1ULL;
    }
}
