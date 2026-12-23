package io.github.linghanliu.player;
import android.content.Context;
import android.os.*;
import android.util.Log;
import android.view.View;
import static io.github.linghanliu.player.PlaybackController.*;
public class GateProbe {
 static V1Crossfade f;
 static void ok(boolean b,String label){if(!b)throw new AssertionError(label);System.out.println("PASS "+label);}
 static void evt(long id, EventType type,String kind,boolean ready){
  Snapshot s=new Snapshot();s.playId=id;s.mediaKind=kind;s.phase=type==EventType.ERROR?Phase.ERROR:Phase.PLAYING;
  s.videoOutputReady=ready && "video".equals(kind);s.imageOutputReady=ready && "image".equals(kind);
  Event e=new Event();e.snapshot=s;e.type=type; f.observe(e);
 }
 static void arm(long id,boolean v){f.arm(id,new V1StillSurface.PostedFrame(new android.graphics.Bitmap(),1920,1080,false),v,1000);}
 static boolean visible(){return f.plane.getVisibility()==View.VISIBLE;}
 public static void main(String[] a){
  Context c=new Context();f=new V1Crossfade(c,new V1StillSurface(c),new V1SurfacePreview(),new View(c),new V1MediaReveal(c));
  f.plane.layoutExact(1920,1080);f.setForeground(true);
  arm(10,true);evt(10,EventType.PREPARED,"video",true); Handler.advance(100);
  ok(visible()&&Log.fades==0,"onPrepared cannot start video fade");
  evt(10,EventType.PLAYING,"video",true);f.onVideoFirstFrame(9);evt(10,EventType.PLAYING,"video",true);Handler.advance(100);
  ok(visible()&&Log.fades==0,"ready flag alone and stale generation ignored");
  f.onVideoFirstFrame(10);evt(10,EventType.PLAYING,"video",true);Handler.advance(33);
  ok(Log.fades==0,"compositor settle waits after first-frame gate");
  Handler.advance(1);ok(Log.fades==1,"current actual first-frame + PLAYING starts fade");
  f.onVideoFirstFrame(10);evt(10,EventType.PLAYING,"video",true);Handler.advance(90);
  ok(Log.fades==1,"duplicate callback and event cannot restart fade");
  arm(11,true);evt(11,EventType.PREPARED,"audio",false);ok(!visible(),"audio-only falls back without fade");
  arm(12,true);evt(12,EventType.ERROR,"video",false);ok(!visible(),"error immediately clears overlay");
  arm(13,true);f.onVideoFirstFrame(13);evt(13,EventType.PLAYING,"video",true);evt(13,EventType.STOPPED,"video",true);Handler.advance(100);
  ok(!visible()&&Log.fades==1,"stop cancels already scheduled fade");
  arm(14,true);f.onVideoFirstFrame(14);evt(14,EventType.PLAYING,"video",true);f.arm(15,null,true,1000);Handler.advance(100);
  ok(!visible()&&Log.fades==1,"rapid replacement cancels old transition");
  arm(16,true);f.onVideoSurfaceLost();ok(!visible(),"incoming Surface lost");
  arm(17,true);Handler.advance(2500);f.onVideoFirstFrame(17);evt(17,EventType.PLAYING,"video",true);
  ok(!visible()&&Log.fades==1,"deadline cuts and late callback cannot rearm");
  arm(18,true);SystemClock.now+=2500;f.onVideoFirstFrame(18);evt(18,EventType.PLAYING,"video",true);
  ok(!visible()&&Log.fades==1,"absolute deadline if timer has not been dispatched");
  arm(19,false);evt(19,EventType.PLAYING,"image",true);Handler.advance(34);
  ok(visible()&&Log.fades==2,"existing image to image still starts normally");
 }
}
