package io.github.linghanliu.player;
import android.content.Context;
import android.graphics.Bitmap;
import android.os.Handler;
import android.view.View;
public class FadeDurationProbe {
 static void ok(boolean v,String s){if(!v)throw new AssertionError(s);System.out.println("PASS "+s);}
 public static void main(String[] args) {
  Context c=new Context(); V1MediaReveal layer=new V1MediaReveal(c);
  V1Crossfade f=new V1Crossfade(c,new V1StillSurface(c),new V1SurfacePreview(),new View(c),layer);
  layer.layoutExact(1920,1080);f.plane.layoutExact(1920,1080);f.setForeground(true);
  Bitmap image=new Bitmap();int[] n={0};Runnable ready=()->n[0]++,no=()->{throw new AssertionError("unexpected fallback");};
  ok(!f.revealStill(image,false,0,ready,no) && !layer.isShown() && layer.posts==0,"OFF: no RGBA layer, no canvas allocation");
  f.arm(1,new V1StillSurface.PostedFrame(image,1920,1080,false),true,0);
  ok(!f.plane.isShown(),"OFF: no old still Plane rendered");
  java.util.concurrent.atomic.AtomicInteger settings=new java.util.concurrent.atomic.AtomicInteger(400);
  ok(f.revealStill(image,false,settings.get(),ready,no),"FAST starts with 400ms job snapshot");
  layer.valid=true;layer.surfaceChanged(layer.getHolder(),1,1920,1080);Handler.advance(0);
  settings.set(1000);
  Handler.advance(200);
  ok(layer.last.draw.get(3)[4]==128 && n[0]==0,"edit to slow does not change 200ms half of ongoing fast");
  Handler.advance(200);Handler.advance(34);
  ok(n[0]==1 && layer.last.draw.get(3)[4]==255,"fast completes around 400ms despite new control value");
  f.cut();layer.valid=false;
  ok(f.revealStill(image,false,settings.get(),ready,no),"next transition consumes latest 1000ms");
  layer.valid=true;layer.surfaceChanged(layer.getHolder(),1,1920,1080);Handler.advance(0);
  Handler.advance(400);
  ok(layer.last.draw.get(3)[4]==102 && n[0]==1,"slow is still 40 percent at 400ms");
  f.cut();Handler.advance(1300);
  ok(n[0]==1 && !layer.isShown(),"stop or replacement cancels an in-flight duration snapshot");
 }
}
