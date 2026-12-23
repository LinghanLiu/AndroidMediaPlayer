package io.github.linghanliu.player;

/** Pure timing state: all times use the caller's monotonic uptime domain. */
final class StillPlaybackClock {
    static final int DEFAULT_DURATION_MS=5000, MIN_DURATION_MS=250, MAX_DURATION_MS=600000;
    private final long durationMs;
    private long heldMs, beganMs;
    private boolean running;

    StillPlaybackClock(int durationMs) {
        if(durationMs<MIN_DURATION_MS || durationMs>MAX_DURATION_MS)
            throw new IllegalArgumentException("Invalid still duration");
        this.durationMs=durationMs;
    }
    long position(long now) {
        return Math.min(durationMs,heldMs+(running?Math.max(0,now-beganMs):0));
    }
    long remaining(long now) { return durationMs-position(now); }
    void start(long now) {
        if(!running) {beganMs=now; running=true;}
    }
    void pause(long now) {
        heldMs=position(now); running=false;
    }
    boolean seek(long at,long now) {
        if(at<0 || at>durationMs) return false;
        heldMs=at; beganMs=now;
        return true;
    }
}