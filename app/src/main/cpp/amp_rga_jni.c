#include <jni.h>
#include <android/hardware_buffer.h>
#include <android/hardware_buffer_jni.h>
#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <stdbool.h>
#include <stdint.h>
#include <string.h>
#include <sys/ioctl.h>
#include <unistd.h>

#define LOG_TAG "AmpRgaJni"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

// Exact 96-byte Rockchip RGA im2d rga_buffer_t ABI (verified against /vendor/lib64/librga.so)
typedef struct {
    void* vir_addr;      // offset 0
    void* phy_addr;      // offset 8
    int32_t fd;          // offset 16
    int32_t width;       // offset 20
    int32_t height;      // offset 24
    int32_t wstride;     // offset 28
    int32_t hstride;     // offset 32
    int32_t format;      // offset 36
    uint8_t reserved[56];// offset 40..95
} amp_rga_buffer_t;

_Static_assert(sizeof(amp_rga_buffer_t) == 96, "rga_buffer_t must be 96 bytes");

typedef amp_rga_buffer_t (*fn_wrapbuffer_ahb)(AHardwareBuffer* buf);
typedef amp_rga_buffer_t (*fn_wrapbuffer_vir)(void* vir_addr, int width, int height,
                                              int wstride, int hstride, int format);
typedef int (*fn_imcopy_t)(const amp_rga_buffer_t* src, const amp_rga_buffer_t* dst, int sync);

// Direct /dev/rga fallback constants (verified against RK3528 librga.so)
#define RGA_BLIT_SYNC           0x5017
#define RK_FMT_RGBA_8888        0x0
#define RK_FMT_YCBCR_420_SP     0xa
#define RK_FMT_YCBCR_420_SP_10B 0x20

typedef struct {
    int version;
    int numFds;
    int numInts;
    int data[1];
} amp_native_handle_t;

typedef const amp_native_handle_t* (*fn_ahb_get_native_handle)(const AHardwareBuffer* buffer);

// Primary path: official vendor librga.so (via /vendor/etc/public.libraries.txt)
static void* g_rga_lib = NULL;
static fn_wrapbuffer_ahb g_wrap_ahb = NULL;
static fn_wrapbuffer_vir g_wrap_vir = NULL;
static fn_imcopy_t g_imcopy = NULL;
static int32_t g_rgba_format = 0; // probed from librga.so
static bool g_use_librga = false;

// Fallback path: direct /dev/rga kernel ioctl
static int g_rga_fd = -1;
static fn_ahb_get_native_handle g_get_native_handle = NULL;

static bool g_initialized = false;
static bool g_available = false;
static int g_logged_frames = 0;

static inline void put_u8(uint8_t* p, int off, uint8_t v)   { p[off] = v; }
static inline void put_u16(uint8_t* p, int off, uint16_t v) { memcpy(p + off, &v, 2); }
static inline void put_u32(uint8_t* p, int off, uint32_t v) { memcpy(p + off, &v, 4); }
static inline void put_u64(uint8_t* p, int off, uint64_t v) { memcpy(p + off, &v, 8); }

static void write_rga_img(uint8_t* req, int base,
                          uint64_t yrgb, uint64_t uv, uint64_t v,
                          uint32_t fmt, uint16_t act_w, uint16_t act_h,
                          uint16_t vir_w, uint16_t vir_h) {
    put_u64(req, base + 0,  yrgb);
    put_u64(req, base + 8,  uv);
    put_u64(req, base + 16, v);
    put_u32(req, base + 24, fmt);
    put_u16(req, base + 28, act_w);
    put_u16(req, base + 30, act_h);
    put_u16(req, base + 32, 0);
    put_u16(req, base + 34, 0);
    put_u16(req, base + 36, vir_w);
    put_u16(req, base + 38, vir_h);
    put_u32(req, base + 40, 0);
    put_u32(req, base + 44, 0);
}

static bool ensure_rga_ready(void) {
    if (g_initialized) return g_available;
    g_initialized = true;

    // 1. Try official Rockchip vendor librga.so first (whitelisted in /vendor/etc/public.libraries.txt)
    g_rga_lib = dlopen("librga.so", RTLD_NOW);
    if (!g_rga_lib) g_rga_lib = dlopen("/vendor/lib64/librga.so", RTLD_NOW);
    if (g_rga_lib) {
        g_wrap_ahb = (fn_wrapbuffer_ahb) dlsym(g_rga_lib, "_Z26wrapbuffer_AHardwareBufferP15AHardwareBuffer");
        g_wrap_vir = (fn_wrapbuffer_vir) dlsym(g_rga_lib, "wrapbuffer_virtualaddr_t");
        g_imcopy   = (fn_imcopy_t)       dlsym(g_rga_lib, "imcopy_t");
        if (g_wrap_ahb && g_wrap_vir && g_imcopy) {
            AHardwareBuffer_Desc probeDesc;
            memset(&probeDesc, 0, sizeof(probeDesc));
            probeDesc.width = 16;
            probeDesc.height = 16;
            probeDesc.layers = 1;
            probeDesc.format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM;
            probeDesc.usage = AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE;
            AHardwareBuffer* probe = NULL;
            if (AHardwareBuffer_allocate(&probeDesc, &probe) == 0 && probe != NULL) {
                amp_rga_buffer_t w = g_wrap_ahb(probe);
                g_rgba_format = w.format;
                AHardwareBuffer_release(probe);
            }
            g_use_librga = true;
            g_available = true;
            LOGI("Official Rockchip librga.so loaded (rgba_fmt=0x%x)", g_rgba_format);
            return true;
        }
        LOGW("librga.so missing symbols: wrap_ahb=%p wrap_vir=%p imcopy=%p",
             (void*)g_wrap_ahb, (void*)g_wrap_vir, (void*)g_imcopy);
    } else {
        LOGI("librga.so not accessible yet (%s); falling back to direct /dev/rga ioctl", dlerror());
    }

    // 2. Fallback: direct /dev/rga kernel ioctl (works without reboot or /vendor changes)
    g_rga_fd = open("/dev/rga", O_RDWR);
    if (g_rga_fd < 0) {
        LOGW("open(/dev/rga) failed: errno=%d (%s)", errno, strerror(errno));
        return false;
    }
    g_get_native_handle = (fn_ahb_get_native_handle) dlsym(RTLD_DEFAULT, "AHardwareBuffer_getNativeHandle");
    if (!g_get_native_handle) {
        void* nw = dlopen("libnativewindow.so", RTLD_NOW);
        if (nw) g_get_native_handle = (fn_ahb_get_native_handle) dlsym(nw, "AHardwareBuffer_getNativeHandle");
    }
    g_available = true;
    LOGI("RK3528 direct /dev/rga RGA2 fallback ready (fd=%d)", g_rga_fd);
    return true;
}

static int extract_dma_fd(const AHardwareBuffer* ahb) {
    const amp_native_handle_t* nh = NULL;
    if (g_get_native_handle) {
        nh = g_get_native_handle(ahb);
    } else {
        const uint8_t* raw = (const uint8_t*) ahb;
        memcpy(&nh, raw + 112, sizeof(nh));
    }
    if (!nh || nh->numFds < 1) return -1;
    return nh->data[0];
}

JNIEXPORT jboolean JNICALL
Java_io_github_linghanliu_player_RkRga10BitBridge_nativeInit(JNIEnv* env, jclass clazz) {
    (void) env;
    (void) clazz;
    return ensure_rga_ready() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_io_github_linghanliu_player_RkRga10BitBridge_nativeBlitHardwareBufferToSurface(
        JNIEnv* env, jclass clazz, jobject jHwBuf, jobject jSurface, jint cropW, jint cropH) {
    (void) clazz;
    if (!ensure_rga_ready() || !jHwBuf || !jSurface) return -1;

    AHardwareBuffer* ahb = AHardwareBuffer_fromHardwareBuffer(env, jHwBuf);
    if (!ahb) return -2;

    AHardwareBuffer_Desc desc;
    memset(&desc, 0, sizeof(desc));
    AHardwareBuffer_describe(ahb, &desc);
    if (desc.width == 0 || desc.height == 0) return -3;

    ANativeWindow* win = ANativeWindow_fromSurface(env, jSurface);
    if (!win) return -5;

    if (g_use_librga) {
        amp_rga_buffer_t src = g_wrap_ahb(ahb);
        int32_t w = (cropW > 0 && cropW <= src.width) ? cropW : src.width;
        int32_t h = (cropH > 0 && cropH <= src.height) ? cropH : src.height;
        if (w <= 0 || h <= 0) {
            ANativeWindow_release(win);
            return -3;
        }
        src.width = w;
        src.height = h;

        if (ANativeWindow_getWidth(win) != w ||
            ANativeWindow_getHeight(win) != h ||
            ANativeWindow_getFormat(win) != WINDOW_FORMAT_RGBA_8888) {
            ANativeWindow_setBuffersGeometry(win, w, h, WINDOW_FORMAT_RGBA_8888);
        }
        ANativeWindow_Buffer out;
        if (ANativeWindow_lock(win, &out, NULL) != 0 || !out.bits) {
            ANativeWindow_release(win);
            return -6;
        }
        amp_rga_buffer_t dst = g_wrap_vir(out.bits, w, h, out.stride, out.height, g_rgba_format);
        int status = g_imcopy(&src, &dst, 1);
        ANativeWindow_unlockAndPost(win);
        ANativeWindow_release(win);

        if (g_logged_frames < 5) {
            g_logged_frames++;
            LOGI("librga imcopy #%d: src=%dx%d (stride=%dx%d fmt=0x%x fd=%d) -> dst=%dx%d (stride=%d fmt=0x%x) status=%d",
                 g_logged_frames, src.width, src.height, src.wstride, src.hstride, src.format, src.fd,
                 out.width, out.height, out.stride, g_rgba_format, status);
        }
        return status;
    }

    // Direct /dev/rga kernel fallback
    int src_fd = extract_dma_fd(ahb);
    if (src_fd < 0) {
        ANativeWindow_release(win);
        return -4;
    }
    bool is_nv12_10 = (desc.format == 0x17 || desc.format == 0x22 || desc.format == 0x15 || desc.format == 0x101);
    uint32_t src_rga_fmt = is_nv12_10 ? RK_FMT_YCBCR_420_SP_10B : RK_FMT_YCBCR_420_SP;
    int32_t w = (cropW > 0 && cropW <= (int32_t)desc.width) ? cropW : (int32_t)desc.width;
    int32_t h = (cropH > 0 && cropH <= (int32_t)desc.height) ? cropH : (int32_t)desc.height;
    if (is_nv12_10 && w == (int32_t)desc.width && w > 1920 && h == 1080) w = 1920;

    if (ANativeWindow_getWidth(win) != w ||
        ANativeWindow_getHeight(win) != h ||
        ANativeWindow_getFormat(win) != WINDOW_FORMAT_RGBA_8888) {
        ANativeWindow_setBuffersGeometry(win, w, h, WINDOW_FORMAT_RGBA_8888);
    }
    ANativeWindow_Buffer out;
    if (ANativeWindow_lock(win, &out, NULL) != 0 || !out.bits) {
        ANativeWindow_release(win);
        return -6;
    }

    uint8_t req[512];
    memset(req, 0, sizeof(req));
    uint16_t src_vir_w = (uint16_t) (desc.stride > 0 ? desc.stride : desc.width);
    uint16_t src_vir_h = (uint16_t) desc.height;
    put_u8(req, 0, 0);
    write_rga_img(req, 8, (uint64_t) src_fd, 0, 0, src_rga_fmt,
                  (uint16_t) w, (uint16_t) h, src_vir_w, src_vir_h);
    write_rga_img(req, 64, 0, (uint64_t)(uintptr_t) out.bits, 0, RK_FMT_RGBA_8888,
                  (uint16_t) w, (uint16_t) h, (uint16_t) out.stride, (uint16_t) out.height);
    put_u8(req, 274, 3); // yuv2rgb_mode = 3 (BT.709 limit -> RGB full; offset 274 verified in NormalRgaSetBitbltMode!)
    put_u8(req, 280, 1);
    uint32_t mmu_flag = ((2U & 0x3U) << 4) | 1U | (1U << 8) | (1U << 10) | (1U << 31);
    put_u32(req, 296, mmu_flag);
    put_u8(req, 304, 0); // alpha_rop_mode = 0

    int ret = ioctl(g_rga_fd, RGA_BLIT_SYNC, req);
    int err = (ret < 0) ? errno : 0;
    ANativeWindow_unlockAndPost(win);
    ANativeWindow_release(win);

    if (g_logged_frames < 5) {
        g_logged_frames++;
        LOGI("RGA2 ioctl #%d: src=%dx%d (stride=%u/%u halFmt=0x%x rgaFmt=0x%x fd=%d) -> dst=%dx%d ret=%d errno=%d",
             g_logged_frames, w, h, src_vir_w, src_vir_h, desc.format, src_rga_fmt, src_fd,
             out.width, out.height, ret, err);
    }
    return ret;
}
