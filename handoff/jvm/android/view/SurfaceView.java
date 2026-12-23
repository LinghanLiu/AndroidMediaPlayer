package android.view;
import android.content.Context;import android.graphics.Canvas;
public class SurfaceView extends View {
 private final SurfaceHolder h=new SurfaceHolder(){
 public Surface getSurface(){return new Surface();}public Canvas lockCanvas(){return new Canvas();}
 public void unlockCanvasAndPost(Canvas c){}public void addCallback(Callback c){}
 };
 public SurfaceView(Context c){super(c);} public SurfaceHolder getHolder(){return h;}
}
