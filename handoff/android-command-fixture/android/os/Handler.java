package android.os;
import java.util.ArrayDeque;
public final class Handler {
    private static final ArrayDeque<Runnable> NOW=new ArrayDeque<>();
    public Handler(Looper ignored){}
    public boolean post(Runnable r){NOW.addLast(r);return true;}
    public boolean postDelayed(Runnable r,long delay){return true;} // command-deadline callbacks not advanced by this deterministic fixture
    public void removeCallbacksAndMessages(Object ignored) {NOW.clear();}
    public static void drain(){int done=0;while(!NOW.isEmpty()){if(++done>128)throw new AssertionError("uncaught handler cycle");NOW.removeFirst().run();}}
}