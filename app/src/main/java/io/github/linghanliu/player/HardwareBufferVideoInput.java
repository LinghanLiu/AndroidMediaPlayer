package io.github.linghanliu.player;

import android.view.Surface;
import androidx.annotation.RequiresApi;
import io.github.linghanliu.player.input.VideoFrameSource;
import io.github.linghanliu.player.performance.PlayerPerformanceMonitor;

/** Preserve the Rockchip ImageReader path behind the same GL-thread contract. */
@RequiresApi(29)
final class HardwareBufferVideoInput implements VideoFrameSource {
    private final int texture;
    private final Rk3528VideoInput reader;
    HardwareBufferVideoInput(int texture,Runnable onFrame,Runnable onRetry,boolean fences,boolean cache,int width,int height,String scale,PlayerPerformanceMonitor metrics) {
        this.texture=texture;
        reader=new Rk3528VideoInput(onFrame,onRetry,fences,cache,width,height,scale,metrics);
        metrics.input(cache&&android.os.Build.VERSION.SDK_INT>=33&&BufferId.available()?"IMAGE_READER_TEXTURE_CACHE":"IMAGE_READER");
    }
    @Override public Surface surface(){return reader.surface();}
    @Override public int texture(){return reader.texture(texture); }
    @Override public boolean latch(float[] matrix){return reader.update(texture,matrix);}
    @Override public long timestampNs(){return reader.timestampNs();}
    @Override public void drainWithCurrentContext(){reader.drainWithCurrentContext();}
    @Override public void close(){reader.close();}
}
