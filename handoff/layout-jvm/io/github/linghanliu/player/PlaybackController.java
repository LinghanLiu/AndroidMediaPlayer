package io.github.linghanliu.player;import java.util.function.Consumer;class PlaybackController {
interface SwitchEffects {void capture(Snapshot s,Consumer<V1Crossfade.Frame> c);void arm(long id,V1Crossfade.Frame f);void cut();}
enum Phase {ERROR,PLAYING}enum EventType{STOPPED,PLAYING}
static class Snapshot{boolean blank,imageOutputReady=true,videoOutputReady;String mediaKind="image";long playId;Phase phase;}
static class Event{Snapshot snapshot;EventType type;}
}