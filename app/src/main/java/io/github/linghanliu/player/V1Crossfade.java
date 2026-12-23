
package io.github.linghanliu.player;


import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Bitmap;
import android.graphics.Paint;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;


/** A temporary old-frame overlay. Input decoding always remains on its original SurfaceView. */
final class V1Crossfade implements PlaybackController.SwitchEffects {

    static final long FADE_MS=1000L;
    static final long MAX_WAIT_FOR_OUTPUT_MS=60_000L;
    static final long COMPOSITOR_SETTLE_MS=34L;
    static final long VIDEO_WAIT_MS=2500L;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final V1StillSurface still;
    private final V1SurfacePreview preview;
    private final View curtain;
    final Plane plane;
    private boolean foreground,closed;
    private long playId, visualEpoch;
    private Runnable waitLimit, delayedFade, fadeStep, fadeLimit;
    private boolean fadePending, incomingVideo, videoFirstFrame, revealingStill;
    private long readyDeadline;
    private int didStage;
    private static void diag(String phase) {
        android.util.Log.i("V1RevealCheck",phase+" uptime="+SystemClock.uptimeMillis());
    }

    V1Crossfade(Context context,V1StillSurface still,V1SurfacePreview preview,View curtain) {
        this.still=still;this.preview=preview;this.curtain=curtain;
        plane=new Plane(context);
        plane.addOnLayoutChangeListener((view,l,t,r,b,ol,ot,or,ob) -> {
            V1StillSurface.PostedFrame frame=plane.frame;
            if(frame!=null && !frame.matches(r-l,b-t)) {if(revealingStill) diag("layout-cut"); cut();}
        });
        hidePlane();
        plane.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    @Override public V1StillSurface.PostedFrame retainStill() {
        if(closed || !foreground || plane.frame!=null) return null;
        return still.retainForTransition(plane.getWidth(),plane.getHeight());
    }

    /** Must run before replacing/tearing down the outgoing source. Owns any supplied pixels. */
    @Override public void arm(long nextId,V1StillSurface.PostedFrame frame,boolean video) {
        cut();
        if(!closed && foreground) curtain.setVisibility(View.VISIBLE);
        if(closed || !foreground || frame==null ||
                !frame.matches(plane.getWidth(),plane.getHeight())) {
            return;
        }
        playId=nextId;
        incomingVideo=video;
        plane.frame=frame;plane.setAlpha(1f);
        plane.setVisibility(View.VISIBLE);plane.invalidate();
        preview.setTransitionActive(true);
        long epoch=visualEpoch;
        waitLimit=() -> { if(epoch==visualEpoch) cut(); };
        long wait=video?VIDEO_WAIT_MS:MAX_WAIT_FOR_OUTPUT_MS;
        readyDeadline=SystemClock.uptimeMillis()+wait;
        main.postDelayed(waitLimit,wait);
    }

    @Override public void onVideoFirstFrame(long id) {
        if(plane.frame!=null && incomingVideo && playId==id) videoFirstFrame=true;
    }

    @Override public void onVideoSurfaceLost() {
        if(plane.frame!=null && incomingVideo) cut();
    }

    @Override public boolean revealStill(Bitmap image,boolean fill,Runnable opaque) {
        if(closed || !foreground || plane.getWidth()<=0 || plane.getHeight()<=0) {
            diag("view-ineligible closed="+closed+" foreground="+foreground+
                " sizeReady="+(plane.getWidth()>0 && plane.getHeight()>0));
            return false;
        }
        cut();
        revealingStill=true;
        plane.debugReveal=true;plane.debugFirst=true;
        didStage=0;
        diag("reveal-armed");
        plane.frame=new V1StillSurface.PostedFrame(image,plane.getWidth(),plane.getHeight(),fill);
        plane.setAlpha(0f);
        plane.setVisibility(View.VISIBLE);plane.invalidate();
        preview.setTransitionActive(true);
        final long epoch=visualEpoch, began=SystemClock.uptimeMillis();
        fadeStep=() -> {
            if(epoch!=visualEpoch || !foreground) return;
            float alpha=Math.min(1f,(SystemClock.uptimeMillis()-began)/(float)FADE_MS);
            plane.setAlpha(alpha);
            int stage=(int)(alpha*4);
            if(stage>didStage) {didStage=stage;diag("alpha-quarter="+stage);}
            if(alpha<1f) plane.postOnAnimation(fadeStep);
            else {
                // Leave alpha=1 through the normal still Surface handoff.
                delayedFade=() -> {if(epoch==visualEpoch) {diag("opaque-settle-complete");opaque.run();}};
                main.postDelayed(delayedFade,COMPOSITOR_SETTLE_MS);
            }
        };
        plane.postOnAnimation(fadeStep);
        return true;
    }

    @Override public void stillSurfacePosted() {
        if(!revealingStill) return;
        diag("normal-still-surface-post");
        final long epoch=visualEpoch;
        fadeLimit=() -> {if(epoch==visualEpoch) cut();};
        main.postDelayed(fadeLimit,COMPOSITOR_SETTLE_MS);
    }

    void observe(PlaybackController.Event event) {
        if(plane.frame==null) return;
        PlaybackController.Snapshot p=event.snapshot;
        if(p.blank || event.type==PlaybackController.EventType.STOPPED ||
                p.phase==PlaybackController.Phase.ERROR) {cut();return;}
        if(revealingStill || p.playId!=playId) return;
        if(incomingVideo && ("audio".equals(p.mediaKind) ||
                event.type==PlaybackController.EventType.COMPLETED)) {cut();return;}
        if(event.type!=PlaybackController.EventType.PLAYING || fadePending) return;
        if(incomingVideo) {
            if(SystemClock.uptimeMillis()>=readyDeadline) {cut();return;}
            if(!videoFirstFrame || !p.videoOutputReady || !"video".equals(p.mediaKind)) return;
        } else if(!p.imageOutputReady || !"image".equals(p.mediaKind)) {cut();return;}
        final boolean video=incomingVideo;
        fadePending=true;
        long epoch=visualEpoch;
        main.removeCallbacks(waitLimit);
        waitLimit=null;
        delayedFade=() -> {
            if(epoch!=visualEpoch || !foreground) return;
            android.util.Log.i("V1Crossfade","Fade started image to "+(video?"video":"image")+" at "+FADE_MS+" ms");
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
        if(revealingStill) diag("reveal-cleared");
        plane.debugReveal=false;
        fadePending=incomingVideo=videoFirstFrame=revealingStill=false;
        readyDeadline=0;
        boolean hadFrame=plane.frame!=null;
        plane.frame=null;
        hidePlane();
        plane.setAlpha(1f);
        plane.invalidate();
        if(hadFrame) preview.setTransitionActive(false);
    }
    // Invisible keeps this MATCH_PARENT overlay measured even before the first capture.
    private void hidePlane() { plane.setVisibility(View.INVISIBLE); }

    void setForeground(boolean next) {foreground=next;if(!next) {if(revealingStill) diag("background-cut");cut();}}
    void close() {closed=true;setForeground(false);}

    static final class Plane extends View {
        V1StillSurface.PostedFrame frame;
        boolean debugReveal,debugFirst;
        private final Paint paint=new Paint(Paint.FILTER_BITMAP_FLAG);

        Plane(Context context) {super(context);}

        @Override protected void onDraw(Canvas c) {
            super.onDraw(c);
            V1StillSurface.PostedFrame f=frame;
            if(f!=null && f.matches(getWidth(),getHeight())) {
                if(debugReveal && debugFirst) {debugFirst=false;diag("first-view-draw hardware="+c.isHardwareAccelerated());}
                f.draw(c,paint);
            }
        }
    }
}
