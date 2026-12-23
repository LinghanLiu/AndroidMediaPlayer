package io.github.linghanliu.player;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;
import java.util.function.Consumer;

/** One true still-Surface buffer under the existing opaque preparation curtain. */
final class V1StillWarm {
    private static final long LIMIT_MS=400, HOLD_MS=34;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final V1StillSurface view;
    private final View curtain;
    private boolean foreground,closed,suspectOpaqueBuffer;
    private long holder, counter;
    private Job current;

    private static final class Job {
        final long id,start, beforeHolder;
        final Consumer<Boolean> done;
        boolean posted,hiding;
        Runnable prepare, hide, timeout;
        Job(long id,long holder,Consumer<Boolean> done) {
            this.id=id;beforeHolder=holder;this.done=done;start=SystemClock.uptimeMillis();
        }
    }

    V1StillWarm(V1StillSurface view,View curtain) {this.view=view;this.curtain=curtain;}

    boolean request(Consumer<Boolean> done) {
        if(closed || !foreground || current!=null || !covered() || !view.hasNoStill() ||
                view.getVisibility()!=View.INVISIBLE || view.getHolder().getSurface().isValid()) return false;
        Job job=new Job(++counter,holder,done);current=job;
        job.timeout=() -> {
            if(current!=job) return;
            if(!job.hiding) {
                job.hiding=true;
                view.setVisibility(View.INVISIBLE);
            }
            if(current!=job) return; // setVisibility may synchronously deliver destroy and finish
            // If a real opaque diagnostic buffer is still valid, don't expose it by starting video.
            boolean safe=safeForVideo();
            finish(job,safe?"timeout-fallback":"timeout-guarded-failure",true,safe);
        };
        main.postDelayed(job.timeout,LIMIT_MS);
        log(job,"show-under-curtain");
        view.setVisibility(View.VISIBLE);
        return true;
    }

    private boolean covered() {return curtain.getVisibility()==View.VISIBLE && curtain.isShown() && curtain.getAlpha()==1f;}

    void onHolderCreated() {
        holder++;
        Job job=current;
        if(job==null || job.hiding || job.prepare!=null) return;
        log(job,"still-created");
        job.prepare=() -> {
            if(current!=job || job.hiding || !foreground || !covered() ||
                    SystemClock.uptimeMillis()-job.start>=LIMIT_MS-2*HOLD_MS) {
                if(current==job) beginHide(job);
                return;
            }
            long began=SystemClock.uptimeMillis();
            suspectOpaqueBuffer=true; // even an uncertain post is guarded until destruction
            job.posted=view.postWarmBlackBuffer();
            log(job,"still-buffer-posted="+job.posted+" lockPostMs="+(SystemClock.uptimeMillis()-began));
            job.hide=() -> beginHide(job);
            main.postDelayed(job.hide,job.posted?HOLD_MS:0);
        };
        main.post(job.prepare); // no canvas lock inside holder callback
    }

    boolean safeForVideo() {return !suspectOpaqueBuffer || !view.getHolder().getSurface().isValid();}

    void onHolderDestroyed() {
        suspectOpaqueBuffer=false;
        holder++;
        Job job=current;
        if(job==null) return;
        log(job,"still-destroyed");
        if(job.hiding) finish(job,job.posted?"primed-and-hidden":"no-buffer-fallback",true,true);
    }

    private void beginHide(Job job) {
        if(current!=job || job.hiding) return;
        job.hiding=true;log(job,"hide-still");
        view.setVisibility(View.INVISIBLE);
        if(current==job && safeForVideo()) finish(job,"no-buffer-fallback",true,true);
    }

    private void finish(Job job,String reason,boolean notify,boolean safe) {
        if(current!=job) return;
        current=null;
        if(job.prepare!=null) main.removeCallbacks(job.prepare);
        if(job.hide!=null) main.removeCallbacks(job.hide);
        if(job.timeout!=null) main.removeCallbacks(job.timeout);
        if(view.hasNoStill() && view.getVisibility()!=View.INVISIBLE) view.setVisibility(View.INVISIBLE);
        log(job,reason);
        if(notify) main.post(() -> job.done.accept(safe)); // outside SurfaceView traversal; controller rechecks play generation
    }

    void cancel() {if(current!=null) finish(current,"cancelled",false,false);}
    void setForeground(boolean foreground) {
        this.foreground=foreground;
        if(!foreground && current!=null) beginHide(current);
    }
    void close() {closed=true;cancel();}

    private void log(Job job,String step) {
        android.util.Log.i("V1StillWarm",step+" attempt="+job.id+" baseHolder="+job.beforeHolder+
            " holder="+holder+" uptime="+SystemClock.uptimeMillis());
    }
}
