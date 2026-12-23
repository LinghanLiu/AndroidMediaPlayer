package android.view;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.SystemClock;
public class PixelCopy {
  public static final int SUCCESS=0;
  public static int n, requestMs;
  public static Listener queued;
  public interface Listener {void onPixelCopyFinished(int v);}
  public static void request(SurfaceView view,Bitmap b,Listener l,Handler h){
    n++;
    if(requestMs==0) l.onPixelCopyFinished(0);
    else { SystemClock.now+=requestMs; queued=l; }
  }
  public static void deliver(int status) {
    Listener l=queued;queued=null;l.onPixelCopyFinished(status);
  }
}
