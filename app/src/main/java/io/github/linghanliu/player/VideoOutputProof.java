package io.github.linghanliu.player;

/** Playback owner only: remember actual VIDEO_RENDERING_START for this player and binding. */
final class VideoOutputProof {
    private long generation, blockedGeneration=-1;
    private Object player, surface;
    void record(long generation,Object player,Object surface) {
        if(generation==blockedGeneration) return;
        this.generation=generation;
        this.player=player;
        this.surface=surface;
    }
    boolean matches(long generation,Object player,Object surface) {
        return player!=null && surface!=null && this.generation==generation &&
                this.player==player && this.surface==surface;
    }
    // IJK info lacks a Surface token; a queued callback cannot establish a rebound Surface in the same generation.
    void invalidateBinding(long generation) {
        blockedGeneration=generation;
        clear();
    }
    void clear() {
        player=surface=null;
    }
}
