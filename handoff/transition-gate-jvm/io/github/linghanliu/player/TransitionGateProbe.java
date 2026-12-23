package io.github.linghanliu.player;
import android.os.Handler;
import java.lang.reflect.*;
import java.util.*;
import java.util.function.Consumer;
public final class TransitionGateProbe {
 static int passed;
 static class Effect implements PlaybackController.SwitchEffects {
   int captures,cuts,arms;long armedId;
   V1Crossfade.Frame shown;
   final List<Consumer<V1Crossfade.Frame>> pending=new ArrayList<>();
   public void capture(PlaybackController.Snapshot s,Consumer<V1Crossfade.Frame> c){ captures++;pending.add(c); }
   public void arm(long id,V1Crossfade.Frame f){arms++;armedId=id;shown=f;}
   public void cut(){cuts++;}
 }
 static class Case {
    final PlaybackController core;
    final Effect fx=new Effect();
    int starts,discards;
    Case(PlaybackController.Phase p, boolean visual) throws Exception {
       Handler.reset();core=new PlaybackController(new android.content.Context());core.setSwitchEffects(fx);
       set("phase",p);set("videoPresent",visual);set("rendered",visual);
       invoke("refresh",new Class<?>[0]);
    }
    void set(String k,Object v)throws Exception{Field f=PlaybackController.class.getDeclaredField(k);f.setAccessible(true);f.set(core,v);}
    void invoke(String k,Class<?>[] types,Object...args)throws Exception{Method m=PlaybackController.class.getDeclaredMethod(k,types);m.setAccessible(true);m.invoke(core,args);}
    void replace(long id,boolean animate)throws Exception{ Runnable onStart=()->starts++;Runnable onDiscard=()->discards++;
       invoke("replace",new Class<?>[]{long.class,boolean.class,Runnable.class,Runnable.class},id,animate,onStart,onDiscard);
    }
 }
 static void ok(boolean b,String s){if(!b)throw new AssertionError(s);passed++;System.out.println("PASS "+s);}
 public static void main(String[] args)throws Exception{
    Case c=new Case(PlaybackController.Phase.PLAYING,true);c.replace(2,true);
    ok(c.fx.captures==1&&c.starts==0,"single capture before replacement, not dual start");
    V1Crossfade.Frame frame=new V1Crossfade.Frame();c.fx.pending.get(0).accept(frame);Handler.advance(161);
    ok(c.starts==1&&c.fx.arms==1&&c.fx.shown==frame&&c.fx.armedId==2,"valid frame arms only incoming ID before single start");
    c=new Case(PlaybackController.Phase.PLAYING,true);c.replace(2,true);
    Handler.advance(159);ok(c.starts==0,"capture does not exceed one scheduled wait");
    Handler.advance(1);ok(c.starts==1&&c.fx.arms==1&&c.fx.shown==null,"160ms timeout hard-fallback and start");
    frame=new V1Crossfade.Frame();c.fx.pending.get(0).accept(frame);
    ok(frame.released==1&&c.starts==1,"late timed-out frame recycled and does not restart");
    c=new Case(PlaybackController.Phase.COMPLETED,true);c.replace(3,true);
    ok(c.fx.captures==1,"natural EOF with retained actual visual can overlap");
    c=new Case(PlaybackController.Phase.COMPLETED,true);c.replace(3,false);
    ok(c.starts==1&&c.fx.captures==0,"repeat/same-resource call skips fade");
    c=new Case(PlaybackController.Phase.PLAYING,false);c.replace(3,true);
    ok(c.starts==1&&c.fx.captures==0,"audio-only source cannot provide picture");
    c=new Case(PlaybackController.Phase.PLAYING,true);c.set("blank",true);c.invoke("refresh",new Class<?>[0]);c.replace(3,true);
    ok(c.starts==1&&c.fx.captures==0,"blank old source never captured");
    c=new Case(PlaybackController.Phase.PAUSED,true);c.replace(4,true);c.replace(5,true);
    ok(c.discards==1&&c.starts==0,"rapid switch releases superseded start ownership");
    frame=new V1Crossfade.Frame();c.fx.pending.get(0).accept(frame);
    ok(frame.released==1&&c.starts==0,"rapid switch late old frame cannot arm");
    frame=new V1Crossfade.Frame();c.fx.pending.get(1).accept(frame);
    ok(c.starts==1&&c.fx.armedId==5,"only newest request opens");
    c=new Case(PlaybackController.Phase.PLAYING,true);c.replace(3,true);c.core.stop();Handler.advance(0);
    ok(c.core.getState().phase==PlaybackController.Phase.STOPPED&&c.starts==0&&c.discards==1&&c.fx.cuts==1,"actual explicit stop cancels waiting job and clears effect");
    frame=new V1Crossfade.Frame();c.fx.pending.get(0).accept(frame);Handler.advance(161);
    ok(frame.released==1&&c.starts==0&&c.core.getState().phase==PlaybackController.Phase.STOPPED,"late pixel and timeout cannot reopen after stop");
    c=new Case(PlaybackController.Phase.PLAYING,true);c.replace(2,true);c.set("generation",99L);
    frame=new V1Crossfade.Frame();c.fx.pending.get(0).accept(frame);
    ok(frame.released==1&&c.starts==1&&c.fx.shown==null,"old-generation frame rejected but requested target can start");
    c=new Case(PlaybackController.Phase.PLAYING,true);c.replace(3,true);c.core.close();Handler.advance(0);
    ok(c.starts==0&&c.discards==1&&c.fx.cuts==1,"controller close drops pending transition/lease");
    c=new Case(PlaybackController.Phase.PLAYING,true);c.replace(9,true);
    Handler.elapseWithoutDispatch(161);
    frame=new V1Crossfade.Frame();c.fx.pending.get(0).accept(frame);
    ok(frame.released==1&&c.starts==1&&c.fx.shown==null,"callback dispatched before timeout runnable but beyond monotonic deadline is discarded");
    Handler.advance(1);
    ok(c.starts==1,"delayed timer not allowed to restart after monotonic callback rejection");
    System.out.println("PASS actual PlaybackController replacement gate "+passed+" assertions. Simulated Handler/pixels; no Android device or visual acceptance.");
 }
}