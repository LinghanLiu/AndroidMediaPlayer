
package io.github.linghanliu.player;


import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.PixelCopy;
import android.view.SurfaceView;
import android.view.View;

import java.util.function.Consumer;

/** A temporary old-frame overlay. Input decoding always remains on its original SurfaceView. */
final class V1Crossfade implements PlaybackController.SwitchEffects {
    static final int MAX_SIDE=640;
    static final long FADE_MS=1000L;
    static final long MAX_WAIT_FOR_OUTPUT_MS=1250L;
    static final long COMPOSITOR_SETTLE_MS=34L;
    private static final long MIN_CAPTURE_INTERVAL_MS=120L;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final SurfaceView video;
    private final V1StillSurface still;
    private final V1SurfacePreview preview;
    private final View curtain;
    final Plane plane;
    private boolean foreground,closed,copyInFlight;
    private long lastCapture=-MIN_CAPTURE_INTERVAL_MS, playId, visualEpoch;
    private Runnable waitLimit, delayedFade, fadeStep, fadeLimit;
    private boolean fadePending;

    static final class Frame {
        final Bitmap pixels;
        final float sx,sy;
        final String kind;
        Frame(Bitmap pixels,float sx,float sy,String kind) {
            this.pixels=pixels;this.sx=sx;this.sy=sy;this.kind=kind;
        }
        void recycle() { if(!pixels.isRecycled()) pixels.recycle(); }
    }

    V1Crossfade(Context context,SurfaceView video,V1StillSurface still,V1SurfacePreview preview,View curtain) {
        this.video=video;this.still=still;this.preview=preview;this.curtain=curtain;
        plane=new Plane(context);
        plane.setVisibility(View.GONE);
        plane.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    @Override public void capture(PlaybackController.Snapshot state,Consumer<Frame> complete) {
        long now=SystemClock.uptimeMillis();
        if(closed || !foreground || copyInFlight || now-lastCapture<MIN_CAPTURE_INTERVAL_MS) {
            complete.accept(null);return;
        }
        lastCapture=now;
        if("image".equals(state.mediaKind) && state.imageOutputReady) {
            Bitmap b=still.copyTransitionFrame(MAX_SIDE);
            complete.accept(b==null?null:new Frame(b,1f,1f,"image"));
            return;
        }
        if(!"video".equals(state.mediaKind) || !state.videoOutputReady || !video.isShown() ||
                !video.getHolder().getSurface().isValid()) {
            complete.accept(null);return;
        }
        int w=video.getWidth(),h=video.getHeight();
        float sx=video.getScaleX(),sy=video.getScaleY();
        if(w<2 || h<2 || sx<=0f || sy<=0f) {complete.accept(null);return;}
        double scale=Math.min(1d,(double)MAX_SIDE/Math.max(w,h));
        final Bitmap target;
        try {
            target=Bitmap.createBitmap(Math.max(1,(int)Math.round(w*scale*sx)),
                Math.max(1,(int)Math.round(h*scale*sy)),Bitmap.Config.ARGB_8888);
        } catch(IllegalArgumentException | OutOfMemoryError failed) {
            complete.accept(null);return;
        }
        copyInFlight=true;
        final long captureEpoch=visualEpoch;
        try {
            PixelCopy.request(video,target,result -> {
                copyInFlight=false;
                if(result==PixelCopy.SUCCESS && !closed && foreground && captureEpoch==visualEpoch && video.isShown() &&
                        video.getHolder().getSurface().isValid()) {
                    // A legitimate dark frame is allowed; success is not proof of nonblack content.
                    complete.accept(new Frame(target,sx,sy,"video"));
                } else {target.recycle();complete.accept(null);}
            },main);
        } catch(IllegalStateException | IllegalArgumentException unavailable) {
            copyInFlight=false;target.recycle();complete.accept(null);
        }
    }

    /** Must run before replacing/tearing down the outgoing source. Owns any supplied pixels. */
    @Override public void arm(long nextId,Frame frame) {
        cut();
        if(!closed && foreground) curtain.setVisibility(View.VISIBLE);
        if(closed || !foreground || frame==null) {
            if(frame!=null) frame.recycle();
            return;
        }
        playId=nextId;
        plane.frame=frame;plane.setAlpha(1f);
        plane.setVisibility(View.VISIBLE);plane.invalidate();
        preview.setTransitionActive(true);
        long epoch=visualEpoch;
        waitLimit=() -> { if(epoch==visualEpoch) cut(); };
        main.postDelayed(waitLimit,MAX_WAIT_FOR_OUTPUT_MS);
    }

    void observe(PlaybackController.Event event) {
        if(plane.frame==null) return;
        PlaybackController.Snapshot p=event.snapshot;
        if(p.blank || event.type==PlaybackController.EventType.STOPPED ||
                p.phase==PlaybackController.Phase.ERROR) {cut();return;}
        if(p.playId!=playId || event.type!=PlaybackController.EventType.PLAYING || fadePending) return;
        if(!p.videoOutputReady && !p.imageOutputReady) {cut();return;}
        fadePending=true;
        long epoch=visualEpoch;
        String oldKind=plane.frame.kind,newKind=p.mediaKind;
        main.removeCallbacks(waitLimit);
        waitLimit=null;
        delayedFade=() -> {
            if(epoch!=visualEpoch || !foreground) return;
            android.util.Log.i("V1Crossfade","Fade started "+oldKind+" to "+newKind+" at "+FADE_MS+" ms");
            // A real-time linear fade, independent of the device's UI animation scale.
            long began=SystemClock.uptimeMillis();
            fadeStep=() -> {
                if(epoch!=visualEpoch || !foreground) return;
                long elapsed=SystemClock.uptimeMillis()-began;
                if(elapsed>=FADE_MS) {cut();return;}
                plane.setAlpha(1f-(float)elapsed/FADE_MS);
                plane.postOnAnimation(fadeStep);
            };
            fadeLimit=() -> {if(epoch==visualEpoch)cut();};
            main.postDelayed(fadeLimit,FADE_MS+100L);
            plane.postOnAnimation(fadeStep);
        };
        main.postDelayed(delayedFade,COMPOSITOR_SETTLE_MS);
    }

    @Override public void cut() {
        visualEpoch++;
        if(waitLimit!=null) main.removeCallbacks(waitLimit);
        if(delayedFade!=null) main.removeCallbacks(delayedFade);
        if(fadeStep!=null) plane.removeCallbacks(fadeStep);
        if(fadeLimit!=null) main.removeCallbacks(fadeLimit);
        waitLimit=delayedFade=fadeStep=fadeLimit=null;
        fadePending=false;
        Frame prior=plane.frame;
        plane.frame=null;
        plane.setVisibility(View.GONE);
        plane.setAlpha(1f);
        plane.invalidate();
        if(prior!=null) {
            preview.setTransitionActive(false);
            // Drop display-list ownership before recycling a frame already drawn by HWUI.
            main.postDelayed(prior::recycle,64L);
        }
    }
    void setForeground(boolean next) {foreground=next;if(!next)cut();}
    void close() {closed=true;setForeground(false);}

    static final class Plane extends View {
        Frame frame;
        private final Paint paint=new Paint(Paint.FILTER_BITMAP_FLAG);
        private final RectF destination=new RectF();

        Plane(Context context) {super(context);}

        @Override protected void onDraw(Canvas c) {
            super.onDraw(c);
            Frame f=frame;
            if(f==null) return;
            c.drawColor(Color.BLACK);
            float w=getWidth()*f.sx,h=getHeight()*f.sy;
            float x=(getWidth()-w)*0.5f,y=(getHeight()-h)*0.5f;
            destination.set(x,y,x+w,y+h);
            c.drawBitmap(f.pixels,null,destination,paint);
        }
    }
}
