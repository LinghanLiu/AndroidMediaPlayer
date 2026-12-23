package android.view;
import android.content.Context;import android.graphics.Canvas;
public class SurfaceView extends View {
 public boolean valid; public int posts;
 private final SurfaceHolder h=new SurfaceHolder(){
 public Surface getSurface(){return new Surface(){@Override public boolean isValid(){return valid;}};}
 public Canvas lockCanvas(){return new Canvas();}
 public void unlockCanvasAndPost(Canvas c){if(c.draw.size()==1&&c.draw.get(0)[0]==-1)posts++;}
 public void addCallback(Callback c){}
 };
 public SurfaceView(Context c){super(c);} public SurfaceHolder getHolder(){return h;}
}
