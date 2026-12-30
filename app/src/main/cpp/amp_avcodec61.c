#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <errno.h>
#include <pthread.h>
#include <time.h>
#include <android/log.h>
#include <android/native_window.h>
#include <media/NdkMediaCodec.h>
#include <media/NdkMediaFormat.h>

#define LOG_TAG "AmpAvCodec61"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

#define AMP_AV_CODEC_ID_H264 27
#define AMP_AV_CODEC_ID_HEVC 173

#define AMP_AV_PIX_FMT_YUV420P 0
#define AMP_AV_PIX_FMT_NV12    23

#define AMP_AVERROR_EAGAIN (-11)
#define AMP_AVERROR_EINVAL (-22)
#define AMP_AVERROR_ENOMEM (-12)

typedef struct AmpAVCodec {
    int32_t     id;
    const char *name;
    const char *mime;
} AmpAVCodec;

static const AmpAVCodec g_codec_h264 = { AMP_AV_CODEC_ID_H264, "h264", "video/avc" };
static const AmpAVCodec g_codec_hevc = { AMP_AV_CODEC_ID_HEVC, "hevc", "video/hevc" };

/* Shared direct-to-Surface bridge controlled by amp_ndi_jni.c */
static pthread_mutex_t g_surface_mu = PTHREAD_MUTEX_INITIALIZER;
static ANativeWindow  *g_direct_window = NULL;
static volatile int32_t g_direct_abort = 0;
static int32_t         g_direct_active = 0;
static int32_t         g_direct_width = 0;
static int32_t         g_direct_height = 0;
static uint64_t        g_direct_frames = 0;

static int64_t mono_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000LL + (int64_t)(ts.tv_nsec / 1000000LL);
}

__attribute__((visibility("default")))
void amp_avcodec61_abort_direct(void) {
    g_direct_abort = 1;
}

__attribute__((visibility("default")))
void amp_avcodec61_set_direct_surface(ANativeWindow *win) {
    pthread_mutex_lock(&g_surface_mu);
    if (g_direct_window) {
        ANativeWindow_release(g_direct_window);
        g_direct_window = NULL;
    }
    if (win) {
        ANativeWindow_acquire(win);
        g_direct_window = win;
        g_direct_abort = 0;
    } else {
        g_direct_abort = 1;
    }
    g_direct_active = 0;
    g_direct_width = 0;
    g_direct_height = 0;
    g_direct_frames = 0;
    pthread_mutex_unlock(&g_surface_mu);
    LOGI("Direct surface %s", win ? "attached" : "cleared");
}

__attribute__((visibility("default")))
int32_t amp_avcodec61_get_direct_stats(int32_t *out_w, int32_t *out_h, uint64_t *out_frames) {
    pthread_mutex_lock(&g_surface_mu);
    int32_t active = g_direct_active;
    if (out_w) *out_w = g_direct_width;
    if (out_h) *out_h = g_direct_height;
    if (out_frames) *out_frames = g_direct_frames;
    pthread_mutex_unlock(&g_surface_mu);
    return active;
}

/* Must match amp_avutil59.c byte-for-byte */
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
    uint8_t  _tail[496];
} AmpAVFrame;

typedef struct AmpAVPacket {
    void    *buf;             /* 0 */
    int64_t  pts;             /* 8 */
    int64_t  dts;             /* 16 */
    uint8_t *data;            /* 24 */
    int32_t  size;            /* 32 */
    int32_t  stream_index;    /* 36 */
    int32_t  flags;           /* 40 */
    uint8_t  _tail[256 - 44];
} AmpAVPacket;

typedef struct AmpAVCodecParameters {
    int32_t  codec_type;      /* 0 */
    int32_t  codec_id;        /* 4 */
    uint32_t codec_tag;       /* 8 */
    uint32_t _pad0;           /* 12 */
    uint8_t *extradata;       /* 16 */
    int32_t  extradata_size;  /* 24 */
    int32_t  format;          /* 28 */
    int64_t  bit_rate;        /* 32 */
    int32_t  bits_per_coded_sample;
    int32_t  bits_per_raw_sample;
    int32_t  profile;
    int32_t  level;
    int32_t  width;           /* 56 */
    int32_t  height;          /* 60 */
    uint8_t  _tail[512 - 64];
} AmpAVCodecParameters;

typedef struct AmpDecoderPriv {
    const AmpAVCodec *codec;
    AMediaCodec      *mc;
    ANativeWindow    *bound_win;
    int32_t           direct_mode;
    int32_t           out_width;
    int32_t           out_height;
    int32_t           out_stride;
    int32_t           out_slice_height;
    int32_t           out_color_format;
    int32_t           crop_left;
    int32_t           crop_top;
    int32_t           crop_right;
    int32_t           crop_bottom;
    int32_t           has_crop;
    int32_t           csd_sent_size;
    uint32_t          csd_sent_hash;
    uint64_t          packets_in;
    uint64_t          frames_out;
    int32_t           got_keyframe;
    int64_t           open_ms;
    int64_t           first_idr_ms;
    int64_t           first_out_ms;
    int64_t           last_pts_us;
    uint64_t          dropped_pre_idr;
    int64_t           stat_start_ms;
    uint64_t          stat_in_prev;
    uint64_t          stat_out_prev;
} AmpDecoderPriv;

typedef struct AmpAVCodecContext {
    uint8_t        _pad_0[28];
    uint32_t       codec_tag;       /* 28 */
    uint8_t        _pad_32[32];
    uint64_t       flags_and_flags2;/* 64 */
    uint8_t       *extradata;       /* 72 */
    int32_t        extradata_size;  /* 80 */
    uint8_t        _pad_84[32];
    int32_t        width;           /* 116 */
    int32_t        height;          /* 120 */
    uint8_t        _pad_124[8];
    int32_t        coded_width;     /* 132 */
    int32_t        coded_height;    /* 136 */
    uint8_t        _pad_140[1024 - 140];
    AmpDecoderPriv priv;            /* 1024 */
    uint8_t        _tail[2048 - 1024 - sizeof(AmpDecoderPriv)];
} AmpAVCodecContext;

static uint32_t fnv1a_32(const uint8_t *data, int32_t len) {
    uint32_t h = 2166136261u;
    for (int32_t i = 0; i < len; i++) {
        h ^= data[i];
        h *= 16777619u;
    }
    return h;
}

static void update_output_format(AmpDecoderPriv *p) {
    AMediaFormat *fmt = AMediaCodec_getOutputFormat(p->mc);
    if (!fmt) return;
    int32_t v = 0;
    if (AMediaFormat_getInt32(fmt, AMEDIAFORMAT_KEY_WIDTH, &v) && v > 0) p->out_width = v;
    if (AMediaFormat_getInt32(fmt, AMEDIAFORMAT_KEY_HEIGHT, &v) && v > 0) p->out_height = v;
    if (AMediaFormat_getInt32(fmt, AMEDIAFORMAT_KEY_STRIDE, &v) && v > 0) p->out_stride = v;
    else if (p->out_stride <= 0) p->out_stride = p->out_width;
    if (AMediaFormat_getInt32(fmt, "slice-height", &v) && v > 0) p->out_slice_height = v;
    else if (p->out_slice_height <= 0) p->out_slice_height = p->out_height;
    if (AMediaFormat_getInt32(fmt, AMEDIAFORMAT_KEY_COLOR_FORMAT, &v)) p->out_color_format = v;

    int32_t cl = 0, ct = 0, cr = 0, cb = 0;
    if (AMediaFormat_getInt32(fmt, "crop-left", &cl) &&
        AMediaFormat_getInt32(fmt, "crop-top", &ct) &&
        AMediaFormat_getInt32(fmt, "crop-right", &cr) &&
        AMediaFormat_getInt32(fmt, "crop-bottom", &cb) &&
        cr >= cl && cb >= ct) {
        p->crop_left = cl;
        p->crop_top = ct;
        p->crop_right = cr;
        p->crop_bottom = cb;
        p->has_crop = 1;
    } else {
        p->has_crop = 0;
    }
    int32_t dispW = p->has_crop ? (p->crop_right - p->crop_left + 1) : p->out_width;
    int32_t dispH = p->has_crop ? (p->crop_bottom - p->crop_top + 1) : p->out_height;
    if (p->direct_mode) {
        pthread_mutex_lock(&g_surface_mu);
        g_direct_width = dispW;
        g_direct_height = dispH;
        pthread_mutex_unlock(&g_surface_mu);
    }
    LOGI("output format changed: %dx%d (disp %dx%d) stride=%d sliceH=%d colorFmt=%d direct=%d",
         p->out_width, p->out_height, dispW, dispH, p->out_stride, p->out_slice_height,
         p->out_color_format, p->direct_mode);
    AMediaFormat_delete(fmt);
}

static void maybe_log_stats(AmpDecoderPriv *p) {
    int64_t now = mono_ms();
    if (p->stat_start_ms == 0) {
        p->stat_start_ms = now;
        p->stat_in_prev = p->packets_in;
        p->stat_out_prev = p->frames_out;
        return;
    }
    int64_t dt = now - p->stat_start_ms;
    if (dt >= 2000) {
        uint64_t din = p->packets_in - p->stat_in_prev;
        uint64_t dout = p->frames_out - p->stat_out_prev;
        double fps = (double)dout * 1000.0 / (double)dt;
        LOGI("NDI|HX %s %dx%d: in=%llu out=%llu fps=%.1f",
             p->direct_mode ? "HW-DIRECT" : "HW-COPY",
             p->out_width, p->out_height,
             (unsigned long long)din, (unsigned long long)dout, fps);
        p->stat_start_ms = now;
        p->stat_in_prev = p->packets_in;
        p->stat_out_prev = p->frames_out;
    }
}

/* Drain all ready output frames directly to ANativeWindow (zero-copy!) */
static int drain_direct_outputs(AmpDecoderPriv *p, int64_t first_timeout_us) {
    int rendered = 0;
    for (int i = 0; i < 8; i++) {
        if (g_direct_abort) break;
        AMediaCodecBufferInfo info;
        memset(&info, 0, sizeof(info));
        ssize_t outIdx = AMediaCodec_dequeueOutputBuffer(p->mc, &info, i == 0 ? first_timeout_us : 0);
        if (outIdx == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED) {
            update_output_format(p);
            continue;
        }
        if (outIdx == AMEDIACODEC_INFO_OUTPUT_BUFFERS_CHANGED) {
            continue;
        }
        if (outIdx < 0) {
            break;
        }
        p->frames_out++;
        if (p->first_out_ms == 0) {
            p->first_out_ms = mono_ms();
            LOGI("NDI|HX first decoded frame ready: %dx%d (+%lldms from open, +%lldms from IDR, in=%llu)",
                 p->out_width, p->out_height,
                 (long long)(p->first_out_ms - p->open_ms),
                 (long long)(p->first_idr_ms > 0 ? (p->first_out_ms - p->first_idr_ms) : 0),
                 (unsigned long long)p->packets_in);
        }
        AMediaCodec_releaseOutputBuffer(p->mc, (size_t)outIdx, true);
        rendered++;
        pthread_mutex_lock(&g_surface_mu);
        g_direct_frames++;
        if (g_direct_width <= 0) g_direct_width = p->out_width;
        if (g_direct_height <= 0) g_direct_height = p->out_height;
        pthread_mutex_unlock(&g_surface_mu);
    }
    maybe_log_stats(p);
    return rendered;
}

__attribute__((visibility("default")))
const AmpAVCodec *avcodec_find_decoder(int32_t id) {
    if (id == AMP_AV_CODEC_ID_H264) return &g_codec_h264;
    if (id == AMP_AV_CODEC_ID_HEVC) return &g_codec_hevc;
    return NULL;
}

__attribute__((visibility("default")))
const AmpAVCodec *avcodec_find_decoder_by_name(const char *name) {
    if (!name) return NULL;
    if (strstr(name, "h264") || strstr(name, "avc")) return &g_codec_h264;
    if (strstr(name, "hevc") || strstr(name, "h265")) return &g_codec_hevc;
    return NULL;
}

__attribute__((visibility("default")))
AmpAVCodecContext *avcodec_alloc_context3(const AmpAVCodec *codec) {
    AmpAVCodecContext *ctx = (AmpAVCodecContext *)calloc(1, sizeof(AmpAVCodecContext));
    if (ctx) {
        ctx->priv.codec = codec;
    }
    return ctx;
}

__attribute__((visibility("default")))
void avcodec_free_context(AmpAVCodecContext **avctx) {
    if (!avctx || !*avctx) return;
    AmpAVCodecContext *ctx = *avctx;
    if (ctx->priv.mc) {
        AMediaCodec_stop(ctx->priv.mc);
        AMediaCodec_delete(ctx->priv.mc);
        ctx->priv.mc = NULL;
    }
    if (ctx->priv.direct_mode) {
        pthread_mutex_lock(&g_surface_mu);
        g_direct_active = 0;
        pthread_mutex_unlock(&g_surface_mu);
        ctx->priv.direct_mode = 0;
    }
    if (ctx->priv.bound_win) {
        ANativeWindow_release(ctx->priv.bound_win);
        ctx->priv.bound_win = NULL;
    }
    if (ctx->extradata) {
        free(ctx->extradata);
        ctx->extradata = NULL;
        ctx->extradata_size = 0;
    }
    free(ctx);
    *avctx = NULL;
}

static int is_annexb(const uint8_t *d, int32_t sz);
static void log_hex_prefix(const char *label, const uint8_t *d, int32_t sz);

__attribute__((visibility("default")))
int32_t avcodec_open2(AmpAVCodecContext *avctx, const AmpAVCodec *codec, void **options) {
    (void)options;
    if (!avctx) return AMP_AVERROR_EINVAL;
    if (!codec) codec = avctx->priv.codec;
    if (!codec || !codec->mime) return AMP_AVERROR_EINVAL;
    avctx->priv.codec = codec;

    if (avctx->priv.mc) {
        AMediaCodec_stop(avctx->priv.mc);
        AMediaCodec_delete(avctx->priv.mc);
        avctx->priv.mc = NULL;
    }
    if (avctx->priv.bound_win) {
        ANativeWindow_release(avctx->priv.bound_win);
        avctx->priv.bound_win = NULL;
    }

    int32_t w = avctx->width > 0 ? avctx->width : (avctx->coded_width > 0 ? avctx->coded_width : 1920);
    int32_t h = avctx->height > 0 ? avctx->height : (avctx->coded_height > 0 ? avctx->coded_height : 1080);

    ANativeWindow *directWin = NULL;
    pthread_mutex_lock(&g_surface_mu);
    if (g_direct_window) {
        ANativeWindow_acquire(g_direct_window);
        directWin = g_direct_window;
    }
    pthread_mutex_unlock(&g_surface_mu);

    AMediaCodec *mc = AMediaCodec_createDecoderByType(codec->mime);
    if (!mc) {
        if (directWin) ANativeWindow_release(directWin);
        LOGE("AMediaCodec_createDecoderByType(%s) failed", codec->mime);
        return AMP_AVERROR_EINVAL;
    }

    AMediaFormat *fmt = AMediaFormat_new();
    AMediaFormat_setString(fmt, AMEDIAFORMAT_KEY_MIME, codec->mime);
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_WIDTH, w);
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_HEIGHT, h);
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_MAX_INPUT_SIZE, 2 * 1024 * 1024);
    AMediaFormat_setInt32(fmt, "low-latency", 1);
    AMediaFormat_setInt32(fmt, "priority", 0);
    AMediaFormat_setInt32(fmt, "vendor.rtc-ext-dec-low-latency.enable", 1);
    if (!directWin) {
        AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_COLOR_FORMAT, 21);
    }
    if (avctx->extradata && avctx->extradata_size > 0) {
        log_hex_prefix("avcodec_open2 extradata", avctx->extradata, avctx->extradata_size);
        if (is_annexb(avctx->extradata, avctx->extradata_size)) {
            AMediaFormat_setBuffer(fmt, "csd-0", avctx->extradata, (size_t)avctx->extradata_size);
            avctx->priv.csd_sent_size = avctx->extradata_size;
            avctx->priv.csd_sent_hash = fnv1a_32(avctx->extradata, avctx->extradata_size);
        } else {
            LOGW("Skipping non-AnnexB extradata (%dB) for csd-0", avctx->extradata_size);
        }
    }

    media_status_t st = AMediaCodec_configure(mc, fmt, directWin, NULL, 0);
    if (st != AMEDIA_OK && directWin != NULL) {
        LOGW("Direct Surface configure failed (%d), retrying without low-latency", (int)st);
        AMediaFormat_delete(fmt);
        fmt = AMediaFormat_new();
        AMediaFormat_setString(fmt, AMEDIAFORMAT_KEY_MIME, codec->mime);
        AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_WIDTH, w);
        AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_HEIGHT, h);
        if (avctx->extradata && avctx->extradata_size > 0) {
            AMediaFormat_setBuffer(fmt, "csd-0", avctx->extradata, (size_t)avctx->extradata_size);
        }
        st = AMediaCodec_configure(mc, fmt, directWin, NULL, 0);
    }
    if (st != AMEDIA_OK && directWin != NULL) {
        LOGW("Direct Surface configure failed (%d), falling back to ByteBuffer mode", (int)st);
        ANativeWindow_release(directWin);
        directWin = NULL;
        st = AMediaCodec_configure(mc, fmt, NULL, NULL, 0);
    }
    AMediaFormat_delete(fmt);

    if (st != AMEDIA_OK) {
        LOGE("AMediaCodec_configure(%s %dx%d) failed: %d", codec->mime, w, h, (int)st);
        if (directWin) ANativeWindow_release(directWin);
        AMediaCodec_delete(mc);
        return AMP_AVERROR_EINVAL;
    }

    st = AMediaCodec_start(mc);
    if (st != AMEDIA_OK) {
        LOGE("AMediaCodec_start(%s) failed: %d", codec->mime, (int)st);
        if (directWin) ANativeWindow_release(directWin);
        AMediaCodec_delete(mc);
        return AMP_AVERROR_EINVAL;
    }

    avctx->priv.mc = mc;
    avctx->priv.bound_win = directWin;
    avctx->priv.direct_mode = (directWin != NULL) ? 1 : 0;
    avctx->priv.got_keyframe = 0;
    avctx->priv.open_ms = mono_ms();
    avctx->priv.first_idr_ms = 0;
    avctx->priv.first_out_ms = 0;
    avctx->priv.last_pts_us = 0;
    avctx->priv.dropped_pre_idr = 0;
    avctx->priv.out_width = w;
    avctx->priv.out_height = h;
    avctx->priv.out_stride = w;
    avctx->priv.out_slice_height = h;
    avctx->priv.out_color_format = 21;

    if (avctx->priv.direct_mode) {
        pthread_mutex_lock(&g_surface_mu);
        g_direct_active = 1;
        g_direct_width = w;
        g_direct_height = h;
        pthread_mutex_unlock(&g_surface_mu);
    }

    LOGI("Opened HW decoder %s %dx%d mode=%s extradata=%d",
         codec->mime, w, h, avctx->priv.direct_mode ? "ZERO-COPY-SURFACE" : "BYTEBUFFER",
         avctx->extradata_size);
    return 0;
}

__attribute__((visibility("default")))
AmpAVCodecParameters *avcodec_parameters_alloc(void) {
    return (AmpAVCodecParameters *)calloc(1, sizeof(AmpAVCodecParameters));
}

__attribute__((visibility("default")))
void avcodec_parameters_free(AmpAVCodecParameters **par) {
    if (!par || !*par) return;
    if ((*par)->extradata) free((*par)->extradata);
    free(*par);
    *par = NULL;
}

__attribute__((visibility("default")))
int32_t avcodec_parameters_to_context(AmpAVCodecContext *codec, const AmpAVCodecParameters *par) {
    if (!codec || !par) return AMP_AVERROR_EINVAL;
    codec->codec_tag = par->codec_tag;
    if (par->width > 0) codec->width = par->width;
    if (par->height > 0) codec->height = par->height;
    if (par->extradata && par->extradata_size > 0) {
        uint8_t *copy = (uint8_t *)realloc(codec->extradata, (size_t)par->extradata_size);
        if (!copy) return AMP_AVERROR_ENOMEM;
        memcpy(copy, par->extradata, (size_t)par->extradata_size);
        codec->extradata = copy;
        codec->extradata_size = par->extradata_size;
    }
    return 0;
}

__attribute__((visibility("default")))
AmpAVPacket *av_packet_alloc(void) {
    return (AmpAVPacket *)calloc(1, sizeof(AmpAVPacket));
}

__attribute__((visibility("default")))
void av_packet_free(AmpAVPacket **pkt) {
    if (!pkt || !*pkt) return;
    free(*pkt);
    *pkt = NULL;
}

static uint64_t next_monotonic_pts_us(AmpDecoderPriv *p, int64_t pts) {
    int64_t next = (pts > 0 && pts < 1000000000000000LL) ? pts : 0;
    if (next <= p->last_pts_us) {
        next = p->last_pts_us + 16667LL;
    }
    p->last_pts_us = next;
    return (uint64_t)next;
}

static int32_t queue_buffer_to_mc(AmpDecoderPriv *p, const uint8_t *data, int32_t size, int64_t pts, uint32_t flags) {
    ssize_t idx = -1;
    for (int attempt = 0; attempt < 40; attempt++) {
        if (g_direct_abort) return 0;
        if (p->direct_mode) drain_direct_outputs(p, 0);
        idx = AMediaCodec_dequeueInputBuffer(p->mc, 5000);
        if (idx >= 0) break;
    }
    if (idx < 0) {
        LOGW("AMediaCodec_dequeueInputBuffer timed out after 200ms (in=%llu out=%llu)",
             (unsigned long long)p->packets_in, (unsigned long long)p->frames_out);
        return AMP_AVERROR_EAGAIN;
    }
    size_t cap = 0;
    uint8_t *inBuf = AMediaCodec_getInputBuffer(p->mc, (size_t)idx, &cap);
    if (!inBuf || (size_t)size > cap) {
        AMediaCodec_queueInputBuffer(p->mc, (size_t)idx, 0, 0, 0, 0);
        LOGE("Input buffer too small: need=%d cap=%zu", size, cap);
        return AMP_AVERROR_ENOMEM;
    }
    memcpy(inBuf, data, (size_t)size);
    uint64_t ptsUs = (flags & AMEDIACODEC_BUFFER_FLAG_CODEC_CONFIG) ? 0ULL : next_monotonic_pts_us(p, pts);
    media_status_t st = AMediaCodec_queueInputBuffer(p->mc, (size_t)idx, 0, (size_t)size, ptsUs, flags);
    if (st != AMEDIA_OK) {
        LOGE("AMediaCodec_queueInputBuffer failed: %d", (int)st);
        return AMP_AVERROR_EINVAL;
    }
    return 0;
}

static int is_annexb(const uint8_t *d, int32_t sz) {
    if (!d || sz < 4) return 0;
    return (d[0] == 0 && d[1] == 0 && (d[2] == 1 || (d[2] == 0 && d[3] == 1)));
}

static void log_hex_prefix(const char *label, const uint8_t *d, int32_t sz) {
    if (!d || sz <= 0) {
        LOGI("%s: <empty>", label);
        return;
    }
    int n = sz < 20 ? sz : 20;
    char buf[96];
    int pos = 0;
    for (int i = 0; i < n && pos + 4 < (int)sizeof(buf); i++) {
        pos += snprintf(buf + pos, sizeof(buf) - (size_t)pos, "%02x ", d[i]);
    }
    LOGI("%s (%dB): %s", label, sz, buf);
}

static int packet_has_sps(const AmpAVCodec *codec, const uint8_t *d, int32_t sz) {
    if (!d || sz < 5) return 0;
    int32_t limit = sz < 512 ? sz : 512;
    for (int32_t i = 0; i + 4 < limit; i++) {
        int32_t nal_off = -1;
        if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1) nal_off = i + 3;
        else if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 0 && d[i + 3] == 1) nal_off = i + 4;
        if (nal_off > 0 && nal_off < sz) {
            uint8_t b = d[nal_off];
            if (codec && codec->id == AMP_AV_CODEC_ID_HEVC) {
                int nt = (b >> 1) & 0x3F;
                if (nt == 32 || nt == 33) return 1; /* VPS / SPS */
            } else {
                int nt = b & 0x1F;
                if (nt == 7) return 1; /* H.264 SPS */
            }
            i = nal_off;
        }
    }
    return 0;
}

static int is_idr_packet(const AmpAVCodec *codec, const AmpAVPacket *pkt, int allow_cra) {
    if (!pkt || !pkt->data || pkt->size <= 0) return 0;
    const uint8_t *d = pkt->data;
    int32_t limit = pkt->size < 8192 ? pkt->size : 8192;
    for (int32_t i = 0; i + 4 < limit; i++) {
        int32_t nal_off = -1;
        if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1) {
            nal_off = i + 3;
        } else if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 0 && d[i + 3] == 1) {
            nal_off = i + 4;
        }
        if (nal_off > 0 && nal_off < pkt->size) {
            uint8_t b = d[nal_off];
            if (codec && codec->id == AMP_AV_CODEC_ID_HEVC) {
                int nal_type = (b >> 1) & 0x3F;
                if (nal_type == 19 || nal_type == 20) return nal_type; /* Strict IDR_W_RADL / IDR_N_LP */
                if (allow_cra && nal_type >= 16 && nal_type <= 21) return nal_type;
            } else {
                int nal_type = b & 0x1F;
                if (nal_type == 5) return nal_type; /* H.264 IDR */
            }
            i = nal_off;
        }
    }
    return 0;
}

static int32_t queue_idr_with_csd(AmpAVCodecContext *avctx, const AmpAVPacket *avpkt) {
    AmpDecoderPriv *p = &avctx->priv;
    const uint8_t *csd = avctx->extradata;
    int32_t csd_sz = avctx->extradata_size;
    if (!csd || csd_sz <= 0) {
        return queue_buffer_to_mc(p, avpkt->data, avpkt->size, avpkt->pts, 0);
    }
    int32_t total = csd_sz + avpkt->size;
    ssize_t idx = -1;
    for (int attempt = 0; attempt < 40; attempt++) {
        if (g_direct_abort) return 0;
        if (p->direct_mode) drain_direct_outputs(p, 0);
        idx = AMediaCodec_dequeueInputBuffer(p->mc, 5000);
        if (idx >= 0) break;
    }
    if (idx < 0) return AMP_AVERROR_EAGAIN;
    size_t cap = 0;
    uint8_t *inBuf = AMediaCodec_getInputBuffer(p->mc, (size_t)idx, &cap);
    if (!inBuf || (size_t)total > cap) {
        AMediaCodec_queueInputBuffer(p->mc, (size_t)idx, 0, 0, 0, 0);
        return queue_buffer_to_mc(p, avpkt->data, avpkt->size, avpkt->pts, 0);
    }
    memcpy(inBuf, csd, (size_t)csd_sz);
    memcpy(inBuf + csd_sz, avpkt->data, (size_t)avpkt->size);
    uint64_t ptsUs = next_monotonic_pts_us(p, avpkt->pts);
    media_status_t st = AMediaCodec_queueInputBuffer(p->mc, (size_t)idx, 0, (size_t)total, ptsUs, 0);
    if (st != AMEDIA_OK) {
        LOGE("AMediaCodec_queueInputBuffer(CSD+IDR) failed: %d", (int)st);
        return AMP_AVERROR_EINVAL;
    }
    p->csd_sent_size = csd_sz;
    p->csd_sent_hash = fnv1a_32(csd, csd_sz);
    return 0;
}

__attribute__((visibility("default")))
int32_t avcodec_send_packet(AmpAVCodecContext *avctx, const AmpAVPacket *avpkt) {
    if (!avctx || !avctx->priv.mc) return AMP_AVERROR_EINVAL;
    if (g_direct_abort) return 0;
    if (!avpkt || !avpkt->data || avpkt->size <= 0) return 0;

    if (!avctx->priv.got_keyframe) {
        if (avctx->priv.dropped_pre_idr == 0) {
            log_hex_prefix("first rx packet", avpkt->data, avpkt->size);
        }
        int idr_nal = is_idr_packet(avctx->priv.codec, avpkt, avctx->priv.dropped_pre_idr >= 90);
        if (!idr_nal) {
            avctx->priv.dropped_pre_idr++;
            return 0;
        }
        avctx->priv.got_keyframe = 1;
        avctx->priv.first_idr_ms = mono_ms();
        int has_sps = packet_has_sps(avctx->priv.codec, avpkt->data, avpkt->size);
        int csd_ok = !has_sps && is_annexb(avctx->extradata, avctx->extradata_size);
        LOGI("First IDR NAL=%d received (dropped=%llu, has_sps=%d, prepend_csd=%d)",
             idr_nal, (unsigned long long)avctx->priv.dropped_pre_idr, has_sps, csd_ok);
        int32_t rc = csd_ok ? queue_idr_with_csd(avctx, avpkt)
                            : queue_buffer_to_mc(&avctx->priv, avpkt->data, avpkt->size, avpkt->pts, 0);
        if (rc == 0) {
            avctx->priv.packets_in++;
            if (avctx->priv.direct_mode) {
                drain_direct_outputs(&avctx->priv, 0);
            }
        }
        return rc;
    }

    if (avctx->extradata && avctx->extradata_size > 0 && is_annexb(avctx->extradata, avctx->extradata_size)) {
        uint32_t h = fnv1a_32(avctx->extradata, avctx->extradata_size);
        if (avctx->extradata_size != avctx->priv.csd_sent_size || h != avctx->priv.csd_sent_hash) {
            int32_t rc = queue_buffer_to_mc(
                &avctx->priv, avctx->extradata, avctx->extradata_size, 0,
                AMEDIACODEC_BUFFER_FLAG_CODEC_CONFIG);
            if (rc == 0) {
                avctx->priv.csd_sent_size = avctx->extradata_size;
                avctx->priv.csd_sent_hash = h;
                LOGI("Pushed updated CSD (%d bytes)", avctx->extradata_size);
            }
        }
    }

    int32_t rc = queue_buffer_to_mc(&avctx->priv, avpkt->data, avpkt->size, avpkt->pts, 0);
    if (rc == 0) {
        avctx->priv.packets_in++;
        if (avctx->priv.direct_mode) {
            /* Immediately render any ready HW output buffers to Surface */
            drain_direct_outputs(&avctx->priv, 0);
        }
    }
    return rc;
}

__attribute__((visibility("default")))
int32_t avcodec_receive_frame(AmpAVCodecContext *avctx, AmpAVFrame *frame) {
    if (!avctx || !avctx->priv.mc || !frame) return AMP_AVERROR_EINVAL;
    AmpDecoderPriv *p = &avctx->priv;

    if (p->direct_mode) {
        if (g_direct_abort) return AMP_AVERROR_EAGAIN;
        /* Drain any newly completed HW frames directly to Surface and skip libndi CPU conversion */
        drain_direct_outputs(p, 1000);
        return AMP_AVERROR_EAGAIN;
    }

    for (int tries = 0; tries < 2; tries++) {
        AMediaCodecBufferInfo info;
        memset(&info, 0, sizeof(info));
        ssize_t outIdx = AMediaCodec_dequeueOutputBuffer(p->mc, &info, tries == 0 ? 1000 : 0);
        if (outIdx == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED) {
            update_output_format(p);
            continue;
        }
        if (outIdx == AMEDIACODEC_INFO_OUTPUT_BUFFERS_CHANGED) {
            continue;
        }
        if (outIdx < 0) {
            return AMP_AVERROR_EAGAIN;
        }

        size_t bufCap = 0;
        uint8_t *outBuf = AMediaCodec_getOutputBuffer(p->mc, (size_t)outIdx, &bufCap);
        if (!outBuf || info.size <= 0 || (size_t)(info.offset + info.size) > bufCap) {
            AMediaCodec_releaseOutputBuffer(p->mc, (size_t)outIdx, false);
            continue;
        }

        size_t needed = (size_t)info.size;
        if (frame->owned_cap < needed) {
            uint8_t *newBuf = (uint8_t *)realloc(frame->owned_buf, needed);
            if (!newBuf) {
                AMediaCodec_releaseOutputBuffer(p->mc, (size_t)outIdx, false);
                return AMP_AVERROR_ENOMEM;
            }
            frame->owned_buf = newBuf;
            frame->owned_cap = needed;
        }
        memcpy(frame->owned_buf, outBuf + info.offset, needed);
        AMediaCodec_releaseOutputBuffer(p->mc, (size_t)outIdx, false);

        int32_t stride = p->out_stride > 0 ? p->out_stride : p->out_width;
        int32_t sliceH = p->out_slice_height > 0 ? p->out_slice_height : p->out_height;
        int32_t dispW = p->has_crop ? (p->crop_right - p->crop_left + 1) : p->out_width;
        int32_t dispH = p->has_crop ? (p->crop_bottom - p->crop_top + 1) : p->out_height;
        int32_t cl = p->has_crop ? p->crop_left : 0;
        int32_t ct = p->has_crop ? p->crop_top : 0;

        if (dispW <= 0 || dispH <= 0 || stride <= 0 || sliceH <= 0) {
            return AMP_AVERROR_EAGAIN;
        }

        size_t yPlaneBytes = (size_t)stride * (size_t)sliceH;
        if (yPlaneBytes >= needed) {
            sliceH = dispH;
            yPlaneBytes = (size_t)stride * (size_t)sliceH;
            if (yPlaneBytes >= needed) {
                return AMP_AVERROR_EAGAIN;
            }
        }

        memset(frame->data, 0, sizeof(frame->data));
        memset(frame->linesize, 0, sizeof(frame->linesize));
        frame->extended_data = frame->data;
        frame->width = dispW;
        frame->height = dispH;
        frame->pts = info.presentationTimeUs;
        frame->pkt_dts = info.presentationTimeUs;

        if (p->out_color_format == 19) {
            int32_t uvStride = stride / 2;
            size_t uPlaneBytes = (size_t)uvStride * (size_t)(sliceH / 2);
            frame->format = AMP_AV_PIX_FMT_YUV420P;
            frame->data[0] = frame->owned_buf + (size_t)ct * (size_t)stride + (size_t)cl;
            frame->data[1] = frame->owned_buf + yPlaneBytes + (size_t)(ct / 2) * (size_t)uvStride + (size_t)(cl / 2);
            frame->data[2] = frame->owned_buf + yPlaneBytes + uPlaneBytes + (size_t)(ct / 2) * (size_t)uvStride + (size_t)(cl / 2);
            frame->linesize[0] = stride;
            frame->linesize[1] = uvStride;
            frame->linesize[2] = uvStride;
        } else {
            frame->format = AMP_AV_PIX_FMT_NV12;
            frame->data[0] = frame->owned_buf + (size_t)ct * (size_t)stride + (size_t)cl;
            frame->data[1] = frame->owned_buf + yPlaneBytes + (size_t)(ct / 2) * (size_t)stride + (size_t)(cl & ~1);
            frame->linesize[0] = stride;
            frame->linesize[1] = stride;
        }

        p->frames_out++;
        maybe_log_stats(p);
        return 0;
    }

    return AMP_AVERROR_EAGAIN;
}
