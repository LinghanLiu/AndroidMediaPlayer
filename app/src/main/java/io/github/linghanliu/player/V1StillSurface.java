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
    private boolean retainedForTransition;
    private PostedFrame visual;
    private V1StillWarm diagnosticWarm;
    void setDiagnosticWarm(V1StillWarm warm) {diagnosticWarm=warm;}
    boolean hasNoStill() {return bitmap==null;}
    boolean postWarmBlackBuffer() {
        if(bitmap!=null || !isShown() || !getHolder().getSurface().isValid()) return false;
        Canvas c=null;
        boolean black=false;
        try {
            c=getHolder().lockCanvas();
            if(c!=null && c.getWidth()>0 && c.getHeight()>0) {c.drawColor(Color.BLACK);black=true;}
        } catch(RuntimeException unavailable) {black=false;}
        finally {
            if(c!=null) {
                try {getHolder().unlockCanvasAndPost(c);}
                catch(RuntimeException unavailable) {black=false;}
            }
        }
        return black;
    }

    /** Borrow the decoded pixels only after they have been posted to the visible still surface. */
    PostedFrame retainForTransition(int w,int h) {
        PostedFrame f=visual;
        if(f==null || f.bitmap!=bitmap || bitmap.isRecycled() || !isShown() ||
                !getHolder().getSurface().isValid() || !f.matches(w,h)) return null;
        retainedForTransition=true;
        return f;
    }

    boolean isRetainedForTransition(Bitmap expected) {
        return expected!=null && expected==bitmap && retainedForTransition;
    }

    /** Incoming fade only. Decode bounds already limit this one-time source-sized allocation. */
    static Bitmap opaqueAgainstBlack(Bitmap source) {
        if(!source.hasAlpha()) return source;
        Bitmap opaque=null;
        try {
            Bitmap.Config cfg=source.getConfig()==Bitmap.Config.RGBA_F16
                    ? Bitmap.Config.RGBA_F16 : Bitmap.Config.ARGB_8888;
            android.graphics.ColorSpace space=source.getColorSpace();
            opaque=space==null ? Bitmap.createBitmap(source.getWidth(),source.getHeight(),cfg) :
                Bitmap.createBitmap(source.getWidth(),source.getHeight(),cfg,false,space);
            Canvas c=new Canvas(opaque);
            c.drawColor(Color.BLACK);
            c.drawBitmap(source,null,new RectF(0,0,source.getWidth(),source.getHeight()),null);
            opaque.setHasAlpha(false);
            return opaque;
        } catch(RuntimeException | OutOfMemoryError failure) {
            if(opaque!=null) opaque.recycle();
            return source; // keep normal rendering available; caller skips blending alpha sources
        }
    }

    static final class PostedFrame {
        final Bitmap bitmap;
        final int width,height;
        final RectF destination;
        PostedFrame(Bitmap bitmap,int width,int height,boolean fill) {
            this.bitmap=bitmap;this.width=width;this.height=height;
            DisplayGeometry.Bounds b=DisplayGeometry.fit(width,height,
                (double)bitmap.getWidth()/bitmap.getHeight(),fill);
            destination=new RectF(b.left,b.top,b.left+b.width,b.top+b.height);
        }
        boolean matches(int w,int h) {return w==width && h==height;}
        void draw(Canvas canvas,Paint paint) {
            canvas.drawColor(Color.BLACK);
            canvas.drawBitmap(bitmap,null,destination,paint);
        }
        void drawReveal(Canvas c,Paint paint,int alpha) {
            if(alpha<=0 || bitmap.hasAlpha()) return;
            // Integer placement, disjoint regions: every output pixel is blended exactly once.
            paint.setColor(Color.BLACK);
            paint.setAlpha(alpha);
            float l=destination.left,t=destination.top,r=destination.right,b=destination.bottom;
            if(t>0) c.drawRect(0,0,width,t,paint);
            if(b<height) c.drawRect(0,b,width,height,paint);
            if(l>0) c.drawRect(0,t,l,b,paint);
            if(r<width) c.drawRect(r,t,width,b,paint);
            c.drawBitmap(bitmap,null,destination,paint);
            paint.setAlpha(255);
        }
    }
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
        visual=null;
        retainedForTransition=false;
        framePosted=postedCallback;
        posted=false; geometryReady=false;
        setVisibility(next==null?View.INVISIBLE:View.VISIBLE);
        drawStill();
    }
    @Override public void surfaceCreated(SurfaceHolder holder) {
        posted=false; geometryReady=false; changed(); drawStill();
        if(diagnosticWarm!=null) diagnosticWarm.onHolderCreated();
    }
    @Override public void surfaceChanged(SurfaceHolder holder,int format,int w,int h) {
        posted=false; geometryReady=false; changed(); drawStill();
    }
    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        posted=false; geometryReady=false; changed();
        if(diagnosticWarm!=null) diagnosticWarm.onHolderDestroyed();
    }
    private void changed() { visual=null; if(surfaceChanged!=null) surfaceChanged.run(); }

    private void drawStill() {
        if(bitmap==null || !getHolder().getSurface().isValid()) return;
        Canvas canvas=null;
        boolean drawn=false;
        PostedFrame frame=null;
        try {
            canvas=getHolder().lockCanvas();
            if(canvas==null || canvas.getWidth()<=0 || canvas.getHeight()<=0) return;
            frame=new PostedFrame(bitmap,canvas.getWidth(),canvas.getHeight(),fill);
            frame.draw(canvas,paint);
            drawn=true;
        } catch(RuntimeException unavailable) { drawn=false; }
        finally {
            if(canvas!=null) {
                try {getHolder().unlockCanvasAndPost(canvas);}
                catch(RuntimeException unavailable) {drawn=false;}
            }
        }
        if(drawn) {geometryReady=true;visual=frame;}
        if(drawn && !posted) {
            posted=true;
            if(framePosted!=null) framePosted.run();
        }
    }
}