package io.github.linghanliu.player;
import android.content.Context;
import android.graphics.*;
import android.os.*;
import android.util.Log;
import android.view.View;
public class WarmProbe {
 static void ok(boolean b,String note){if(!b)throw new AssertionError(note);System.out.println("PASS "+note);}
 static boolean line(String id,String note){return Log.lines.stream().anyMatch(s->s.contains("attempt="+id+" ")&&s.contains(note));}
 public static void main(String[] args){
  Context c=new Context();View curtain=new View(c);V1SurfacePreview preview=new V1SurfacePreview();
  V1Crossfade f=new V1Crossfade(c,new V1StillSurface(c),preview,curtain); f.plane.layoutExact(1920,1080);f.setForeground(true);
  f.requestTransparentWarm(20,"request");ok(f.plane.isShown()&&!preview.active&&curtain.isShown(),"warm exposes only shared plane; no preview/curtain change");
  Canvas canvas=new Canvas();f.plane.onDraw(canvas);
  ok(canvas.draw.size()==1&&canvas.draw.get(0)[0]==0&&line("20","onDraw hardware=true"),"actual Plane onDraw emits an exactly zero ARGB SRC_OVER op");
  f.onVideoFirstFrame(20);ok(line("20","firstOrder=draw-before-video"),"draw precedes first valid video dispatch");
  Handler.advance(34);ok(!f.plane.isShown()&&line("20","finished reason=drawn"),"warm cleanup is bounded and keeps no pixels");
  f.requestTransparentWarm(21,"prepared");f.onVideoFirstFrame(21);
  ok(line("21","draw-not-yet-observed"),"video start is not delayed if draw has not happened");
  f.plane.onDraw(new Canvas());ok(line("21","video-before-draw"),"late draw is reported in correct order");
  f.cut();f.requestTransparentWarm(22,"request");Handler.advance(350);
  ok(line("22","reason=deadline observedDraw=false")&&!f.plane.isShown(),"no draw timeout does not leave the plane active");
  f.requestTransparentWarm(23,"request");f.arm(24,new V1StillSurface.PostedFrame(new Bitmap(),1920,1080,false),true);
  Handler.advance(360);
  ok(!line("24","requested")&&f.plane.isShown()&&preview.active,"replacement cancels warm but never hides a real overlay");
  f.requestTransparentWarm(24,"request");ok(!line("24","requested"),"no warm hijack when real image-to-video overlay already armed");
 }
}
