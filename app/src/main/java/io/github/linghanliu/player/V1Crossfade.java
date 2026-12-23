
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

    static final long MAX_WAIT_FOR_OUTPUT_MS=60_000L;
    static final long COMPOSITOR_SETTLE_MS=34L;
    static final long VIDEO_WAIT_MS=2500L;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final V1StillSurface still;
    private final V1MediaReveal mediaReveal;
    private final V1SurfacePreview preview;
    private final View curtain;
    final Plane plane;
    private boolean foreground,closed;
    private long playId, visualEpoch;
    private Runnable waitLimit, delayedFade, fadeStep, fadeLimit;
    private boolean fadePending, incomingVideo, videoFirstFrame, revealingStill;
    private long readyDeadline;
    private int armedFadeMs;

    V1Crossfade(Context context,V1StillSurface still,V1SurfacePreview preview,View curtain,V1MediaReveal mediaReveal) {
        this.still=still;this.preview=preview;this.curtain=curtain;this.mediaReveal=mediaReveal;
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
    @Override public void arm(long nextId,V1StillSurface.PostedFrame frame,boolean video,int fadeMs) {
        cut();
        if(!closed && foreground) curtain.setVisibility(View.VISIBLE);
        if(closed || !foreground || frame==null || fadeMs<=0 ||
                !frame.matches(plane.getWidth(),plane.getHeight())) {
            return;
        }
        playId=nextId;
        incomingVideo=video;
        armedFadeMs=fadeMs;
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

    @Override public boolean revealStill(Bitmap image,boolean fill,int fadeMs,Runnable opaque,Runnable failed) {
        if(closed || !foreground || fadeMs<=0) return false;
        cut();
        if(!mediaReveal.start(image,fill,fadeMs,opaque,failed)) return false;
        revealingStill=true;
        preview.setTransitionActive(true);
        return true;
    }

    @Override public void stillSurfacePosted() {
        if(!revealingStill) return;
        final long epoch=visualEpoch;
        fadeLimit=() -> {if(epoch==visualEpoch) cut();};
        main.postDelayed(fadeLimit,COMPOSITOR_SETTLE_MS);
    }

    void observe(PlaybackController.Event event) {
        if(plane.frame==null && !revealingStill) return;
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
        final int duration=armedFadeMs;
        fadePending=true;
        long epoch=visualEpoch;
        main.removeCallbacks(waitLimit);
        waitLimit=null;
        delayedFade=() -> {
            if(epoch!=visualEpoch || !foreground) return;
            android.util.Log.i("V1Crossfade","Fade started image to "+(video?"video":"image")+" at "+duration+" ms");
            // A real-time linear fade, independent of the device's UI animation scale.
            long began=SystemClock.uptimeMillis();
            fadeStep=() -> {
                if(epoch!=visualEpoch || !foreground) return;
                long elapsed=SystemClock.uptimeMillis()-began;
                if(elapsed>=duration) {cut();return;}
                plane.setAlpha(1f-(float)elapsed/duration);
                plane.postOnAnimation(fadeStep);
            };
            fadeLimit=() -> {if(epoch==visualEpoch)cut();};
            main.postDelayed(fadeLimit,duration+100L);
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
        boolean hadFrame=plane.frame!=null || revealingStill;
        mediaReveal.cut();
        fadePending=incomingVideo=videoFirstFrame=revealingStill=false;
        readyDeadline=0;armedFadeMs=0;
        plane.frame=null;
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
        private final Paint paint=new Paint(Paint.FILTER_BITMAP_FLAG);

        Plane(Context context) {super(context);}

        @Override protected void onDraw(Canvas c) {
            super.onDraw(c);
            V1StillSurface.PostedFrame f=frame;
            if(f==null || !f.matches(getWidth(),getHeight())) return;
            f.draw(c,paint);
        }
    }
}
