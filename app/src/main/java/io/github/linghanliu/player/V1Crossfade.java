
package io.github.linghanliu.player;


import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Bitmap;
import android.graphics.Paint;
import android.graphics.Color;
import android.graphics.PorterDuff;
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
    private long warmId,warmRequestedAt,warmDrawAt,warmFirstFrameAt;
    private Runnable warmTimeout,warmRemoval;
    private boolean warmPending;
    private static final long WARM_WAIT_MS=350L;
    private void warmLog(String phase) {
        android.util.Log.i("V1PlaneWarm",phase+" attempt="+warmId+" atMs="+SystemClock.uptimeMillis());
    }
    @Override public void requestTransparentWarm(long id,String timing) {
        if(closed || !foreground || plane.frame!=null || warmPending) return;
        warmId=id;warmRequestedAt=SystemClock.uptimeMillis();warmDrawAt=warmFirstFrameAt=0;
        final long epoch=visualEpoch;
        warmPending=true;
        plane.warmDraw=hardware -> {
            if(!warmPending || visualEpoch!=epoch || warmDrawAt!=0) return;
            warmDrawAt=SystemClock.uptimeMillis();
            warmLog("onDraw hardware="+hardware+" sinceRequestMs="+(warmDrawAt-warmRequestedAt)+
                " firstOrder="+(warmFirstFrameAt==0?"pending":"video-before-draw"));
            // Do not touch visibility while Android is traversing/drawing this View.
            warmRemoval=() -> {if(epoch==visualEpoch) finishWarm("drawn");};
            main.postDelayed(warmRemoval,34L);
        };
        warmLog("requested via="+timing);
        plane.setVisibility(View.VISIBLE);plane.invalidate();
        warmTimeout=() -> {if(epoch==visualEpoch) finishWarm("deadline");};
        main.postDelayed(warmTimeout,WARM_WAIT_MS);
    }
    private void finishWarm(String why) {
        if(warmTimeout!=null) main.removeCallbacks(warmTimeout);
        if(warmRemoval!=null) main.removeCallbacks(warmRemoval);
        warmTimeout=warmRemoval=null;
        plane.warmDraw=null;
        if(warmPending) {
            warmPending=false;
            warmLog("finished reason="+why+" observedDraw="+(warmDrawAt!=0));
            // A live crossfade must never be hidden by diagnostic cleanup.
            if(plane.frame==null) hidePlane();
        }
    }

    V1Crossfade(Context context,V1StillSurface still,V1SurfacePreview preview,View curtain) {
        this.still=still;this.preview=preview;this.curtain=curtain;
        plane=new Plane(context);
        plane.addOnLayoutChangeListener((view,l,t,r,b,ol,ot,or,ob) -> {
            V1StillSurface.PostedFrame frame=plane.frame;
            if(frame!=null && !frame.matches(r-l,b-t)) cut();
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
        if(warmId==id && warmFirstFrameAt==0) {
            warmFirstFrameAt=SystemClock.uptimeMillis();
            warmLog("video-first sinceRequestMs="+(warmFirstFrameAt-warmRequestedAt)+
                " firstOrder="+(warmDrawAt>0?"draw-before-video":"draw-not-yet-observed"));
        }
        if(plane.frame!=null && incomingVideo && playId==id) videoFirstFrame=true;
    }

    @Override public void onVideoSurfaceLost() {
        if(plane.frame!=null && incomingVideo) cut();
    }

    @Override public boolean revealStill(Bitmap image,boolean fill,Runnable opaque) {
        if(closed || !foreground || image.hasAlpha() ||
                plane.getWidth()<=0 || plane.getHeight()<=0) return false;
        cut();
        revealingStill=true;
        plane.frame=new V1StillSurface.PostedFrame(image,plane.getWidth(),plane.getHeight(),fill);
        plane.revealAlpha=0;
        plane.setAlpha(1f);
        plane.setVisibility(View.VISIBLE);plane.invalidate();
        preview.setTransitionActive(true);
        final long epoch=visualEpoch, began=SystemClock.uptimeMillis();
        fadeStep=() -> {
            if(epoch!=visualEpoch || !foreground) return;
            float alpha=Math.min(1f,(SystemClock.uptimeMillis()-began)/(float)FADE_MS);
            plane.revealAlpha=Math.round(alpha*255f);
            plane.invalidate();
            if(alpha<1f) plane.postOnAnimation(fadeStep);
            else {
                // Leave alpha=1 through the normal still Surface handoff.
                delayedFade=() -> {if(epoch==visualEpoch) opaque.run();};
                main.postDelayed(delayedFade,COMPOSITOR_SETTLE_MS);
            }
        };
        plane.postOnAnimation(fadeStep);
        return true;
    }

    @Override public void stillSurfacePosted() {
        if(!revealingStill) return;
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
        finishWarm("cancelled");
        warmId=warmRequestedAt=warmDrawAt=warmFirstFrameAt=0;
        visualEpoch++;
        if(waitLimit!=null) main.removeCallbacks(waitLimit);
        if(delayedFade!=null) main.removeCallbacks(delayedFade);
        if(fadeStep!=null) plane.removeCallbacks(fadeStep);
        if(fadeLimit!=null) main.removeCallbacks(fadeLimit);
        waitLimit=delayedFade=fadeStep=fadeLimit=null;
        fadePending=incomingVideo=videoFirstFrame=revealingStill=false;
        readyDeadline=0;
        boolean hadFrame=plane.frame!=null;
        plane.frame=null;plane.revealAlpha=-1;
        hidePlane();
        plane.setAlpha(1f);
        plane.invalidate();
        if(hadFrame) preview.setTransitionActive(false);
    }
    // Invisible keeps this MATCH_PARENT overlay measured even before the first capture.
    private void hidePlane() { plane.setVisibility(View.INVISIBLE); }

    void setForeground(boolean next) {foreground=next;if(!next)cut();}
    void close() {closed=true;setForeground(false);}

    static final class Plane extends View {
        V1StillSurface.PostedFrame frame;
        java.util.function.Consumer<Boolean> warmDraw;
        int revealAlpha=-1;
        private final Paint paint=new Paint(Paint.FILTER_BITMAP_FLAG);

        Plane(Context context) {super(context);}

        @Override protected void onDraw(Canvas c) {
            super.onDraw(c);
            V1StillSurface.PostedFrame f=frame;
            if(f==null) {
                if(warmDraw!=null && getWidth()>0 && getHeight()>0) {
                    // Exact neutral blend. HWUI may legitimately elide it; onDraw is not a GPU fence.
                    c.drawColor(Color.TRANSPARENT,PorterDuff.Mode.SRC_OVER);
                    warmDraw.accept(c.isHardwareAccelerated());
                }
                return;
            }
            if(!f.matches(getWidth(),getHeight())) return;
            if(revealAlpha>=0) f.drawReveal(c,paint,revealAlpha);
            else f.draw(c,paint);
        }
    }
}
