package android.view;
import android.content.Context;import android.graphics.Canvas;
public class SurfaceView extends View {
 public boolean valid, mediaOverlay;
 public Canvas last;
 public int format,posts;
 private final SurfaceHolder h=new SurfaceHolder(){
 public Surface getSurface(){return new Surface(){@Override public boolean isValid(){return valid;}};} public Canvas lockCanvas(){return new Canvas();}
 public void unlockCanvasAndPost(Canvas c){last=c;posts++;}public void addCallback(Callback c){}public void setFormat(int n){format=n;}
 };
 public SurfaceView(Context c){super(c);} public void setZOrderMediaOverlay(boolean a){mediaOverlay=a;}public SurfaceHolder getHolder(){return h;}
}
