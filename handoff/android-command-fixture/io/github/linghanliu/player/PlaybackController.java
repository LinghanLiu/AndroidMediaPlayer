package io.github.linghanliu.player;
import android.os.*;
import java.util.*;
import java.io.*;

final class PlaybackController {
    enum LoopMode {NONE,STANDARD,CONTINUOUS}
    enum Phase {IDLE,PREPARING,PLAYING,COMPLETED,STOPPED,ERROR}
    enum EventType {PREPARING,PLAYING,PAUSED,STOPPED,SEEKED,COMPLETED,VOLUME_CHANGED,BLANK_CHANGED,ERROR}
    interface Listener{void onEvent(Event e);}
    interface StillLoader{StillInput open() throws IOException;}
    static final class Snapshot {
        Phase phase=Phase.IDLE;
        long playId,positionMs,durationMs;float volume=1f;boolean blank;String mediaKind;
        LoopMode requestedLoop=LoopMode.NONE,effectiveLoop=LoopMode.NONE;
        Snapshot copy() { Snapshot q=new Snapshot();q.phase=phase;q.playId=playId;q.positionMs=positionMs;q.durationMs=durationMs;q.volume=volume;q.blank=blank;q.mediaKind=mediaKind;q.requestedLoop=requestedLoop;q.effectiveLoop=effectiveLoop;return q; }
    }
    static final class Event {
        final long commandId;final EventType type;final Snapshot snapshot;final String detail=null;
        Event(long id,EventType type,Snapshot state){commandId=id;this.type=type;snapshot=state.copy();}
    }
    static final class StillInput implements AutoCloseable {
        final AutoCloseable hold;
        StillInput(File file,String mime,AutoCloseable hold,boolean temp){this.hold=hold;}
        public void close() throws Exception {if(hold!=null)hold.close();}
    }
    private final Snapshot state=new Snapshot();
    private final Handler h=new Handler(Looper.getMainLooper());
    private final List<Listener> listeners=new ArrayList<>();
    private AutoCloseable held;
    private long count;
    int starts,stopCalls;
    void addListener(Listener p){listeners.add(p);}
    void removeListener(Listener p){listeners.remove(p);}
    Snapshot getState(){return state.copy();}
    private void emit(long id,EventType type){for(Listener l:listeners)l.onEvent(new Event(id,type,state));}
    private void release(){try{if(held!=null)held.close();held=null;}catch(Exception e){throw new AssertionError(e);}}
    private void start(long id,String kind,long duration,LoopMode loop,AutoCloseable hold){
        release();held=hold;starts++;state.playId=id;state.mediaKind=kind;state.positionMs=0;state.durationMs=duration;
        state.requestedLoop=state.effectiveLoop=loop;state.phase=Phase.PREPARING;emit(id,EventType.PREPARING);
        state.phase=Phase.PLAYING;emit(id,EventType.PLAYING);
    }
    long playOwned(String path,LoopMode loop,AutoCloseable hold) {long id=++count;h.post(()->start(id,"video",1100,loop,hold));return id;}
    long play(String path,LoopMode loop){return playOwned(path,loop,null);}
    long playStill(int ms,StillLoader loader){
        long id=++count;h.post(()->{try{start(id,"image",ms,LoopMode.NONE,loader.open());}
            catch(IOException e){state.playId=id;state.phase=Phase.ERROR;emit(id,EventType.ERROR);}});return id;
    }
    long playStillUri(String path,String mime,int ms){return playStill(ms,()->null);}
    long stop(){long id=++count;h.post(()->{
        stopCalls++;release();state.phase=Phase.STOPPED;state.positionMs=state.durationMs=0;state.mediaKind=null;emit(id,EventType.STOPPED);
    });return id;}
    void realCompletion(){
        state.phase=Phase.COMPLETED;state.positionMs=state.durationMs;emit(state.playId,EventType.COMPLETED);
    }
    void lateCompletion(long id){
        Snapshot old=state.copy();old.playId=id;old.phase=Phase.COMPLETED;
        for(Listener l:listeners)l.onEvent(new Event(id,EventType.COMPLETED,old));
    }
    void setLoopMode(LoopMode loop){state.requestedLoop=state.effectiveLoop=loop;}
    long pause(){return ++count;}
    long resume(){return ++count;}
    long seek(long position){return ++count;}
    long setVolume(float volume){return ++count;}
    long setBlank(boolean blank){return ++count;}
}