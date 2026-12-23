import androidmediaplayer.playlist.PlaylistPolicy;
import static androidmediaplayer.playlist.PlaylistPolicy.*;
import java.util.*;
public class EntryPolicyProbe {
 static void verify(boolean v,String t){if(!v)throw new AssertionError(t);System.out.println("PASS "+t);}
 public static void main(String[] args){
  List<Entry> list=Arrays.asList(new Entry("still",Media.STILL_IMAGE),new Entry("video",Media.VIDEO),new Entry("audio",Media.AUDIO));
  Config c=new Config(list,Mode.LIST,Collections.emptyMap());
  Transition auto=PlaylistPolicy.naturalEnd(c,"still"),manual=PlaylistPolicy.jump(c,"video");
  verify(auto.action==Action.START && "video".equals(auto.targetId),"actual list EOF selects video START");
  verify(manual.action==auto.action && manual.targetId.equals(auto.targetId),"manual play selects same transition target");
  verify(PlaylistPolicy.naturalEnd(new Config(list,Mode.SINGLE,Collections.emptyMap()),"still").action==Action.HOLD,"single still keeps existing hold");
  verify(PlaylistPolicy.naturalEnd(new Config(list,Mode.ON_DEMAND,Collections.emptyMap()),"still").action==Action.STOP,"onDemand remains stop");
 }
}
