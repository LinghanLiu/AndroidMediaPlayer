package io.github.linghanliu.player;
import android.content.Context;
import android.os.Handler;
import android.view.*;
public final class SurfaceCycleProbe {
 static void ok(boolean b,String label){if(!b)throw new AssertionError(label);System.out.println("PASS "+label);}
 public static void main(String[] args){
  SurfaceView v=new SurfaceView(new Context()); V1SurfaceCycle sc=new V1SurfaceCycle(v);
  int[] starts={0}; Runnable ready=()->starts[0]++;
  ok(!sc.request(ready),"no video surface cycle while background");
  sc.setForeground(true);sc.onHolderCreated();
  ok(sc.request(ready)&&starts[0]==0&&v.getVisibility()==View.INVISIBLE,"new decoder may wait; old holder is hidden");
  sc.onHolderCreated();
  ok(starts[0]==0,"created before destruction does not bind replacement");
  sc.onHolderDestroyed();
  ok(v.getVisibility()==View.INVISIBLE&&starts[0]==0,"destruction schedules show outside callback");
  Handler.advance(0);
  ok(v.getVisibility()==View.VISIBLE&&starts[0]==0,"show does not permit bind before new created");
  sc.onHolderCreated();
  ok(starts[0]==1&&v.getVisibility()==View.VISIBLE,"destruction/show/new holder allows exactly one bind");
  Handler.advance(450);sc.onHolderCreated();
  ok(starts[0]==1,"late deadline/duplicate callback do not rebind");
  sc.request(ready);Handler.advance(399);
  ok(starts[0]==1,"incomplete lifecycle waits within budget");
  Handler.advance(1);
  ok(starts[0]==2&&v.getVisibility()==View.VISIBLE,"400ms timeout restores normal binding and visibility");
  sc.request(ready);sc.onHolderDestroyed();sc.cancel();Handler.advance(700);sc.onHolderCreated();
  ok(starts[0]==2&&v.getVisibility()==View.VISIBLE,"new play/stop cancels stale wait without stale bind");
  sc.request(ready);sc.setForeground(false);
  ok(starts[0]==3&&v.getVisibility()==View.VISIBLE,"leaving foreground releases diagnostic wait with ordinary fallback");
  sc.setForeground(true);sc.request(ready);sc.close();Handler.advance(450);
  ok(starts[0]==3&&!sc.request(ready),"close removes timers and refuses future experiment");
 }
}
