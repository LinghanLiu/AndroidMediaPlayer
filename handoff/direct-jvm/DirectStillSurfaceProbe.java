package io.github.linghanliu.player;
import android.content.Context;
import android.graphics.Bitmap;
import android.view.View;
public class DirectStillSurfaceProbe {
 static void ok(boolean v,String s){if(!v)throw new AssertionError(s);System.out.println("PASS "+s);}
 public static void main(String[] args){
  Context c=new Context();V1StillSurface s=new V1StillSurface(c);Bitmap img=new Bitmap();
  int[] notified={0};Runnable posted=()->notified[0]++;
  s.present(img,posted);
  ok(s.getVisibility()==View.VISIBLE && s.posts==0 && notified[0]==0,"show alone does not release old playback");
  s.valid=true;s.badPost=true;s.surfaceCreated(s.getHolder());
  ok(s.posts==0&&notified[0]==0,"failed unlock/post does not report image buffer");
  s.badPost=false;s.surfaceChanged(s.getHolder(),1,1920,1080);
  ok(s.posts==1&&notified[0]==1&&s.geometryReady(),"real normal still surface post announces one handoff");
  ok(s.last.draw.size()==2,"normal Surface contains black background plus original bitmap, no transition alpha");
  s.present(null,null);
  ok(s.getVisibility()==View.INVISIBLE && !s.geometryReady(),"cancel hides provisional normal still");
  s.surfaceDestroyed(s.getHolder());
  ok(notified[0]==1,"late holder destruction cannot re-notify old operation");
 }
}
