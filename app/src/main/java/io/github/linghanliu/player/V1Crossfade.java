
package io.github.linghanliu.player;


import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.PixelCopy;
import android.view.SurfaceView;
import android.view.View;

import java.util.function.Consumer;

/** A temporary old-frame overlay. Input decoding always remains on its original SurfaceView. */
final class V1Crossfade implements PlaybackController.SwitchEffects {

    static final long FADE_MS=1000L;
    static final long MAX_WAIT_FOR_OUTPUT_MS=1250L;
    static final long COMPOSITOR_SETTLE_MS=34L;
    private static final long MIN_CAPTURE_INTERVAL_MS=120L;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final SurfaceView video;
    private final V1StillSurface still;
    private final V1SurfacePreview preview;
    private final View curtain;
    private final CrossfadeGeometry.Budget budget=new CrossfadeGeometry.Budget();
    final Plane plane;
    private boolean foreground,closed,copyInFlight;
    private long lastCapture=-MIN_CAPTURE_INTERVAL_MS, playId, visualEpoch, diagnosticSeq;
    private Runnable waitLimit, delayedFade, fadeStep, fadeLimit;
    private boolean fadePending;

    static final class Frame {
        final Bitmap pixels;
        final CrossfadeGeometry bounds;
        final String kind;
        private final CrossfadeGeometry.Budget owner;
        private final long chargedBytes;
        private boolean recycled;
        Frame(Bitmap pixels,CrossfadeGeometry bounds,String kind,CrossfadeGeometry.Budget owner,long chargedBytes) {
            this.pixels=pixels;this.bounds=bounds;this.kind=kind;this.owner=owner;this.chargedBytes=chargedBytes;
        }
        void recycle() {
            if(recycled) return;
            recycled=true;
            try {pixels.recycle();}
            finally {owner.release(chargedBytes);}
        }
    }

    V1Crossfade(Context context,SurfaceView video,V1StillSurface still,V1SurfacePreview preview,View curtain) {
        this.video=video;this.still=still;this.preview=preview;this.curtain=curtain;
        plane=new Plane(context);
        plane.addOnLayoutChangeListener((view,l,t,r,b,ol,ot,or,ob) -> {
            Frame frame=plane.frame;
            if(frame!=null && !frame.bounds.matchesViewport(r-l,b-t)) cut();
        });
        hidePlane();
        plane.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    @Override public void capture(PlaybackController.Snapshot state,Consumer<Frame> complete) {
        long now=SystemClock.uptimeMillis();
        if(closed || !foreground || copyInFlight || now-lastCapture<MIN_CAPTURE_INTERVAL_MS) {
            complete.accept(null);return;
        }
        lastCapture=now;
        final boolean image="image".equals(state.mediaKind);
        final SurfaceView source=image?still:video;
        if(!(image ? state.imageOutputReady && still.geometryReady() :
                "video".equals(state.mediaKind) && state.videoOutputReady) ||
                !source.isShown() || !source.getHolder().getSurface().isValid()) {
            complete.accept(null);return;
        }
        final float sx=image?1f:source.getScaleX(), sy=image?1f:source.getScaleY();
        final CrossfadeGeometry at=CrossfadeGeometry.atDisplayPixels(source.getWidth(),source.getHeight(),sx,sy);
        if(at==null || !at.matchesViewport(plane.getWidth(),plane.getHeight()) || !budget.reserve(at.bytes)) {
            android.util.Log.i("V1Crossfade","Exact snapshot unavailable: viewport or memory budget");
            complete.accept(null);return;
        }
        final long allocateStart=SystemClock.uptimeMillis();
        final Bitmap target;
        try {
            target=Bitmap.createBitmap(at.width,at.height,Bitmap.Config.ARGB_8888);
        } catch(IllegalArgumentException | OutOfMemoryError failed) {
            budget.release(at.bytes);complete.accept(null);return;
        }
        final long actual=target.getAllocationByteCount();
        if(actual<at.bytes || actual>at.bytes && !budget.reserve(actual-at.bytes)) {
            target.recycle(); budget.release(at.bytes);complete.accept(null);return;
        }
        final Frame frame=new Frame(target,at,image?"image":"video",budget,actual);
        copyInFlight=true;
        final long captureEpoch=visualEpoch;
        final long diagnosticId=++diagnosticSeq;
        final long submit=SystemClock.uptimeMillis();
        // Same main-looper handler; no new capture, thread, bitmap or queued task.
        try {
            PixelCopy.request(source,target,result -> {
                final long callback=SystemClock.uptimeMillis();
                final boolean staleEpoch=captureEpoch!=visualEpoch;
                copyInFlight=false;
                try {
                    if(result==PixelCopy.SUCCESS && !closed && foreground && captureEpoch==visualEpoch &&
                            source.isShown() && source.getHolder().getSurface().isValid() &&
                            at.matchesViewport(source.getWidth(),source.getHeight()) &&
                            at.matchesViewport(plane.getWidth(),plane.getHeight()) &&
                            (image || source.getScaleX()==sx && source.getScaleY()==sy)) {
                        // A legitimately dark frame is valid. This telemetry says only what was copied.
                        android.util.Log.i("V1Crossfade","Exact "+frame.kind+" snapshot "+at.width+"x"+at.height+
                            " on "+at.viewportWidth+"x"+at.viewportHeight+" in "+(SystemClock.uptimeMillis()-now)+" ms");
                        complete.accept(frame);
                    } else {frame.recycle();complete.accept(null);}
                } finally {
                    // The raw status/time survives stale epoch, failed copy, and any later consumer filtering.
                    android.util.Log.i("V1CopyDiag","copy="+diagnosticId+" callbackAtMs="+callback+
                        " sinceSubmitMs="+(callback-submit)+" rawStatus="+result+" staleEpoch="+staleEpoch);
                }
            },main);
            final long returned=SystemClock.uptimeMillis();
            android.util.Log.i("V1CopyDiag","copy="+diagnosticId+" kind="+frame.kind+" target="+at.width+"x"+at.height+
                " captureAtMs="+now+" allocStartAtMs="+allocateStart+" submitAtMs="+submit+
                " returnedAtMs="+returned+" requestMs="+(returned-submit));
        } catch(IllegalStateException | IllegalArgumentException unavailable) {
            final long thrown=SystemClock.uptimeMillis();
            copyInFlight=false;frame.recycle();complete.accept(null);
            android.util.Log.i("V1CopyDiag","copy="+diagnosticId+" kind="+frame.kind+" target="+at.width+"x"+at.height+
                " captureAtMs="+now+" allocStartAtMs="+allocateStart+" submitAtMs="+submit+
                " thrownAtMs="+thrown+" exception="+unavailable.getClass().getSimpleName());
        }
    }

    /** Must run before replacing/tearing down the outgoing source. Owns any supplied pixels. */
    @Override public void arm(long nextId,Frame frame) {
        cut();
        if(!closed && foreground) curtain.setVisibility(View.VISIBLE);
        if(closed || !foreground || frame==null ||
                !frame.bounds.matchesViewport(plane.getWidth(),plane.getHeight())) {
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
        hidePlane();
        plane.setAlpha(1f);
        plane.invalidate();
        if(prior!=null) {
            preview.setTransitionActive(false);
            // Drop display-list ownership before recycling a frame already drawn by HWUI.
            main.postDelayed(prior::recycle,64L);
        }
    }
    // Invisible keeps this MATCH_PARENT overlay measured even before the first capture.
    private void hidePlane() { plane.setVisibility(View.INVISIBLE); }

    void setForeground(boolean next) {foreground=next;if(!next)cut();}
    void close() {closed=true;setForeground(false);}

    static final class Plane extends View {
        Frame frame;
        private final Paint paint=new Paint();
        private final Rect source=new Rect(),destination=new Rect();

        Plane(Context context) {super(context);}

        @Override protected void onDraw(Canvas c) {
            super.onDraw(c);
            Frame f=frame;
            if(f==null || !f.bounds.matchesViewport(getWidth(),getHeight())) return;
            CrossfadeGeometry b=f.bounds;
            c.drawColor(Color.BLACK);
            source.set(0,0,b.width,b.height);
            destination.set(b.left,b.top,b.left+b.width,b.top+b.height);
            // Explicit equally sized integer rects bypass density scaling and filtering.
            c.drawBitmap(f.pixels,source,destination,paint);
        }
    }
}
