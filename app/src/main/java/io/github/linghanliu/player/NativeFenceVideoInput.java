package io.github.linghanliu.player;

import android.opengl.Matrix;
import android.view.Surface;
import android.util.Log;
import androidx.annotation.RequiresApi;
import io.github.linghanliu.player.input.VideoFrameSource;
import io.github.linghanliu.player.performance.PlayerPerformanceMonitor;
import static io.github.linghanliu.player.performance.PlayerPerformanceMonitor.*;

@RequiresApi(33)
final class NativeFenceVideoInput implements VideoFrameSource {
    private final Surface surface;
    private final int originalTexture;
    private final Runnable retry;
    private final PlayerPerformanceMonitor metrics;
    private final long[] row=new long[14];
    private long state, timestamp;
    private int texture;
    private boolean valid,reported;
    NativeFenceVideoInput(int tex,int w,int h,boolean cache,Runnable frame,Runnable retry,PlayerPerformanceMonitor m) {
        System.loadLibrary("amp_native_fence");
        state=open(w,h,cache,frame);
        if(state==0)throw new IllegalStateException("Native ImageReader or native-fence extensions unavailable");
        Surface s=surfaceOf(state);
        if(s==null){closeOf(state);state=0;throw new IllegalStateException("Native ImageReader returned no Surface");}
        surface=s;originalTexture=tex;texture=tex;this.retry=retry;metrics=m;
        metrics.input(cache?"NATIVE_IMAGE_READER_CACHED":"NATIVE_IMAGE_READER");
        metrics.sync("ANDROID_RELEASE_FENCE");
    }
    @Override public Surface surface(){return surface;}
    @Override public int texture(){return texture;}
    @Override public long timestampNs(){return timestamp;}
    @Override public boolean latch(float[] matrix){
        int result=latchOf(state,originalTexture,row);
        metrics.duration(ACQUIRE_NS,row[0]);
        if(result==2){metrics.event(PRODUCER_FENCE_PENDING);retry.run();return valid;}
        if(result!=1){
            if(result<0){metrics.event(INPUT_FAILURE);Log.w("AmpNativeReader","latch failure="+result);}
            return valid;
        }
        metrics.duration(IMPORT_NS,row[1]);metrics.event(row[12]!=0?TEXTURE_CACHE_HIT:EGL_CREATE);
        if(row[12]==0)metrics.event(EGL_DESTROY);
        if(!reported){
            reported=true;
            metrics.buffer(row[3]+"x"+row[4],(int)row[3],(int)row[4],(int)row[5],
                  row[7]+","+row[8]+","+row[9]+","+row[10],(int)row[6],"Native reader; actual allocation");
        }
        Matrix.setIdentityM(matrix,0);
        matrix[0]=(row[9]-row[7])/(float)row[3];matrix[5]=(row[10]-row[8])/(float)row[4];
        matrix[12]=row[7]/(float)row[3];matrix[13]=row[8]/(float)row[4];
        texture=(int)row[11];timestamp=row[2];metrics.latched(timestamp);metrics.ownedImages(1);
        valid=true;return true;
    }
    @Override public void afterDraw(){
        long t=metrics.begin();int result=afterDrawOf(state);metrics.timed(RELEASE_FENCE_NS,t);
        if(result>0)metrics.event(RELEASE_FD);
        if(result<0){metrics.event(FENCE_FALLBACK);metrics.sync("ANDROID_RELEASE_FENCE_WITH_FALLBACK");}
    }
    @Override public void close(){
        if(state!=0){long h=state;state=0;surface.release();closeOf(h);}
    }
    private static native long open(int w,int h,boolean cache,Runnable callback);
    private static native Surface surfaceOf(long h);
    private static native int latchOf(long h,int texture,long[] row);
    private static native int afterDrawOf(long h);
    private static native void closeOf(long h);
}

