
package io.github.linghanliu.player;


import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Paint;
import android.media.MediaMetadataRetriever;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.PixelCopy;
import android.view.Surface;
import android.view.SurfaceView;
import android.view.View;
import java.io.File;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;


/** A temporary old-frame overlay. Input decoding always remains on its original SurfaceView. */
final class V1Crossfade implements PlaybackController.SwitchEffects {

    static final long MAX_WAIT_FOR_OUTPUT_MS=60_000L;
    static final long COMPOSITOR_SETTLE_MS=34L;
    static final long VIDEO_WAIT_MS=4000L;
    private static final long VIDEO_CAPTURE_TIMEOUT_MS=220L;
    private static final long RETRIEVER_TIMEOUT_MS=800L;
    private static final int MAX_CAPTURE_SIDE=1280;
    private static final int MAX_GPU_TEXTURE_SIDE=4096;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final ExecutorService captureIo=Executors.newSingleThreadExecutor();
    private final SurfaceView videoView;
    private final V1StillSurface still;
    private final V1MediaReveal mediaReveal;
    private final V1SurfacePreview preview;
    private final View curtain;
    final Plane plane;
    private boolean foreground,closed,fillVideo,projectionEnabled;
    private double videoRatio;
    private long playId, visualEpoch;
    private Runnable waitLimit, delayedFade, fadeStep, fadeLimit;
    private boolean fadePending, incomingVideo, videoFirstFrame, revealingStill;
    private long readyDeadline;
    private int armedFadeMs;
    private String prewarmRequestedPath;
    private PrewarmedTail prewarmedTail;

    private static final class PrewarmedTail {
        final String path;
        final Bitmap bitmap;
        PrewarmedTail(String path,Bitmap bitmap) { this.path=path; this.bitmap=bitmap; }
    }

    V1Crossfade(Context context,SurfaceView videoView,V1StillSurface still,V1SurfacePreview preview,View curtain,V1MediaReveal mediaReveal) {
        this.videoView=videoView;this.still=still;this.preview=preview;this.curtain=curtain;this.mediaReveal=mediaReveal;
        plane=new Plane(context);
        plane.addOnLayoutChangeListener((view,l,t,r,b,ol,ot,or,ob) -> {
            V1StillSurface.PostedFrame frame=plane.frame;
            if(frame!=null && !frame.matches(r-l,b-t)) cut();
        });
        hidePlane();
        plane.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    void setVideoAspect(boolean fill,double ratio) {
        fillVideo=fill;
        videoRatio=ratio;
    }

    @Override public V1StillSurface.PostedFrame retainStill() {
        if(closed || !foreground || plane.frame!=null) return null;
        return still.retainForTransition(plane.getWidth(),plane.getHeight());
    }

    @Override public void prewarmVideoTail(File videoFile,long durationMs,int videoWidth,int videoHeight) {
        if(closed || !foreground || videoFile==null || durationMs<=0) return;
        if(videoWidth<=MAX_GPU_TEXTURE_SIDE && videoHeight<=MAX_GPU_TEXTURE_SIDE) return;
        final String path=videoFile.getAbsolutePath();
        if(path.equals(prewarmRequestedPath)) return;
        prewarmRequestedPath=path;
        prewarmedTail=null;
        final long timeUs=Math.max(0L,(durationMs-250L)*1000L);
        captureIo.execute(() -> {
            Bitmap bmp=decodeScaledFrame(path,timeUs);
            main.post(() -> {
                if(closed || !path.equals(prewarmRequestedPath)) {
                    if(bmp!=null) bmp.recycle();
                    return;
                }
                if(bmp!=null) {
                    prewarmedTail=new PrewarmedTail(path,bmp);
                    android.util.Log.i("V1Crossfade","Prewarmed 8K tail frame "+bmp.getWidth()+"x"+bmp.getHeight());
                }
            });
        });
    }

    @Override public void captureVideoFrame(File videoFile,long positionMs,long durationMs,int videoWidth,int videoHeight,
                                            Consumer<V1StillSurface.PostedFrame> done) {
        if(closed || !foreground || videoView==null || !videoView.isShown()) {done.accept(null);return;}
        final int pw=plane.getWidth(),ph=plane.getHeight();
        if(pw<2 || ph<2) {done.accept(null);return;}
        final boolean fill=fillVideo;
        final boolean exceedsGpu=videoWidth>MAX_GPU_TEXTURE_SIDE || videoHeight>MAX_GPU_TEXTURE_SIDE;
        final String path=videoFile!=null ? videoFile.getAbsolutePath() : null;

        // If 8K tail frame was already prewarmed and we are near the end of the video, use it with 0ms delay.
        if(exceedsGpu && path!=null && prewarmedTail!=null && path.equals(prewarmedTail.path) &&
                !prewarmedTail.bitmap.isRecycled() && (durationMs<=0 || positionMs>=durationMs-1500L)) {
            Bitmap bmp=prewarmedTail.bitmap;
            prewarmedTail=null;
            prewarmRequestedPath=null;
            android.util.Log.i("V1Crossfade","Using prewarmed 8K tail frame (0ms)");
            done.accept(new V1StillSurface.PostedFrame(bmp,pw,ph,fill));
            return;
        }

        if(exceedsGpu) {
            extractViaRetriever(path,positionMs,pw,ph,fill,done);
            return;
        }

        Surface s=videoView.getHolder().getSurface();
        if(s==null || !s.isValid()) {
            extractViaRetriever(path,positionMs,pw,ph,fill,done);
            return;
        }
        double scale=Math.min(1d,MAX_CAPTURE_SIDE/(double)Math.max(pw,ph));
        int cw=Math.max(2,(int)Math.round(pw*scale)),ch=Math.max(2,(int)Math.round(ph*scale));
        DisplayGeometry.Bounds aperture=DisplayGeometry.fit(cw,ch,videoRatio,fill);
        final Bitmap bmp;
        try {
            bmp=Bitmap.createBitmap(aperture.width,aperture.height,Bitmap.Config.ARGB_8888);
        } catch(IllegalArgumentException | OutOfMemoryError oom) {done.accept(null);return;}
        final boolean[] settled={false};
        final Runnable timeout=() -> {
            if(settled[0]) return;
            settled[0]=true;
            android.util.Log.w("V1Crossfade","PixelCopy timed out; falling back to retriever");
            extractViaRetriever(path,positionMs,pw,ph,fill,done);
        };
        main.postDelayed(timeout,VIDEO_CAPTURE_TIMEOUT_MS);
        try {
            PixelCopy.request(videoView,bmp,result -> {
                if(settled[0]) {bmp.recycle();return;}
                settled[0]=true;
                main.removeCallbacks(timeout);
                if(result!=PixelCopy.SUCCESS || closed || !foreground ||
                        plane.getWidth()!=pw || plane.getHeight()!=ph || nearBlack(bmp)) {
                    bmp.recycle();
                    if(!closed && foreground && plane.getWidth()==pw && plane.getHeight()==ph) {
                        android.util.Log.i("V1Crossfade","PixelCopy unavailable/black (result="+result+"); falling back to retriever");
                        extractViaRetriever(path,positionMs,pw,ph,fill,done);
                    } else {
                        done.accept(null);
                    }
                    return;
                }
                done.accept(new V1StillSurface.PostedFrame(bmp,pw,ph,fill));
            },main);
        } catch(IllegalArgumentException | IllegalStateException failed) {
            if(!settled[0]) {
                settled[0]=true;
                main.removeCallbacks(timeout);
                bmp.recycle();
                extractViaRetriever(path,positionMs,pw,ph,fill,done);
            }
        }
    }

    private void extractViaRetriever(String path,long positionMs,int pw,int ph,boolean fill,
                                     Consumer<V1StillSurface.PostedFrame> done) {
        if(closed || !foreground || path==null) {done.accept(null);return;}
        final boolean[] settled={false};
        final long startMs=SystemClock.uptimeMillis();
        final Runnable timeout=() -> {
            if(settled[0]) return;
            settled[0]=true;
            android.util.Log.w("V1Crossfade","Retriever timed out; falling back to hard cut");
            done.accept(null);
        };
        main.postDelayed(timeout,RETRIEVER_TIMEOUT_MS);
        final long timeUs=Math.max(0L,positionMs*1000L);
        captureIo.execute(() -> {
            Bitmap bmp=decodeScaledFrame(path,timeUs);
            main.post(() -> {
                if(settled[0]) { if(bmp!=null) bmp.recycle(); return; }
                settled[0]=true;
                main.removeCallbacks(timeout);
                if(bmp==null || closed || !foreground || plane.getWidth()!=pw || plane.getHeight()!=ph) {
                    if(bmp!=null) bmp.recycle();
                    done.accept(null);
                    return;
                }
                android.util.Log.i("V1Crossfade","Retriever captured "+bmp.getWidth()+"x"+bmp.getHeight()+
                        " in "+(SystemClock.uptimeMillis()-startMs)+" ms");
                done.accept(new V1StillSurface.PostedFrame(bmp,pw,ph,fill));
            });
        });
    }

    private static Bitmap decodeScaledFrame(String path,long timeUs) {
        MediaMetadataRetriever mmr=new MediaMetadataRetriever();
        try {
            mmr.setDataSource(path);
            if(Build.VERSION.SDK_INT>=27) {
                return mmr.getScaledFrameAtTime(timeUs,MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                        MAX_CAPTURE_SIDE,MAX_CAPTURE_SIDE);
            }
            return mmr.getFrameAtTime(timeUs,MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
        } catch(RuntimeException | OutOfMemoryError ignored) {
            return null;
        } finally {
            try { mmr.release(); } catch(Exception ignored) { }
        }
    }

    private static boolean nearBlack(Bitmap image) {
        int w=image.getWidth(),h=image.getHeight();
        if(w<4 || h<4) return true;
        for(int y=0;y<8;y++) for(int x=0;x<12;x++) {
            int p=image.getPixel((2*x+1)*w/24,(2*y+1)*h/16);
            if(Color.alpha(p)>0 && Math.max(Color.red(p),Math.max(Color.green(p),Color.blue(p)))>10) return false;
        }
        return true;
    }

    void setProjectionEnabled(boolean enabled) {
        this.projectionEnabled = enabled;
        if (enabled && curtain != null) curtain.setVisibility(View.GONE);
    }

    /** Must run before replacing/tearing down the outgoing source. Owns any supplied pixels. */
    @Override public void arm(long nextId,V1StillSurface.PostedFrame frame,boolean video,int fadeMs) {
        cut();
        if(!closed && foreground && !projectionEnabled) curtain.setVisibility(View.VISIBLE);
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
    void close() {
        closed=true;
        setForeground(false);
        prewarmRequestedPath=null;
        prewarmedTail=null;
        captureIo.shutdownNow();
    }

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
