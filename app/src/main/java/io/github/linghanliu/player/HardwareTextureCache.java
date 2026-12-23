package io.github.linghanliu.player;

import android.hardware.HardwareBuffer;
import android.opengl.EGL14;
import android.opengl.EGLDisplay;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import androidx.annotation.RequiresApi;
import androidx.opengl.EGLExt;
import androidx.opengl.EGLImageKHR;
import io.github.linghanliu.player.performance.PlayerPerformanceMonitor;
import static io.github.linghanliu.player.performance.PlayerPerformanceMonitor.*;

/** A fixed, EGL-context-local cache. An Image stays acquired independently until the GPU fence signals. */
@RequiresApi(33)
final class HardwareTextureCache {
    private static final int TARGET=GLES11Ext.GL_TEXTURE_EXTERNAL_OES, CAPACITY=8;
    private final long[] ids=new long[CAPACITY], ages=new long[CAPACITY];
    private final int[] textures=new int[CAPACITY], name=new int[1];
    private long clock;
    int importTexture(HardwareBuffer buffer,int pinned,PlayerPerformanceMonitor metrics) {
        long id=BufferId.id(buffer);if(id==0)return 0;clock++;
        int slot=-1;
        for(int i=0;i<CAPACITY;i++){
            if(textures[i]!=0&&ids[i]==id){ages[i]=clock;metrics.event(TEXTURE_CACHE_HIT);return textures[i];}
            if(textures[i]!=pinned&&(slot<0||ages[i]<ages[slot]))slot=i;
        }
        if(slot<0)return 0;
        EGLDisplay display=EGL14.eglGetCurrentDisplay();
        EGLImageKHR image=EGLExt.eglCreateImageFromHardwareBuffer(display,buffer);
        if(image==null)return 0;
        metrics.event(EGL_CREATE);
        GLES20.glGenTextures(1,name,0);
        int texture=name[0];
        try {
            GLES20.glBindTexture(TARGET,texture);
            GLES20.glTexParameteri(TARGET,GLES20.GL_TEXTURE_MIN_FILTER,GLES20.GL_LINEAR);
            GLES20.glTexParameteri(TARGET,GLES20.GL_TEXTURE_MAG_FILTER,GLES20.GL_LINEAR);
            GLES20.glTexParameteri(TARGET,GLES20.GL_TEXTURE_WRAP_S,GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(TARGET,GLES20.GL_TEXTURE_WRAP_T,GLES20.GL_CLAMP_TO_EDGE);
            EGLExt.glEGLImageTargetTexture2DOES(TARGET,image);
        } finally { EGLExt.eglDestroyImageKHR(display,image);metrics.event(EGL_DESTROY); }
        if(texture==0||GLES20.glGetError()!=GLES20.GL_NO_ERROR){if(texture!=0)GLES20.glDeleteTextures(1,name,0);return 0;}
        if(textures[slot]!=0){name[0]=textures[slot];GLES20.glDeleteTextures(1,name,0);}
        textures[slot]=texture;ids[slot]=id;ages[slot]=clock;
        return texture;
    }
    // GLSurfaceView destroys the associated EGL context and its GL resources on detach.
}
