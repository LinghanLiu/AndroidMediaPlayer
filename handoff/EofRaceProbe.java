package io.github.linghanliu.player;
import static androidmediaplayer.playlist.PlaylistPolicy.*;
import java.util.*;

public class EofRaceProbe {
 static final long OLD=10, NEXT=11, FINAL=12;
 static void ok(boolean v,String label){if(!v)throw new AssertionError(label);System.out.println("PASS "+label);}
 static Config list(Mode m){return new Config(Arrays.asList(new Entry("v",Media.VIDEO),new Entry("i",Media.STILL_IMAGE)),m,Collections.emptyMap());}
 static final class Owner {
  final DeferredPlaybackEof eof=new DeferredPlaybackEof();
  final Queue<Long> q=new ArrayDeque<>();
  long reported=OLD, command=OLD;
  boolean done,pending,stopped;
  int actions;
  final Mode mode;
  Action last=Action.NONE;
  Owner(Mode mode){this.mode=mode;}
  void stage(long id){pending=true;command=id;eof.start();stopped=false;}
  void complete(){done=true;if(pending && command!=reported) eof.defer(reported); else q.add(reported);}
  void fail(){pending=false;command=reported;if(eof.recover(reported,done)) q.add(reported);}
  void commit(){pending=false;reported=command;done=false;eof.committed();}
  void stop(){pending=false;eof.stop();stopped=true;}
  void drain(){
   while(!q.isEmpty()){
    long id=q.remove();
    if(!done || id!=reported) continue;
    if(pending && id!=command){eof.defer(id);continue;}
    if(id!=command || pending || !eof.claim(id)) continue;
    actions++;last=naturalEnd(list(mode),"v").action;
    if(last==Action.STOP)stop();
   }
  }
 }
 public static void main(String[] args){
  Owner a=new Owner(Mode.LIST);a.stage(NEXT);a.complete();a.fail();a.drain();
  ok(a.actions==1 && a.last==Action.START,"stage-first video EOF then image timeout replays LIST advance once");
  Owner b=new Owner(Mode.ON_DEMAND);b.stage(NEXT);b.complete();b.complete();b.fail();b.fail();b.drain();
  ok(b.actions==1 && b.stopped && b.last==Action.STOP,"duplicate old EOF plus failed stage performs ON_DEMAND Stop once");
  Owner c=new Owner(Mode.LIST);c.complete();c.stage(NEXT);c.drain();c.fail();c.drain();
  ok(c.actions==1 && c.last==Action.START,"queued EOF overtaken by manual stage is saved then recovered");
  Owner d=new Owner(Mode.LIST);d.complete();d.drain();d.stage(NEXT);d.fail();d.drain();
  ok(d.actions==1,"failure of the image selected by the EOF does not replay the same failed target");
  Owner e=new Owner(Mode.LIST);e.stage(NEXT);e.complete();e.fail();e.stop();e.drain();
  ok(e.actions==0 && e.stopped,"explicit Stop defeats already-queued recovery before native Stop reports");
  Owner f=new Owner(Mode.LIST);f.stage(NEXT);f.complete();f.fail();f.stage(FINAL);f.drain();f.commit();f.drain();
  ok(f.actions==0 && f.reported==FINAL,"rapid replacement commit defeats old EOF recovery");
  Owner g=new Owner(Mode.LIST);g.stage(NEXT);g.complete();g.stage(FINAL);g.fail();g.drain();
  ok(g.actions==1,"rapid staged replacement also failing recovers true prior EOF once");
  Owner h=new Owner(Mode.LIST);h.stage(NEXT);h.fail();h.drain();
  ok(h.actions==0,"preparation failure during still-playing old video never fabricates EOF");
 }
}
