package android.graphics;
public class Bitmap {
 public enum Config { ARGB_8888, RGBA_F16 }
 public int width=1920,height=800; public boolean alpha;
 public boolean hasAlpha(){return alpha;}
 public void setHasAlpha(boolean v){alpha=v;}
 public int getWidth(){return width;} public int getHeight(){return height;}
 public Config getConfig(){return Config.ARGB_8888;} public ColorSpace getColorSpace(){return null;}
 public void recycle(){} public boolean isRecycled(){return false;}
 public static boolean fail;
 public static Bitmap createBitmap(int x,int y,Config c){if(fail)throw new OutOfMemoryError();Bitmap b=new Bitmap();b.width=x;b.height=y;return b;}
 public static Bitmap createBitmap(int x,int y,Config c,boolean a,ColorSpace s){Bitmap b=createBitmap(x,y,c);b.alpha=a;return b;}
 public int getAllocationByteCount(){return width*height*4;}
}
