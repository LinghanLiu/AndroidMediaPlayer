package io.github.linghanliu.player;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;

/** Media overlay layer for incoming stills. The only video decoder stays on the regular SurfaceView. */
final class V1MediaReveal extends SurfaceView implements SurfaceHolder.Callback {
    static final long SURFACE_WAIT_MS=170L, SETTLE_MS=34L;
    static final int MAX_PIXELS=1920*1200, MAX_AXIS=2560;
    private static final long MAX_POST_MS=85L;
    private static final long POST_SPACING_MS=34L; // at most ~30 posts/sec, never catch up
    private final Handler main=new Handler(Looper.getMainLooper());
    private final Paint paint=new Paint(Paint.FILTER_BITMAP_FLAG);
    private Job active;
    private boolean alphaFormat;

    private static final class Job {
        final V1StillSurface.PostedFrame frame;
        final Runnable opaque,failed;
        final int durationMs;
        long started=-1, maxPostMs;
        int posts;
        boolean midLogged;
        Runnable timeout,step,last;
        Job(V1StillSurface.PostedFrame frame,int durationMs,Runnable opaque,Runnable failed) {
            this.frame=frame;this.durationMs=durationMs;this.opaque=opaque;this.failed=failed;
        }
    }

    V1MediaReveal(Context context) {
        super(context);
        setZOrderMediaOverlay(true); // before attachment; above default media, below Activity window
        getHolder().setFormat(PixelFormat.TRANSLUCENT);
        getHolder().addCallback(this);
        setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        setFocusable(false);
        setClickable(false);
        setVisibility(View.INVISIBLE);
    }

    static boolean fitsViewport(int w,int h) {
        return w>0 && h>0 && w<=MAX_AXIS && h<=MAX_AXIS && (long)w*h<=MAX_PIXELS;
    }

    boolean start(Bitmap image,boolean fill,int fadeMs,Runnable opaque,Runnable failed) {
        if(active!=null || fadeMs<=0 || image.hasAlpha() || !isAttachedToWindow() ||
                !fitsViewport(getWidth(),getHeight()) || getHolder().getSurface().isValid()) return false;
        alphaFormat=false;
        Job job=new Job(new V1StillSurface.PostedFrame(image,getWidth(),getHeight(),fill),fadeMs,opaque,failed);
        active=job;
        job.timeout=() -> fail(job,"Surface unavailable or non-alpha");
        main.postDelayed(job.timeout,SURFACE_WAIT_MS);
        setVisibility(View.VISIBLE);
        return true;
    }

    @Override public void surfaceCreated(SurfaceHolder h) { /* wait for surfaceChanged's actual alpha format */ }
    @Override public void surfaceChanged(SurfaceHolder h,int format,int w,int height) {
        Job job=active;
        if(job==null) return;
        alphaFormat=PixelFormat.formatHasAlpha(format);
        if(!alphaFormat || !job.frame.matches(w,height)) {
            main.post(() -> fail(job,"unusable alpha format or bounds"));
            return;
        }
        if(job.step==null) {
            job.step=() -> render(job);
            main.post(job.step); // outside surface callbacks
        }
    }
    @Override public void surfaceDestroyed(SurfaceHolder h) {
        alphaFormat=false;
        Job job=active;
        if(job!=null) main.post(() -> fail(job,"overlay Surface lost"));
    }

    static int opacity(long millis,int durationMs) {
        if(durationMs<=0) return 255;
        return (int)Math.round(255d*Math.max(0L,Math.min(durationMs,millis))/durationMs);
    }

    private void render(Job job) {
        if(active!=job) return;
        if(!alphaFormat || !isShown() || !getHolder().getSurface().isValid() ||
                !job.frame.matches(getWidth(),getHeight())) {fail(job,"overlay geometry/lifecycle");return;}
        final long now=SystemClock.uptimeMillis();
        final int alpha=job.started<0?0:opacity(now-job.started,job.durationMs);
        if(!post(job,alpha)) {fail(job,"overlay post failed");return;}
        if(alpha<255 && job.maxPostMs>MAX_POST_MS) {fail(job,"overlay post exceeded budget");return;}
        job.posts++;
        if(job.started<0) {
            job.started=SystemClock.uptimeMillis();
            main.removeCallbacks(job.timeout);
            log("first-translucent durationMs="+job.durationMs);
        }
        if(alpha>=127 && !job.midLogged) {job.midLogged=true;log("mid-post alpha="+alpha);}
        if(alpha<255) {
            main.postDelayed(job.step,POST_SPACING_MS);
        } else {
            log("opaque-post count="+job.posts+" maxWriteMs="+job.maxPostMs);
            job.last=() -> {if(active==job) job.opaque.run();};
            main.postDelayed(job.last,SETTLE_MS); // keep alpha=1 through normal still Surface handoff
        }
    }

    private boolean post(Job job,int alpha) {
        Canvas c=null; boolean ok=false;
        long began=SystemClock.uptimeMillis();
        try {
            c=getHolder().lockCanvas();
            if(c!=null && job.frame.matches(c.getWidth(),c.getHeight())) {
                // CLEAR discards old contents; the incoming opaque bitmap & disjoint bars each blend once.
                c.drawColor(Color.TRANSPARENT,PorterDuff.Mode.CLEAR);
                job.frame.drawReveal(c,paint,alpha);
                ok=true;
            } else if(c!=null) {
                // Even a changed geometry must never post a stale opaque overlay.
                c.drawColor(Color.TRANSPARENT,PorterDuff.Mode.CLEAR);
            }
        } catch(RuntimeException | OutOfMemoryError unavailable) {ok=false;}
        finally {
            if(c!=null) {
                try {getHolder().unlockCanvasAndPost(c);}
                catch(RuntimeException unavailable) {ok=false;}
            }
        }
        job.maxPostMs=Math.max(job.maxPostMs,SystemClock.uptimeMillis()-began);
        return ok;
    }

    private void fail(Job job,String reason) {
        if(active!=job) return;
        log("hard-cut "+reason);
        cut();
        job.failed.run();
    }
    void cut() {
        Job job=active;
        if(job==null) return;
        active=null;alphaFormat=false; // invalidate prior lifecycle before hiding
        if(job.timeout!=null) main.removeCallbacks(job.timeout);
        if(job.step!=null) main.removeCallbacks(job.step);
        if(job.last!=null) main.removeCallbacks(job.last);
        setVisibility(View.INVISIBLE);
    }
    private static void log(String s) {android.util.Log.i("V1MediaReveal",s+" uptime="+SystemClock.uptimeMillis());}
}
