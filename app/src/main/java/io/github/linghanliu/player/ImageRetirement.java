package io.github.linghanliu.player;

import android.media.Image;
import android.opengl.EGL14;
import android.opengl.EGLDisplay;
import android.opengl.GLES20;
import android.util.Log;
import androidx.opengl.EGLExt;
import androidx.opengl.EGLSyncKHR;
import io.github.linghanliu.player.performance.PlayerPerformanceMonitor;
import static io.github.linghanliu.player.performance.PlayerPerformanceMonitor.*;

/** Only the GL thread mutates the bounded queue, until GL teardown has joined it. */
final class ImageRetirement {
    private static final int CAPACITY=2;
    private static final long STUCK_NS=250_000_000L;
    private final Image[] images=new Image[CAPACITY];
    private final EGLSyncKHR[] fences=new EGLSyncKHR[CAPACITY];
    private final long[] born=new long[CAPACITY];
    private final EGLDisplay display=EGL14.eglGetCurrentDisplay();
    private final PlayerPerformanceMonitor metrics;
    private boolean asynchronous;
    private final boolean nativeFence;
    private int fenceType=EGLExt.EGL_SYNC_FENCE_KHR;
    private int head,size;
    ImageRetirement(boolean requested,PlayerPerformanceMonitor metrics) {
        this.metrics=metrics;
        String ext=EGL14.eglQueryString(display,EGL14.EGL_EXTENSIONS);
        java.util.Set<String> supported=ext==null?java.util.Collections.emptySet():EGLExt.parseExtensions(ext);
        nativeFence=supported.contains(EGLExt.EGL_ANDROID_NATIVE_FENCE_SYNC);
        asynchronous=requested&&(supported.contains(EGLExt.EGL_KHR_FENCE_SYNC)||nativeFence);
        if(!supported.contains(EGLExt.EGL_KHR_FENCE_SYNC)&&nativeFence)fenceType=EGLExt.EGL_SYNC_NATIVE_FENCE_ANDROID;
        metrics.sync(asynchronous?"EGL_FENCE":"GL_FINISH");
        Log.i("WarpGLView","Synchronization: "+(asynchronous?"EGL_FENCE":"GL_FINISH")
            +" requested="+requested+" khr="+supported.contains(EGLExt.EGL_KHR_FENCE_SYNC)
            +" native="+supported.contains(EGLExt.EGL_ANDROID_NATIVE_FENCE_SYNC)
            +" wait="+supported.contains(EGLExt.EGL_KHR_WAIT_SYNC));
    }
    boolean prepare() {
        while(size>0) {
            long t=metrics.begin();
            int status;
            try {status=EGLExt.eglClientWaitSyncKHR(display,fences[head],0,0);}
            catch(RuntimeException ex){status=0;}
            metrics.timed(FENCE_POLL_NS,t);
            if(status==EGLExt.EGL_CONDITION_SATISFIED_KHR){remove();continue;}
            if(status!=EGLExt.EGL_TIMEOUT_EXPIRED_KHR||System.nanoTime()-born[head]>STUCK_NS) {
                fallback("Fence polling failed or timed out",null);break;
            }
            break;
        }
        return size<CAPACITY;
    }
    void retire(Image previous) {
        if(!asynchronous){finish(FINISH_NS);previous.close();return;}
        EGLSyncKHR fence=create(fenceType);
        if(fence==null && nativeFence && fenceType==EGLExt.EGL_SYNC_FENCE_KHR){
            Log.w("WarpGLView","KHR fence creation failed eglError=0x"+Integer.toHexString(EGL14.eglGetError())+"; trying native fence");
            fence=create(EGLExt.EGL_SYNC_NATIVE_FENCE_ANDROID);
            if(fence!=null){fenceType=EGLExt.EGL_SYNC_NATIVE_FENCE_ANDROID;metrics.sync("EGL_NATIVE_FENCE");}
        }
        if(fence==null){fallback("Fence creation failed eglError=0x"+Integer.toHexString(EGL14.eglGetError()),previous);return;}
        int i=(head+size)%CAPACITY;
        images[i]=previous; fences[i]=fence;born[i]=System.nanoTime();size++;
        // GLSurfaceView swaps (and implicitly flushes) immediately after onDrawFrame.
        // Leave ownership unchanged here; only a signaled fence can retire the Image.
    }
    private EGLSyncKHR create(int type){
        try {return EGLExt.eglCreateSyncKHR(display,type,null);}
        catch(RuntimeException e){Log.w("WarpGLView","Fence creation exception",e);return null;}
    }
    int size(){return size;}
    void drainWithCurrentContext(){
        if(size>0 && display.equals(EGL14.eglGetCurrentDisplay())){finish(FINISH_NS);while(size>0)remove();}
    }
    void closeAfterContextLost(){
        while(size>0)remove();
    }
    private void fallback(String why,Image previous){
        Log.w("WarpGLView",why+"; retaining blocking safety path");
        metrics.event(FENCE_FALLBACK);metrics.sync("GL_FINISH_FALLBACK");
        asynchronous=false;finish(FENCE_FALLBACK_NS);while(size>0)remove();
        if(previous!=null)previous.close();
    }
    private void finish(int metric){long t=metrics.begin();GLES20.glFinish();metrics.timed(metric,t);}
    private void remove(){
        try {EGLExt.eglDestroySyncKHR(display,fences[head]);}
        catch(RuntimeException ex){Log.w("WarpGLView","Fence destroy failed",ex);}
        finally {
            images[head].close(); images[head]=null; fences[head]=null; head=(head+1)%CAPACITY;size--;
        }
    }
}
