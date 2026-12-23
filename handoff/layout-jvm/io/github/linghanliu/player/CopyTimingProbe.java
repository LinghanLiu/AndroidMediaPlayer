package io.github.linghanliu.player;
import android.content.Context;
import android.view.*;
import android.os.SystemClock;
import android.util.Log;
public class CopyTimingProbe {
 static void must(boolean b,String t){if(!b)throw new AssertionError(t);System.out.println("PASS "+t);}
 static boolean line(String ... parts) {
   return Log.lines.stream().anyMatch(s->java.util.Arrays.stream(parts).allMatch(s::contains));
 }
 public static void main(String[] args){
   Context c=new Context(); V1StillSurface still=new V1StillSurface(c);
   V1Crossfade effect=new V1Crossfade(c,new SurfaceView(c),still,new V1SurfacePreview(),new View(c));
   still.layoutExact(1920,1080); effect.plane.layoutExact(1920,1080); effect.setForeground(true);
   PixelCopy.requestMs=230; SystemClock.now=1000;
   int[] k={0};
   effect.capture(new PlaybackController.Snapshot(), f->{if(f!=null){k[0]+=10;f.recycle();}else k[0]++;});
   must(k[0]==0 && line("copy=1 ", "target=1920x1080","submitAtMs=1000","returnedAtMs=1230","requestMs=230"),
        "blocking request segment not confused with queued callback");
   effect.cut();
   SystemClock.now=1250; PixelCopy.deliver(0);
   must(k[0]==1 && line("copy=1 ","callbackAtMs=1250","sinceSubmitMs=250","rawStatus=0","staleEpoch=true"),
        "late raw success logged despite stale epoch but frame still rejected");
   SystemClock.now=1400; PixelCopy.requestMs=5;
   effect.capture(new PlaybackController.Snapshot(), f->{if(f!=null){k[0]+=10;f.recycle();}else k[0]++;});
   SystemClock.now=1600; PixelCopy.deliver(2);
   must(k[0]==2 && line("copy=2 ", "requestMs=5") &&
        line("copy=2 ","sinceSubmitMs=200","rawStatus=2","staleEpoch=false"),
        "short submit and a later framework timeout distinguished");
   SystemClock.now=1800;
   effect.capture(new PlaybackController.Snapshot(), f->{if(f!=null){k[0]+=10;f.recycle();}else k[0]++;});
   SystemClock.now=1822; PixelCopy.deliver(0);
   must(k[0]==12 && line("copy=3 ","sinceSubmitMs=22","rawStatus=0","staleEpoch=false"),
        "on-time success still follows existing accepted exact-frame path");
 }
}
