package android.view; import android.content.Context; import android.graphics.Canvas; public class View {
public static final int VISIBLE=0,INVISIBLE=4,GONE=8,IMPORTANT_FOR_ACCESSIBILITY_NO=2;
int v,x,y;float alpha=1f;OnLayoutChangeListener li;
public int importance;public boolean clickable;public View(Context c){} public void setVisibility(int n){v=n;}public int getVisibility(){return v;}
public void setFocusable(boolean n){} public void setClickable(boolean x){clickable=x;} public boolean isAttachedToWindow(){return true;} public void setImportantForAccessibility(int n){importance=n;} public boolean isShown(){return v==0;}public void invalidate(){}public void setAlpha(float f){alpha=f;}
public interface OnLayoutChangeListener {void onLayoutChange(View v,int l,int t,int r,int b,int ol,int ot,int or,int ob);}
public void addOnLayoutChangeListener(OnLayoutChangeListener f){li=f;}public int getWidth(){return x;}public int getHeight(){return y;}
public float getScaleX(){return 1f;}public float getScaleY(){return 1f;}
public void layoutExact(int w,int h){if(v==GONE)return;int ow=x,oh=y;x=w;y=h;if(li!=null)li.onLayoutChange(this,0,0,w,h,0,0,ow,oh);}
public float getAlpha(){return alpha;} public void postOnAnimation(Runnable r){new android.os.Handler(null).postDelayed(r,16);} public boolean removeCallbacks(Runnable r){new android.os.Handler(null).removeCallbacks(r);return true;}protected void onDraw(Canvas c){}
}