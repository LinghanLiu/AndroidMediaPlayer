package io.github.linghanliu.player;
import android.content.Context;import android.view.*;import android.os.SystemClock;
public class FirstLayoutProbe {
 static void must(boolean b,String t){if(!b)throw new AssertionError(t);System.out.println("PASS "+t);}
 public static void main(String[] args){
  Context c=new Context();SurfaceView v=new SurfaceView(c);V1StillSurface s=new V1StillSurface(c);V1SurfacePreview p=new V1SurfacePreview();
  V1Crossfade effect=new V1Crossfade(c,v,s,p,new View(c));
  must(effect.plane.getVisibility()==View.INVISIBLE && effect.plane.importance==View.IMPORTANT_FOR_ACCESSIBILITY_NO && !effect.plane.clickable,"first plane invisible, non-clickable, excluded from accessibility");
  s.layoutExact(1920,1080);effect.plane.layoutExact(1920,1080);effect.setForeground(true);
  must(effect.plane.getWidth()==1920 && effect.plane.getHeight()==1080,"first hidden plane participates in MATCH_PARENT layout");
  effect.capture(new PlaybackController.Snapshot(), f->{must(f!=null && f.bounds.width==1920 && f.bounds.height==1080,"first exact PixelCopy dispatch with measured viewport");effect.arm(1,f);});
  must(effect.plane.getVisibility()==View.VISIBLE && p.active,"armed plane is shown only while a frame is owned");
  effect.cut();effect.plane.layoutExact(1920,1200);s.layoutExact(1920,1200);
  must(effect.plane.getVisibility()==View.INVISIBLE && effect.plane.getHeight()==1200 && !p.active,"after clear invisible plane continues re-layout and preview inactive");
  SystemClock.now+=200;
  effect.capture(new PlaybackController.Snapshot(), f->{must(f!=null && f.bounds.height==1200,"capture after clear uses updated exact dimensions, not old bounds");f.recycle();});
  must(PixelCopy.n==2,"both initially hidden and cleared states capture exactly once");
 }
}