#include <jni.h>
#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <dlfcn.h>

#define LOG_TAG "AmpNdiJni"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

// NDI v5 C ABI definitions (arm64-v8a LP64)
typedef struct {
    const char* p_ndi_name;
    const char* p_url_address;
} NDIlib_source_t;

typedef struct {
    bool show_local_sources;
    const char* p_groups;
    const char* p_extra_ips;
} NDIlib_find_create_t;

typedef struct {
    NDIlib_source_t source_to_connect_to;
    int32_t color_format;       // 2 = NDIlib_recv_color_format_RGBX_RGBA
    int32_t bandwidth;          // 100 = NDIlib_recv_bandwidth_highest
    bool allow_video_fields;
    const char* p_ndi_recv_name;
} NDIlib_recv_create_v3_t;

typedef struct {
    int32_t xres, yres;
    uint32_t FourCC;
    int32_t frame_rate_N, frame_rate_D;
    float picture_aspect_ratio;
    int32_t frame_format_type;
    int64_t timecode;
    uint8_t* p_data;
    int32_t line_stride_in_bytes;
    const char* p_metadata;
    int64_t timestamp;
} NDIlib_video_frame_v2_t;

typedef struct {
    int32_t length;
    int64_t timecode;
    char* p_data;
} NDIlib_metadata_frame_t;

typedef struct {
    bool on_program;
    bool on_preview;
} NDIlib_tally_t;

// External symbols in libndi.so
extern bool NDIlib_initialize(void);
extern const char* NDIlib_version(void);
extern void* NDIlib_find_create_v2(const NDIlib_find_create_t* p_create_settings);
extern void NDIlib_find_destroy(void* p_instance);
extern bool NDIlib_find_wait_for_sources(void* p_instance, uint32_t timeout_in_ms);
extern const NDIlib_source_t* NDIlib_find_get_current_sources(void* p_instance, uint32_t* p_no_sources);
extern void* NDIlib_recv_create_v3(const NDIlib_recv_create_v3_t* p_create_settings);
extern void NDIlib_recv_destroy(void* p_instance);
extern int32_t NDIlib_recv_capture_v2(void* p_instance, NDIlib_video_frame_v2_t* p_video_data,
                                      void* p_audio_data, NDIlib_metadata_frame_t* p_metadata, uint32_t timeout_in_ms);
extern void NDIlib_recv_free_video_v2(void* p_instance, const NDIlib_video_frame_v2_t* p_video_data);
extern void NDIlib_recv_free_metadata(void* p_instance, const NDIlib_metadata_frame_t* p_metadata);
extern bool NDIlib_recv_send_metadata(void* p_instance, const NDIlib_metadata_frame_t* p_metadata);
extern bool NDIlib_recv_set_tally(void* p_instance, const NDIlib_tally_t* p_tally);
extern int32_t NDIlib_recv_get_no_connections(void* p_instance);

static bool g_ndi_inited = false;
static void* g_finder = NULL;

static void ensure_ndi_tcp_config(void) {
    char pkg[128] = {0};
    FILE* cmd = fopen("/proc/self/cmdline", "r");
    if (cmd) {
        size_t n = fread(pkg, 1, sizeof(pkg) - 1, cmd);
        fclose(cmd);
        pkg[n] = '\0';
        char* colon = strchr(pkg, ':');
        if (colon) *colon = '\0';
    }
    if (!pkg[0]) return;
    char dir[256];
    char path[320];
    snprintf(dir, sizeof(dir), "/data/user/0/%s/files", pkg);
    snprintf(path, sizeof(path), "%s/ndi-config.v1.json", dir);
    FILE* f = fopen(path, "w");
    if (f) {
        fputs("{\"ndi\":{\"tcp\":{\"recv\":{\"enable\":false}},"
              "\"rudp\":{\"recv\":{\"enable\":false}},"
              "\"unicast\":{\"recv\":{\"enable\":false}},"
              "\"multicast\":{\"recv\":{\"enable\":false}}}}\n", f);
        fclose(f);
        setenv("NDI_CONFIG_DIR", dir, 1);
        LOGI("Configured direct TCP NDI receive via %s", path);
    }
}

static bool ensure_ndi(void) {
    if (!g_ndi_inited) {
        ensure_ndi_tcp_config();
        g_ndi_inited = NDIlib_initialize();
        if (g_ndi_inited) {
            LOGI("NDI initialized: %s", NDIlib_version());
            if (!g_finder) {
                NDIlib_find_create_t cfg;
                memset(&cfg, 0, sizeof(cfg));
                cfg.show_local_sources = true;
                g_finder = NDIlib_find_create_v2(&cfg);
            }
        } else {
            LOGW("NDIlib_initialize failed");
        }
    }
    return g_ndi_inited;
}

typedef void (*fn_set_direct_surface_t)(ANativeWindow* win);
typedef void (*fn_abort_direct_t)(void);
typedef int32_t (*fn_get_direct_stats_t)(int32_t* out_w, int32_t* out_h, uint64_t* out_frames);

static fn_set_direct_surface_t g_fn_set_direct_surface = NULL;
static fn_abort_direct_t       g_fn_abort_direct = NULL;
static fn_get_direct_stats_t   g_fn_get_direct_stats = NULL;
static bool g_hx_bridge_resolved = false;

static void resolve_hx_bridge(void) {
    if (g_hx_bridge_resolved) return;
    g_hx_bridge_resolved = true;
    void* h = dlopen("libavcodec-ndi.so.61", RTLD_LAZY | RTLD_NOLOAD);
    if (!h) h = dlopen("libamp_avcodec61.so", RTLD_LAZY | RTLD_NOLOAD);
    if (!h) h = dlopen("libamp_avcodec61.so", RTLD_LAZY);
    if (h) {
        g_fn_set_direct_surface = (fn_set_direct_surface_t)dlsym(h, "amp_avcodec61_set_direct_surface");
        g_fn_abort_direct = (fn_abort_direct_t)dlsym(h, "amp_avcodec61_abort_direct");
        g_fn_get_direct_stats = (fn_get_direct_stats_t)dlsym(h, "amp_avcodec61_get_direct_stats");
    }
    LOGI("HX bridge resolved: handle=%p set=%p abort=%p stats=%p",
         h, (void*)g_fn_set_direct_surface, (void*)g_fn_abort_direct, (void*)g_fn_get_direct_stats);
}

typedef struct {
    void* recv;
    ANativeWindow* window;
    int32_t buf_w;
    int32_t buf_h;
    uint64_t last_direct_frames;
} AmpNdiSession;

JNIEXPORT jstring JNICALL
Java_io_github_linghanliu_player_NdiNative_nativeVersion(JNIEnv* env, jclass clazz) {
    (void)clazz;
    if (!ensure_ndi()) return NULL;
    const char* ver = NDIlib_version();
    return ver ? (*env)->NewStringUTF(env, ver) : NULL;
}

JNIEXPORT jobjectArray JNICALL
Java_io_github_linghanliu_player_NdiNative_nativeDiscoverSources(JNIEnv* env, jclass clazz, jint waitMs) {
    (void)clazz;
    if (!ensure_ndi()) return NULL;
    if (!g_finder) {
        NDIlib_find_create_t cfg;
        memset(&cfg, 0, sizeof(cfg));
        cfg.show_local_sources = true;
        g_finder = NDIlib_find_create_v2(&cfg);
        if (!g_finder) return NULL;
    }
    if (waitMs > 0) {
        NDIlib_find_wait_for_sources(g_finder, (uint32_t)waitMs);
    }
    uint32_t count = 0;
    const NDIlib_source_t* sources = NDIlib_find_get_current_sources(g_finder, &count);
    jclass strCls = (*env)->FindClass(env, "java/lang/String");
    jobjectArray arr = (*env)->NewObjectArray(env, (jsize)count, strCls, NULL);
    for (uint32_t i = 0; i < count; i++) {
        const char* name = sources[i].p_ndi_name ? sources[i].p_ndi_name : "";
        const char* url = sources[i].p_url_address ? sources[i].p_url_address : "";
        size_t len = strlen(name) + strlen(url) + 2;
        char* line = (char*)malloc(len);
        if (line) {
            snprintf(line, len, "%s\t%s", name, url);
            jstring js = (*env)->NewStringUTF(env, line);
            (*env)->SetObjectArrayElement(env, arr, (jsize)i, js);
            (*env)->DeleteLocalRef(env, js);
            free(line);
        }
    }
    return arr;
}

JNIEXPORT jlong JNICALL
Java_io_github_linghanliu_player_NdiNative_nativeStartReceiver(
        JNIEnv* env, jclass clazz, jstring jName, jstring jUrl, jobject jSurface) {
    (void)clazz;
    if (!ensure_ndi() || !jSurface) return 0;
    ANativeWindow* win = ANativeWindow_fromSurface(env, jSurface);
    if (!win) return 0;

    const char* cName = jName ? (*env)->GetStringUTFChars(env, jName, NULL) : NULL;
    const char* cUrl = jUrl ? (*env)->GetStringUTFChars(env, jUrl, NULL) : NULL;

    resolve_hx_bridge();
    if (g_fn_set_direct_surface) {
        g_fn_set_direct_surface(win);
    }

    const char* resolvedUrl = (cUrl && cUrl[0]) ? cUrl : NULL;
    if (!resolvedUrl && cName && cName[0] && g_finder) {
        uint32_t cnt = 0;
        const NDIlib_source_t* srcs = NDIlib_find_get_current_sources(g_finder, &cnt);
        for (uint32_t i = 0; i < cnt; i++) {
            if (srcs[i].p_ndi_name && strcmp(srcs[i].p_ndi_name, cName) == 0 &&
                srcs[i].p_url_address && srcs[i].p_url_address[0]) {
                resolvedUrl = srcs[i].p_url_address;
                break;
            }
        }
    }

    NDIlib_recv_create_v3_t cfg;
    memset(&cfg, 0, sizeof(cfg));
    cfg.source_to_connect_to.p_ndi_name = (cName && cName[0]) ? cName : NULL;
    cfg.source_to_connect_to.p_url_address = resolvedUrl;
    cfg.color_format = 2; // NDIlib_recv_color_format_RGBX_RGBA
    cfg.bandwidth = 100;  // NDIlib_recv_bandwidth_highest
    cfg.allow_video_fields = false;
    cfg.p_ndi_recv_name = "ZhiBo-Player";

    void* recv = NDIlib_recv_create_v3(&cfg);
    if (cName) (*env)->ReleaseStringUTFChars(env, jName, cName);
    if (cUrl) (*env)->ReleaseStringUTFChars(env, jUrl, cUrl);

    if (!recv) {
        if (g_fn_set_direct_surface) {
            g_fn_set_direct_surface(NULL);
        }
        ANativeWindow_release(win);
        LOGW("NDIlib_recv_create_v3 failed");
        return 0;
    }

    AmpNdiSession* s = (AmpNdiSession*)calloc(1, sizeof(AmpNdiSession));
    s->recv = recv;
    s->window = win;
    // Notify sender we are live on-program and immediately request an IDR keyframe for fast HX startup.
    NDIlib_tally_t tally = { true, false };
    NDIlib_recv_set_tally(recv, &tally);
    NDIlib_metadata_frame_t kf;
    memset(&kf, 0, sizeof(kf));
    kf.p_data = "<ndi_video request_keyframe=\"true\"/>";
    NDIlib_recv_send_metadata(recv, &kf);
    LOGI("NDI receiver started (sent tally + keyframe request)");
    return (jlong)(uintptr_t)s;
}

JNIEXPORT jint JNICALL
Java_io_github_linghanliu_player_NdiNative_nativeRenderNextFrame(
        JNIEnv* env, jclass clazz, jlong handle, jint timeoutMs, jintArray outDims) {
    (void)clazz;
    AmpNdiSession* s = (AmpNdiSession*)(uintptr_t)handle;
    if (!s || !s->recv || !s->window) return -1;

    NDIlib_video_frame_v2_t vf;
    NDIlib_metadata_frame_t mf;
    memset(&vf, 0, sizeof(vf));
    memset(&mf, 0, sizeof(mf));
    int32_t kind = NDIlib_recv_capture_v2(s->recv, &vf, NULL, &mf, (uint32_t)(timeoutMs > 0 ? timeoutMs : 30));
    if (kind == 3) { // NDIlib_frame_type_metadata
        if (mf.p_data) {
            LOGI("NDI metadata rx: %.160s", mf.p_data);
        }
        NDIlib_recv_free_metadata(s->recv, &mf);
    } else if (kind == 100) { // NDIlib_frame_type_status_change
        LOGI("NDI status_change: conns=%d -> requesting keyframe", NDIlib_recv_get_no_connections(s->recv));
        NDIlib_metadata_frame_t kf;
        memset(&kf, 0, sizeof(kf));
        kf.p_data = "<ndi_video request_keyframe=\"true\"/>";
        NDIlib_recv_send_metadata(s->recv, &kf);
    }

    int32_t directActive = 0;
    int32_t dw = 0, dh = 0;
    uint64_t dframes = 0;
    if (g_fn_get_direct_stats) {
        directActive = g_fn_get_direct_stats(&dw, &dh, &dframes);
    }

    if (directActive) {
        if (kind == 1) {
            NDIlib_recv_free_video_v2(s->recv, &vf);
        }
        if (dframes >= 1 && dframes > s->last_direct_frames) {
            int delta = (int)(dframes - s->last_direct_frames);
            s->last_direct_frames = dframes;
            if (outDims && (*env)->GetArrayLength(env, outDims) >= 2 && dw > 0 && dh > 0) {
                jint d[2] = { dw, dh };
                (*env)->SetIntArrayRegion(env, outDims, 0, 2, d);
            }
            return delta;
        }
        return 0;
    }

    if (kind != 1) { // 1 = NDIlib_frame_type_video
        return 0;
    }

    int rendered = 0;
    if (vf.p_data && vf.xres > 0 && vf.yres > 0) {
        if (s->buf_w != vf.xres || s->buf_h != vf.yres) {
            ANativeWindow_setBuffersGeometry(s->window, vf.xres, vf.yres, WINDOW_FORMAT_RGBA_8888);
            s->buf_w = vf.xres;
            s->buf_h = vf.yres;
        }
        ANativeWindow_Buffer wb;
        if (ANativeWindow_lock(s->window, &wb, NULL) == 0) {
            int copyW = vf.xres < wb.width ? vf.xres : wb.width;
            int copyH = vf.yres < wb.height ? vf.yres : wb.height;
            int srcStride = vf.line_stride_in_bytes > 0 ? vf.line_stride_in_bytes : (vf.xres * 4);
            int dstStride = wb.stride * 4;
            int rowBytes = copyW * 4;
            uint8_t* dst = (uint8_t*)wb.bits;
            const uint8_t* src = vf.p_data;
            for (int y = 0; y < copyH; y++) {
                memcpy(dst + y * dstStride, src + y * srcStride, (size_t)rowBytes);
            }
            ANativeWindow_unlockAndPost(s->window);
            rendered = 1;
            if (outDims && (*env)->GetArrayLength(env, outDims) >= 2) {
                jint d[2] = { vf.xres, vf.yres };
                (*env)->SetIntArrayRegion(env, outDims, 0, 2, d);
            }
        }
    }
    NDIlib_recv_free_video_v2(s->recv, &vf);
    return rendered;
}

JNIEXPORT void JNICALL
Java_io_github_linghanliu_player_NdiNative_nativeAbortDirect(JNIEnv* env, jclass clazz) {
    (void)env;
    (void)clazz;
    resolve_hx_bridge();
    if (g_fn_abort_direct) {
        g_fn_abort_direct();
    }
}

JNIEXPORT void JNICALL
Java_io_github_linghanliu_player_NdiNative_nativeStopReceiver(JNIEnv* env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    AmpNdiSession* s = (AmpNdiSession*)(uintptr_t)handle;
    if (!s) return;
    if (s->recv) {
        NDIlib_recv_destroy(s->recv);
        s->recv = NULL;
    }
    if (g_fn_set_direct_surface) {
        g_fn_set_direct_surface(NULL);
    }
    if (s->window) {
        ANativeWindow_release(s->window);
        s->window = NULL;
    }
    free(s);
    LOGI("NDI receiver stopped");
}
