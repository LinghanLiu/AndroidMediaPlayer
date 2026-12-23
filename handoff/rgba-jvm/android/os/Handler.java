package android.os;
public class Handler {
 static final java.util.Map<Runnable,Long> q=new java.util.LinkedHashMap<>();
 public Handler(Looper l){}
 public boolean postDelayed(Runnable r,long n){q.put(r,SystemClock.now+n);return true;}
 public boolean post(Runnable r){return postDelayed(r,0);} public void removeCallbacks(Runnable r){q.remove(r);}
 public static void advance(long delta){SystemClock.now+=delta; for(Runnable r:new java.util.ArrayList<>(q.keySet())){
  Long when=q.get(r);if(when!=null&&when<=SystemClock.now){q.remove(r);r.run();}
 }}
}
