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
    private boolean posted, fill, geometryReady;
    boolean geometryReady() { return geometryReady; }

    void setFillWindow(boolean next) {
        if(fill==next) return;
        fill=next;
        geometryReady=false;
        changed();
        drawStill();
    }

    V1StillSurface(Context context) {
        super(context);
        setVisibility(View.INVISIBLE);
        getHolder().addCallback(this);
    }
    void setSurfaceChanged(Runnable callback) { surfaceChanged=callback; }
    void present(Bitmap next,Runnable postedCallback) {
        bitmap=next;
        framePosted=postedCallback;
        posted=false; geometryReady=false;
        setVisibility(next==null?View.INVISIBLE:View.VISIBLE);
        drawStill();
    }
    @Override public void surfaceCreated(SurfaceHolder holder) {
        posted=false; geometryReady=false; changed(); drawStill();
    }
    @Override public void surfaceChanged(SurfaceHolder holder,int format,int w,int h) {
        posted=false; geometryReady=false; changed(); drawStill();
    }
    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        posted=false; geometryReady=false; changed();
    }
    private void changed() { if(surfaceChanged!=null) surfaceChanged.run(); }

    /** Copy what this still surface is actually showing, including its old aspect bars. */
    Bitmap copyTransitionFrame(int sideLimit) {
        int w=getWidth(),h=getHeight();
        if(bitmap==null || !geometryReady || !isShown() || w<2 || h<2) return null;
        Bitmap result=null;
        try {
            double scale=Math.min(1d,sideLimit/(double)Math.max(w,h));
            result=Bitmap.createBitmap(Math.max(1,(int)Math.round(w*scale)),
                Math.max(1,(int)Math.round(h*scale)),Bitmap.Config.ARGB_8888);
            Canvas canvas=new Canvas(result);
            canvas.drawColor(Color.BLACK);
            DisplayGeometry.Bounds b=DisplayGeometry.fit(result.getWidth(),result.getHeight(),
                (double)bitmap.getWidth()/bitmap.getHeight(),fill);
            canvas.drawBitmap(bitmap,null,new RectF(b.left,b.top,b.left+b.width,b.top+b.height),paint);
            return result;
        } catch(RuntimeException | OutOfMemoryError unavailable) {
            if(result!=null)result.recycle();
            return null;
        }
    }
    private void drawStill() {
        if(bitmap==null || !getHolder().getSurface().isValid()) return;
        Canvas canvas=null;
        boolean drawn=false;
        try {
            canvas=getHolder().lockCanvas();
            if(canvas==null || canvas.getWidth()<=0 || canvas.getHeight()<=0) return;
            canvas.drawColor(Color.BLACK);
            DisplayGeometry.Bounds b=DisplayGeometry.fit(canvas.getWidth(),canvas.getHeight(),
                (double)bitmap.getWidth()/bitmap.getHeight(),fill);
            canvas.drawBitmap(bitmap,null,new RectF(b.left,b.top,b.left+b.width,b.top+b.height),paint);
            drawn=true;
        } catch(RuntimeException unavailable) { drawn=false; }
        finally {
            if(canvas!=null) {
                try {getHolder().unlockCanvasAndPost(canvas);}
                catch(RuntimeException unavailable) {drawn=false;}
            }
        }
        if(drawn) geometryReady=true;
        if(drawn && !posted) {
            posted=true;
            if(framePosted!=null) framePosted.run();
        }
    }
}