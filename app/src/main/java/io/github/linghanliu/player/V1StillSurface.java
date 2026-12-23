package io.github.linghanliu.player;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;

/** Separate still compositor. It never routes a video decoder or buffer through Canvas. Main thread only. */
final class V1StillSurface extends SurfaceView implements SurfaceHolder.Callback {
    private final Paint paint=new Paint(Paint.FILTER_BITMAP_FLAG);
    private Bitmap bitmap;
    private Runnable framePosted, surfaceChanged;
    private boolean posted;

    V1StillSurface(Context context) {
        super(context);
        setVisibility(View.INVISIBLE);
        getHolder().addCallback(this);
    }
    void setSurfaceChanged(Runnable callback) { surfaceChanged=callback; }
    void present(Bitmap next,Runnable postedCallback) {
        bitmap=next;
        framePosted=postedCallback;
        posted=false;
        setVisibility(next==null?View.INVISIBLE:View.VISIBLE);
        drawStill();
    }
    @Override public void surfaceCreated(SurfaceHolder holder) {
        posted=false; changed(); drawStill();
    }
    @Override public void surfaceChanged(SurfaceHolder holder,int format,int w,int h) {
        posted=false; changed(); drawStill();
    }
    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        posted=false; changed();
    }
    private void changed() { if(surfaceChanged!=null) surfaceChanged.run(); }
    private void drawStill() {
        if(bitmap==null || !getHolder().getSurface().isValid()) return;
        Canvas canvas=null;
        boolean drawn=false;
        try {
            canvas=getHolder().lockCanvas();
            if(canvas==null || canvas.getWidth()<=0 || canvas.getHeight()<=0) return;
            canvas.drawColor(Color.BLACK);
            float scale=Math.min(canvas.getWidth()/(float)bitmap.getWidth(),canvas.getHeight()/(float)bitmap.getHeight());
            float w=bitmap.getWidth()*scale,h=bitmap.getHeight()*scale;
            float x=(canvas.getWidth()-w)*0.5f,y=(canvas.getHeight()-h)*0.5f;
            canvas.drawBitmap(bitmap,null,new RectF(x,y,x+w,y+h),paint);
            drawn=true;
        } catch(RuntimeException unavailable) { drawn=false; }
        finally {
            if(canvas!=null) {
                try {getHolder().unlockCanvasAndPost(canvas);}
                catch(RuntimeException unavailable) {drawn=false;}
            }
        }
        if(drawn && !posted) {
            posted=true;
            if(framePosted!=null) framePosted.run();
        }
    }
}