package android.os;
import java.util.*;
public class Handler {
 static long time,seq;static List<Task> q=new ArrayList<>();
 static class Task {Handler owner; Runnable r; long when,order;Task(Handler o,Runnable r,long w){owner=o;this.r=r;when=w;order=++seq;}}
 public Handler(Looper l){}
 public boolean post(Runnable r){return postDelayed(r,0);}
 public boolean postDelayed(Runnable r,long ms){q.add(new Task(this,r,time+ms));return true;}
 public void removeCallbacks(Runnable r){q.removeIf(x->x.owner==this&&x.r==r);}
 public static void elapseWithoutDispatch(long ms){time+=ms;} public static void reset(){q.clear();time=seq=0;}
 public static void advance(long ms){
   long end=time+ms;
   for(;;){Task t=q.stream().filter(x->x.when<=end).min(Comparator.comparingLong((Task x)->x.when).thenComparingLong(x->x.order)).orElse(null);
   if(t==null)break;q.remove(t);time=t.when;t.r.run();}time=end;
 }
}