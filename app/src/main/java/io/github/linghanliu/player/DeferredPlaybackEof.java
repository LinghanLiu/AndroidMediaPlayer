package io.github.linghanliu.player;

/** Playback owner only. Save only an actual EOF overtaken by a staged replacement. */
final class DeferredPlaybackEof {
    private long deferred;
    private long dispatched;
    private boolean stopping;

    void start() { stopping=false; }
    void stop() { stopping=true; deferred=0; }
    void committed() { deferred=0; }

    void defer(long ended) {
        if(!stopping && ended>0 && ended!=dispatched) deferred=ended;
    }

    boolean recover(long restored,boolean completed) {
        if(deferred==0) return false;
        boolean replay=!stopping && deferred==restored && completed && restored!=dispatched;
        deferred=0;
        return replay;
    }

    // Call only after the owner's current-play, phase and pending-visit guards pass.
    boolean claim(long ended) {
        if(stopping || ended<=0 || dispatched==ended) return false;
        dispatched=ended;
        return true;
    }
}
