package io.github.linghanliu.player;
import android.content.Context;
import android.os.Handler;
import android.view.View;
public final class RevealProbe {
 static void ok(boolean v,String s){if(!v)throw new AssertionError(s);System.out.println("PASS "+s);}
 public static void main(String[] args){
  Context c=new Context();V1SurfacePreview p=new V1SurfacePreview();
  V1Crossfade f=new V1Crossfade(c,new V1StillSurface(c),p,new View(c));
  int[] opaque={0};
  ok(!f.revealStill(new android.graphics.Bitmap(),false,()->opaque[0]++),"background/unmeasured skips reveal");
  f.plane.layoutExact(1920,1080);f.setForeground(true);
  ok(f.revealStill(new android.graphics.Bitmap(),false,()->opaque[0]++) && f.plane.getAlpha()==1f && f.plane.revealAlpha==0 && p.active,"incoming bitmap overlay initially transparent");
  Handler.advance(500);
  ok(Math.abs(f.plane.revealAlpha-128)<2 && opaque[0]==0,"half blend leaves old video ownership in place");
  Handler.advance(500);
  ok(f.plane.revealAlpha==255 && opaque[0]==0,"opaque gets a compositor settle before release");
  Handler.advance(34);
  ok(opaque[0]==1 && f.plane.getVisibility()==View.VISIBLE,"release callback fires once, opaque overlay stays");
  f.stillSurfacePosted();
  Handler.advance(33);
  ok(f.plane.getVisibility()==View.VISIBLE,"still Surface post gets settle while still covered");
  Handler.advance(1);
  ok(!p.active && f.plane.getVisibility()==View.INVISIBLE,"normal still Surface then replaces overlay");
  f.revealStill(new android.graphics.Bitmap(),false,()->opaque[0]++);Handler.advance(500);f.cut();Handler.advance(600);
  ok(opaque[0]==1 && !p.active,"stop/replacement kills old reveal callback");
  f.revealStill(new android.graphics.Bitmap(),false,()->opaque[0]++);f.plane.layoutExact(1280,720);Handler.advance(1200);
  ok(opaque[0]==1 && !p.active,"resize cancels stale geometry");
  f.revealStill(new android.graphics.Bitmap(),false,()->opaque[0]++);f.setForeground(false);Handler.advance(1200);
  ok(opaque[0]==1 && !p.active,"background cancels reveal callback");
 }
}
