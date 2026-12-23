package android.os;
public final class Handler {
  public static final java.util.ArrayDeque<Runnable> queue=new java.util.ArrayDeque<>();
  public Handler(Looper l){}
  public boolean post(Runnable r){queue.addLast(r);return true;}
  public boolean postDelayed(Runnable r,long t){return true;}
  public void removeCallbacksAndMessages(Object key){}
  public static void drain(){for(int i=0;!queue.isEmpty();i++){if(i>1000)throw new AssertionError("runaway queue");queue.removeFirst().run();}}
}
