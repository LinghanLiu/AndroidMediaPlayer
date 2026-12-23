package io.github.linghanliu.player;
import android.content.Context;
import android.graphics.Bitmap;
import android.os.Handler;
import android.view.View;
public class RgbaSurfaceProbe {
 static void ok(boolean v,String s){if(!v)throw new AssertionError(s);System.out.println("PASS "+s);}
 public static void main(String[] a){
  Context c=new Context();V1MediaReveal v=new V1MediaReveal(c);Bitmap img=new Bitmap();
  int[] opaque={0},failed={0};Runnable yes=()->opaque[0]++,no=()->failed[0]++;
  ok(v.mediaOverlay&&v.format==-3&&!v.isShown()&&!v.clickable,"pre-attach TRANSLUCENT media overlay and noninteractive");
  v.layoutExact(3840,2160);ok(!v.start(img,false,1000,yes,no),"4K viewport does not allocate or upscale");
  v.layoutExact(1920,1080);ok(v.start(img,false,1000,yes,no)&&v.posts==0,"wait on actual alpha-format holder");
  v.valid=true;v.surfaceChanged(v.getHolder(),1,1920,1080);Handler.advance(0);
  ok(v.posts==1&&v.last.draw.size()==1&&v.last.draw.get(0)[0]==-99&&v.last.draw.get(0)[1]==0,"first real RGBA buffer is CLEAR only");
  Handler.advance(500);
  ok(v.posts==2&&v.last.draw.size()==4&&v.last.draw.get(0)[0]==-99&&v.last.draw.get(1)[4]==128&&v.last.draw.get(3)[4]==128,
    "50 percent real buffer uses matching alpha once per disjoint content/bars");
  ok(opaque[0]==0,"no release while video must remain under the transparent layer");
  Handler.advance(500);ok(v.last.draw.get(3)[4]==255&&opaque[0]==0,"fully opaque submitted, settle before decoder release");
  Handler.advance(34);ok(opaque[0]==1&&v.isShown(),"opaque handoff callback does not remove cover early");
  v.cut();ok(!v.isShown(),"ordinary still/explicit cut hides overlay");
  v.valid=false;v.start(img,false,1000,yes,no); Handler.advance(170);
  ok(failed[0]==1&&!v.isShown(),"creation timeout releases overlay via fallback");
  v.start(img,false,1000,yes,no);v.valid=true;v.surfaceChanged(v.getHolder(),2,1920,1080);Handler.advance(0);
  ok(failed[0]==2&&!v.isShown(),"non-alpha format safely hard cuts");
  v.valid=false;v.start(img,false,1000,yes,no);v.valid=true;v.surfaceChanged(v.getHolder(),1,1920,1080);Handler.advance(0);v.cut();
  Handler.advance(1600);ok(opaque[0]==1&&failed[0]==2,"rapid/Stop cut cancels stale render and release");
  ok(V1MediaReveal.opacity(0,1000)==0&&V1MediaReveal.opacity(500,1000)==128&&V1MediaReveal.opacity(1000,1000)==255,"elapsed opacity clamps deterministically");
 }
}
