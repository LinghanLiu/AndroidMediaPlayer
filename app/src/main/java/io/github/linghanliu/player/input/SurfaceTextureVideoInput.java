package io.github.linghanliu.player.input;

import android.graphics.SurfaceTexture;
import android.util.Log;
import android.view.Surface;
import io.github.linghanliu.player.performance.PlayerPerformanceMonitor;
import static io.github.linghanliu.player.performance.PlayerPerformanceMonitor.*;

public final class SurfaceTextureVideoInput implements VideoFrameSource {
    private final int texture;
    private final SurfaceTexture surfaceTexture;
    private final Surface surface;
    private final PlayerPerformanceMonitor metrics;
    private long timestamp;
    private boolean valid;
    public SurfaceTextureVideoInput(int texture, int width, int height, Runnable onFrame, PlayerPerformanceMonitor metrics) {
        this.texture=texture;this.metrics=metrics;
        surfaceTexture=new SurfaceTexture(texture);
        surfaceTexture.setDefaultBufferSize(width,height);
        surfaceTexture.setOnFrameAvailableListener(st->onFrame.run());
        surface=new Surface(surfaceTexture);
        metrics.input("SURFACE_TEXTURE");metrics.sync("BUFFER_QUEUE");
    }
    @Override public Surface surface(){return surface;}
    @Override public int texture(){return texture;}
    @Override public long timestampNs(){return timestamp;}
    @Override public boolean latch(float[] matrix){
        try {
            long start=metrics.begin();
            surfaceTexture.updateTexImage();
            metrics.timed(UPDATE_NS,start);
            surfaceTexture.getTransformMatrix(matrix);
            long next=surfaceTexture.getTimestamp();
            if(!valid||next!=timestamp)metrics.latched(next);
            timestamp=next;valid=true;
        } catch (RuntimeException e) {
            Log.w("WarpGLView","SurfaceTexture latch failed",e);
        }
        return valid;
    }
    @Override public void close(){
        surfaceTexture.setOnFrameAvailableListener(null);
        surface.release();
        surfaceTexture.release();
    }
}
