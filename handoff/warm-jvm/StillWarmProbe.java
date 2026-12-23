package io.github.linghanliu.player;
import android.content.Context;
import android.os.Handler;
import android.view.*;
import android.graphics.Canvas;
public class StillWarmProbe {
 static void ok(boolean b,String x){if(!b)throw new AssertionError(x);System.out.println("PASS "+x);}
 public static void main(String[] a){
   Context c=new Context();V1StillSurface s=new V1StillSurface(c);View curtain=new View(c); V1StillWarm w=new V1StillWarm(s,curtain);
   int[] normal={0},blocked={0};java.util.function.Consumer<Boolean> finish=ok->{if(ok)normal[0]++;else blocked[0]++;};
   s.setDiagnosticWarm(w);w.setForeground(true);
   curtain.setVisibility(View.GONE);ok(!w.request(finish)&&s.posts==0,"requires existing visible black preparation curtain");
   curtain.setVisibility(View.VISIBLE);ok(w.request(finish)&&s.posts==0,"show only still view then wait for actual creation");
   s.valid=true;s.surfaceCreated(s.getHolder());Handler.advance(0);
   ok(s.posts==1&&normal[0]==0&&!w.safeForVideo(),"exactly one real application black post; native still gated");
   Handler.advance(34);ok(s.getVisibility()==View.INVISIBLE&&normal[0]==0,"hide then await actual destruction");
   s.valid=false;s.surfaceDestroyed(s.getHolder());Handler.advance(0);ok(w.safeForVideo()&&normal[0]==1,"destroyed permits native and removes opaque guard");
   ok(w.request(finish),"fresh cycle");Handler.advance(401);Handler.advance(0);
   ok(normal[0]==2&&s.posts==1&&s.getVisibility()==View.INVISIBLE,"uncreated timeout safe fallback");
   w.request(finish);s.valid=true;s.surfaceCreated(s.getHolder());Handler.advance(0);Handler.advance(401);Handler.advance(0);
   ok(blocked[0]==1&&normal[0]==2&&!w.safeForVideo(),"posted live buffer past deadline fails closed");
   s.valid=false;s.surfaceDestroyed(s.getHolder());Handler.advance(0);ok(w.safeForVideo(),"late destroyed safely removes barrier");
   w.request(finish);w.cancel();Handler.advance(401);ok(normal[0]==2&&blocked[0]==1,"Stop/cancel does not resume the superseded decoder");
   w.request(finish);s.valid=true;s.surfaceCreated(s.getHolder());curtain.setVisibility(View.GONE);Handler.advance(0);
   ok(s.posts==2,"curtain gone before draw: no buffer submitted");
   s.valid=false;s.surfaceDestroyed(s.getHolder());Handler.advance(0);ok(normal[0]==3,"no post gets normal fallback");
 }
}
