package io.github.linghanliu.player;

import android.graphics.ImageFormat;
import io.github.linghanliu.player.performance.PlayerPerformanceMonitor;
import static io.github.linghanliu.player.performance.PlayerPerformanceMonitor.*;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.media.Image;
import android.media.ImageReader;
import android.opengl.EGL14;
import android.opengl.EGLDisplay;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.Matrix;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Surface;

import androidx.annotation.RequiresApi;
import androidx.opengl.EGLExt;
import androidx.opengl.EGLImageKHR;

/** RK3528's Mali-450 imports AFBC decoder output as a black placeholder. */
final class Rk3528VideoInput implements AutoCloseable {
    static boolean isRequired() {
        return Build.VERSION.SDK_INT >= 29 && ("rk3528".equalsIgnoreCase(Build.BOARD)
                || "rk3528_box".equalsIgnoreCase(Build.DEVICE));
    }

    private final ImageReader reader;
    private final PlayerPerformanceMonitor metrics;
    private final ImageRetirement retirement;
    private final Runnable onRetry;
    private Image current;
    private long timestamp, stagedSince;
    private int videoTexture;
    private Image staged;
    private final HardwareTextureCache cache;
    private boolean described;
    private final int requestedWidth,requestedHeight;
    private final String scaleMode;
    private int lastWidth,lastHeight,lastFormat;

    @RequiresApi(29)
    Rk3528VideoInput(Runnable onFrame, Runnable onRetry, boolean fences, boolean cacheTextures,int width,int height,String scale, PlayerPerformanceMonitor metrics) {
        this.metrics=metrics; this.onRetry=onRetry;
        requestedWidth=width;requestedHeight=height;scaleMode=scale;
        retirement=new ImageRetirement(fences,metrics);
        cache=cacheTextures&&Build.VERSION.SDK_INT>=33&&BufferId.available()?new HardwareTextureCache():null;
        // The RK codec negotiates linear, GPU-readable YUV for this consumer usage.
        // No encoder is created and no video pixels are copied through the CPU.
        if("RGA".equals(scale)) {
            String probe=DownscaleNative.available?DownscaleNative.rgaAccess():"native probe unavailable";
            metrics.scaler("RGA not active",probe);
            Log.w("Downscale",probe+"; safe fallback to ImageReader without resize");
        }
        reader = ImageReader.newInstance(width, height, ImageFormat.PRIVATE, fences ? 5 : 3,
                HardwareBuffer.USAGE_VIDEO_ENCODE | HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE);
        reader.setOnImageAvailableListener(r -> onFrame.run(), new Handler(Looper.getMainLooper()));
    }

    Surface surface() { return reader.getSurface(); }
    long timestampNs(){return timestamp;}
    int texture(int fallback){return videoTexture!=0?videoTexture:fallback;}

    @RequiresApi(29)
    boolean update(int texture, float[] matrix) {
        if(!retirement.prepare()) { metrics.event(RING_FULL); onRetry.run(); return current!=null; }
        if(staged==null){
            metrics.event(ACQUIRE_ATTEMPT);long start=metrics.begin();
            staged=reader.acquireLatestImage();metrics.timed(ACQUIRE_NS,start);
            if(staged==null)return current!=null;
            stagedSince=cache==null?0:System.nanoTime();
        }
        if(cache!=null && Build.VERSION.SDK_INT>=33) {
            try(android.hardware.SyncFence ready=staged.getFence()) {
                if(ready.isValid()&&!ready.await(java.time.Duration.ZERO)){
                    metrics.event(PRODUCER_FENCE_PENDING);
                    if(System.nanoTime()-stagedSince<250_000_000L){onRetry.run();return current!=null;}
                    Log.w("WarpGLView","Producer fence did not signal; dropping unconsumed frame");
                    staged.close();staged=null;return current!=null;
                }
            } catch(java.io.IOException|RuntimeException e){
                Log.w("WarpGLView","Producer fence unavailable; dropping unconsumed frame",e);
                staged.close();staged=null;return current!=null;
            }
        }
        Image next=staged;staged=null;
        long bind=metrics.begin();
        try (HardwareBuffer buffer = next.getHardwareBuffer()) {
            if (buffer == null) return current != null;
            if(!described||lastWidth!=buffer.getWidth()||lastHeight!=buffer.getHeight()||lastFormat!=buffer.getFormat()){
                described=true; lastWidth=buffer.getWidth();lastHeight=buffer.getHeight();lastFormat=buffer.getFormat();
                Rect cr=next.getCropRect();
                int stride=DownscaleNative.available?DownscaleNative.stride(buffer):-1;
                String result=scaleMode.equals("NONE")?"baseline":scaleMode.equals("RGA")?"fallback: RGA inactive":
                    lastWidth==requestedWidth&&lastHeight==requestedHeight?"matched Buffer size (scaling still needs pixel validation)":
                    "request ignored: decoder provided different allocation";
                metrics.buffer(next.getWidth()+"x"+next.getHeight(),lastWidth,lastHeight,lastFormat,cr.flattenToString(),stride,result);
                Log.i("Downscale","Image "+next.getWidth()+"x"+next.getHeight()+" fmt="+next.getFormat()
                    +" HardwareBuffer "+lastWidth+"x"+lastHeight+" format=0x"+Integer.toHexString(lastFormat)
                    +" stride="+stride+" usage=0x"+Long.toHexString(buffer.getUsage())+" crop="+cr+" "+result);
            }
            int imported=cache!=null&&Build.VERSION.SDK_INT>=33?cache.importTexture(buffer,videoTexture,metrics):0;
            if(imported!=0) videoTexture=imported;
            else {
            EGLDisplay display = EGL14.eglGetCurrentDisplay();
            EGLImageKHR image = EGLExt.eglCreateImageFromHardwareBuffer(display, buffer);
            if (image == null) {
                Log.e("WarpGLView", "Cannot import decoder buffer, format=" + buffer.getFormat());
                return current != null;
            }
            metrics.event(EGL_CREATE);
            try {
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture);
                EGLExt.glEGLImageTargetTexture2DOES(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, image);
                videoTexture=texture;
            } finally {
                EGLExt.eglDestroyImageKHR(display, image); metrics.event(EGL_DESTROY);
            }
            }
            metrics.timed(IMPORT_NS,bind);
            // UVs and the raw decoder crop both use a top-left origin.
            Rect crop = next.getCropRect();
            Matrix.setIdentityM(matrix, 0);
            matrix[0] = crop.width() / (float) buffer.getWidth();
            matrix[5] = crop.height() / (float) buffer.getHeight();
            matrix[12] = crop.left / (float) buffer.getWidth();
            matrix[13] = crop.top / (float) buffer.getHeight();
            // The decoder may overwrite a buffer as soon as its Image is closed.
            if (current != null) {
                retirement.retire(current);
            }
            current = next;
            timestamp=next.getTimestamp(); metrics.latched(timestamp);metrics.ownedImages(1+retirement.size());
            return true;
        } finally {
            if (current != next) next.close();
        }
    }

    void drainWithCurrentContext(){retirement.drainWithCurrentContext();}

    @Override public void close() {
        reader.setOnImageAvailableListener(null, null);
        retirement.closeAfterContextLost();
        if (staged != null) staged.close();
        if (current != null) current.close();
        reader.close();
    }
}
