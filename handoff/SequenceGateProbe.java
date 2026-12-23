package io.github.linghanliu.player;
import static androidmediaplayer.playlist.PlaylistPolicy.*;
import java.util.*;
public final class SequenceGateProbe {
 static void ok(boolean v,String s){if(!v)throw new AssertionError(s);System.out.println("PASS "+s);}
 /** C20.1 had a single rendered flag and did not clear the early audio-only guess after real video output. */
 static boolean oldGate(boolean rendered,boolean videoPresent,boolean audioOnly){return rendered&&videoPresent&&!audioOnly;}
 static final class PlaybackGate {
  final VideoOutputProof proof=new VideoOutputProof();
  long gen;Object nativePlayer,surface;
  boolean audioOnly,videoPresent,rendered;
  void start(long next,Object p,Object s,boolean audioGuess){gen=next;nativePlayer=p;surface=s;audioOnly=audioGuess;videoPresent=false;rendered=false;proof.clear();}
  void videoFrame(long id,Object p){ // playback controller callback polarity and exact active-generation guard
   if(id!=gen||p!=nativePlayer||surface==null)return;
   proof.record(gen,p,surface);audioOnly=false;videoPresent=true;rendered=true;
  }
  void audioFrame(){rendered=audioOnly;}
  void bind(Object s){if(s!=surface)proof.invalidateBinding(gen);surface=s;}
  boolean eligible(){return rendered&&videoPresent&&!audioOnly&&proof.matches(gen,nativePlayer,surface);}
 }
 public static void main(String[] args){
  Object first=new Object(),second=new Object(),sameHolder=new Object(),nextHolder=new Object();
  PlaybackGate t=new PlaybackGate();
  t.start(1,first,sameHolder,false);t.videoFrame(1,first);
  ok(t.eligible(),"video1 has proof under first generation");
  t.start(2,second,sameHolder,true);t.audioFrame();
  ok(!t.eligible(),"video2 early audio-only submission not falsely armed, even on reused holder");
  t.videoFrame(1,first);
  ok(!t.eligible(),"late video1 callback cannot arm video2 to image");
  ok(!oldGate(true,true,true),"old red: valid video2 frame but sticky early audio-only would block");
  t.videoFrame(2,second);
  ok(t.eligible(),"new green: current video2 concrete frame supersedes early audio-only and can arm image transition");
  t.bind(sameHolder);ok(t.eligible(),"identical surface still qualifies");
  t.bind(null);t.bind(nextHolder);
  ok(!t.eligible(),"surface lost/rebound invalidates proof until a fresh current video signal");
  t.videoFrame(2,second);ok(!t.eligible(),"callback lacks binding token; rebound surface in same generation stays fail-closed");
  t.start(3,new Object(),nextHolder,false);t.videoFrame(3,t.nativePlayer);ok(t.eligible(),"next actual player generation can qualify on its own binding");
  ok(!StillChangePolicy.allow(false,25,25,true),"same image playing visibly remains no-replay fade");
  ok(StillChangePolicy.allow(false,26,25,false),"prior committed image does not suppress target while video2 owns playback");
  ok(StillChangePolicy.allow(false,26,25,true),"mismatched displayed generation cannot be rejected merely by committed ID");
  ok(StillChangePolicy.allow(true,25,25,true),"distinct image stays enabled");
  List<Entry> ls=Arrays.asList(new Entry("v1",Media.VIDEO),new Entry("v2",Media.VIDEO),new Entry("i",Media.STILL_IMAGE));
  Config c=new Config(ls,Mode.LIST,Collections.emptyMap());
  Transition v2=naturalEnd(c,"v1"),i=naturalEnd(c,"v2"),manual=jump(c,"i");
  ok(v2.action==Action.START && "v2".equals(v2.targetId) && i.action==Action.START && "i".equals(i.targetId),"real LIST policy chains video1-video2-image");
  ok(manual.action==i.action && manual.targetId.equals(i.targetId),"manual web choice and real EOF target same START");
 }
}
