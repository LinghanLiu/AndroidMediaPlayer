package io.github.linghanliu.player;
import android.os.Handler;
import android.os.Looper;
import java.util.ArrayList;
final class PlaybackController {
 enum LoopMode { NONE, STANDARD, CONTINUOUS }
 enum Phase { IDLE, PREPARING, PREPARED, STARTING, PLAYING, PAUSED, STOPPED, COMPLETED, ERROR }
 enum EventType { ACCEPTED, PREPARING, PREPARED, PLAYING, PAUSED, STOPPED, SEEKED, COMPLETED, VOLUME_CHANGED, BLANK_CHANGED, LOOP_CHANGED, ERROR }
 static final class Snapshot {
     Phase phase=Phase.IDLE; long playId,positionMs,durationMs; float volume=1;
     boolean blank; LoopMode requestedLoop=LoopMode.NONE,effectiveLoop=LoopMode.NONE;
 }
 interface Listener{void onEvent(Event e);}
 static final class Event {
  long commandId; EventType type; Snapshot snapshot; String detail;
  Event(long id,EventType t,Snapshot s){commandId=id;type=t;snapshot=s;}
 }
 final Handler h=new Handler(Looper.getMainLooper());
 final Snapshot s=new Snapshot();
 final ArrayList<Listener> listeners=new ArrayList<>();
 long next; int plays;
 void addListener(Listener x){listeners.add(x);}
 void removeListener(Listener x){listeners.remove(x);}
 Snapshot getState(){return s;}
 void emit(long id,EventType t){for(Listener l:new ArrayList<>(listeners))l.onEvent(new Event(id,t,s));}
 long play(String path,LoopMode m){long id=++next; h.post(()->{plays++;s.playId=id;s.phase=Phase.PREPARING; setMode(m);emit(id,EventType.ACCEPTED);emit(id,EventType.PREPARING);
   h.post(()->{if(s.playId!=id || s.phase!=Phase.PREPARING)return;s.phase=Phase.PLAYING;emit(id,EventType.PLAYING);});});return id;}
 private void setMode(LoopMode m){s.requestedLoop=m;s.effectiveLoop=m==LoopMode.CONTINUOUS?LoopMode.STANDARD:m;}
 long setLoopMode(LoopMode m){long n=++next;h.post(()->{setMode(m);emit(n,EventType.LOOP_CHANGED);});return n;}
 long stop(){long n=++next;h.post(()->{s.phase=Phase.STOPPED;emit(n,EventType.STOPPED);});return n;}
 long pause(){long n=++next;h.post(()->{s.phase=Phase.PAUSED;emit(n,EventType.PAUSED);});return n;}
 long resume(){long n=++next;h.post(()->{s.phase=Phase.PLAYING;emit(n,EventType.PLAYING);});return n;}
 long seek(long x){long n=++next;h.post(()->{s.positionMs=x;emit(n,EventType.SEEKED);});return n;}
 long setVolume(float f){long n=++next;h.post(()->{s.volume=f;emit(n,EventType.VOLUME_CHANGED);});return n;}
 long setBlank(boolean x){long n=++next;h.post(()->{s.blank=x;emit(n,EventType.BLANK_CHANGED);});return n;}
 void eof(){s.phase=Phase.COMPLETED;emit(s.playId,EventType.COMPLETED);}
}
