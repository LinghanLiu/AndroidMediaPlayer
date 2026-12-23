package io.github.linghanliu.player;
import android.graphics.Canvas;
import android.graphics.Paint;
class V1StillSurface {
 static class PostedFrame { PostedFrame(){} PostedFrame(android.graphics.Bitmap im,int w,int h,boolean fill){} boolean matches(int w,int h){return w==1920&&h==1080;} void draw(Canvas c,Paint p){} }
 PostedFrame retainForTransition(int w,int h){return new PostedFrame();}
}
