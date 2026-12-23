package io.github.linghanliu.player;

/** Image replay suppression only applies to an actually committed, visible still. */
final class StillChangePolicy {
    private StillChangePolicy() {}
    static boolean allow(boolean differentMedia,long displayedPlayId,long committedPlayId,boolean visibleStill) {
        return differentMedia || !visibleStill || committedPlayId<=0 || displayedPlayId!=committedPlayId;
    }
}
