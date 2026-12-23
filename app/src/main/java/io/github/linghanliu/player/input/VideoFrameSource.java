package io.github.linghanliu.player.input;

import android.view.Surface;

/** Construct and latch on the owning GL thread. A decoder must stop before its Surface is closed. */
public interface VideoFrameSource extends AutoCloseable {
    Surface surface();
    int texture();
    boolean latch(float[] matrix);
    long timestampNs();
    default void afterDraw() {}
    default void drainWithCurrentContext() {}
    @Override void close();
}
