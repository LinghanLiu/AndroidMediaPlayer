package io.github.linghanliu.player;

import android.graphics.ImageFormat;
import android.hardware.HardwareBuffer;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Surface;

/**
 * RK3528 RGA2 100% hardware 10-bit (nv12_10) -> 8-bit (RGBA_8888) bridge.
 * Allows c2.rk.hevc.decoder to run at full hardware speed for 10-bit HEVC HDR / Dolby Vision
 * videos while feeding Mali-450 ProjectionGlView (which cannot sample nv12_10 directly).
 */
final class RkRga10BitBridge implements AutoCloseable {
    private static final String TAG = "AmpRga10Bit";
    private static volatile boolean libLoaded = false;
    private static volatile boolean available = false;

    static {
        try {
            System.loadLibrary("amprga");
            libLoaded = true;
            available = nativeInit();
        } catch (Throwable t) {
            Log.w(TAG, "libamprga unavailable: " + t.getMessage());
            available = false;
        }
    }

    static boolean isAvailable() {
        return Build.VERSION.SDK_INT >= 29 && libLoaded && available;
    }

    private final Object lock = new Object();
    private final HandlerThread thread;
    private final Handler handler;
    private final ImageReader reader;
    private volatile Surface targetSurface;
    private volatile boolean closed = false;

    RkRga10BitBridge(Surface targetSurface) {
        this.targetSurface = targetSurface;
        this.thread = new HandlerThread("AMP-rga-10bit", android.os.Process.THREAD_PRIORITY_DISPLAY);
        this.thread.start();
        this.handler = new Handler(thread.getLooper());
        // MediaCodec dynamically updates ImageReader dimensions to match the decoded video stream.
        this.reader = ImageReader.newInstance(1920, 1080, ImageFormat.PRIVATE, 4,
                HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE);
        this.reader.setOnImageAvailableListener(this::onImageAvailable, this.handler);
        Log.i(TAG, "Started RK3528 RGA2 10-bit hardware bridge");
    }

    Surface getInputSurface() {
        return reader.getSurface();
    }

    void setTargetSurface(Surface next) {
        this.targetSurface = next;
    }

    private void onImageAvailable(ImageReader r) {
        if (closed) return;
        Image img = null;
        HardwareBuffer hw = null;
        try {
            img = r.acquireLatestImage();
            if (img == null) return;
            Surface dst = targetSurface;
            if (dst == null || !dst.isValid()) return;
            hw = img.getHardwareBuffer();
            if (hw == null) return;
            android.graphics.Rect crop = img.getCropRect();
            int cw = crop != null ? crop.width() : img.getWidth();
            int ch = crop != null ? crop.height() : img.getHeight();
            nativeBlitHardwareBufferToSurface(hw, dst, cw, ch);
        } catch (Throwable t) {
            if (!closed) Log.w(TAG, "RGA2 frame blit error: " + t.getMessage());
        } finally {
            if (hw != null) try { hw.close(); } catch (RuntimeException ignored) { }
            if (img != null) try { img.close(); } catch (RuntimeException ignored) { }
        }
    }

    @Override
    public void close() {
        synchronized (lock) {
            if (closed) return;
            closed = true;
            targetSurface = null;
            try { reader.setOnImageAvailableListener(null, null); } catch (RuntimeException ignored) { }
            try { reader.close(); } catch (RuntimeException ignored) { }
            thread.quitSafely();
        }
    }

    private static native boolean nativeInit();
    private static native int nativeBlitHardwareBufferToSurface(HardwareBuffer srcHwBuf, Surface dstSurface, int cropW, int cropH);
}
