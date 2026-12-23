import static androidmediaplayer.playlist.PlaylistPolicy.*;
import java.util.*;
public class C20EntryProbe {
 static void check(boolean ok,String s){if(!ok)throw new AssertionError(s);System.out.println("PASS "+s);}
 static Config cfg(Mode m){return new Config(Arrays.asList(new Entry("v",Media.VIDEO),new Entry("i",Media.STILL_IMAGE)),m,Collections.emptyMap());}
 public static void main(String[] args){
  Transition a=naturalEnd(cfg(Mode.LIST),"v"), b=jump(cfg(Mode.LIST),"i");
  check(a.action==Action.START && a.targetId.equals("i"),"actual video natural EOF advances to still");
  check(b.action==a.action && b.targetId.equals(a.targetId),"manual still requests same policy START");
  check(naturalEnd(cfg(Mode.SINGLE),"v").action==Action.REPEAT_CONTINUOUS,"single video repeat remains");
  check(naturalEnd(cfg(Mode.ON_DEMAND),"v").action==Action.STOP,"onDemand video still stops");
 }
}
