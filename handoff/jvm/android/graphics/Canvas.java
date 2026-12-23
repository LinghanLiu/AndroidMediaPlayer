package android.graphics;
public class Canvas {
 public final java.util.List<int[]> draw=new java.util.ArrayList<>();
 public Canvas(){} public Canvas(Bitmap b){}
 public void drawColor(int color,PorterDuff.Mode m){draw.add(new int[]{color});} public boolean isHardwareAccelerated(){return true;} public int getWidth(){return 1920;} public int getHeight(){return 1080;}
 public void drawColor(int color){ draw.add(new int[]{-1}); }
 public void drawBitmap(Bitmap b,Rect a,RectF r,Paint p){ drawRect(r.left,r.top,r.right,r.bottom,p==null?new Paint():p); }
 public void drawRect(float l,float t,float r,float b,Paint p){draw.add(new int[]{(int)l,(int)t,(int)r,(int)b,p.a});}
}
