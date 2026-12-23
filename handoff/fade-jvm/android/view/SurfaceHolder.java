package android.view;
import android.graphics.Canvas;
public interface SurfaceHolder {
 Surface getSurface(); Canvas lockCanvas(); void unlockCanvasAndPost(Canvas c); void addCallback(Callback c); void setFormat(int n);
 interface Callback { void surfaceCreated(SurfaceHolder h); void surfaceChanged(SurfaceHolder h,int f,int w,int n); void surfaceDestroyed(SurfaceHolder h); }
 class Surface {public boolean isValid(){return true;}}
}
