package io.github.linghanliu.player;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.SurfaceView;
import android.view.View;

/** A bounded, owner-thread video visibility experiment; does not own or release a Surface. */
final class V1SurfaceCycle {
    private static final long TIMEOUT_MS=400;
    private final SurfaceView view;
    private final Handler main=new Handler(Looper.getMainLooper());
    private long holderGeneration, experiment;
    private boolean foreground, closed;
    private Cycle current;

    private static final class Cycle {
        final long id, generation, began;
        final Runnable done;
        boolean destroyed, shown;
        Runnable timeout, show;
        Cycle(long id,long generation,Runnable done) {
            this.id=id;this.generation=generation;this.done=done;began=SystemClock.uptimeMillis();
        }
    }

    V1SurfaceCycle(SurfaceView view) {this.view=view;}

    boolean request(Runnable done) {
        if(closed || !foreground || current!=null || view.getVisibility()!=View.VISIBLE ||
                !view.isShown() || !view.getHolder().getSurface().isValid()) return false;
        Cycle job=new Cycle(++experiment,holderGeneration,done);
        current=job;
        job.timeout=() -> finish(job, "timeout",true);
        main.postDelayed(job.timeout,TIMEOUT_MS);
        log(job,"hide");
        view.setVisibility(View.INVISIBLE);
        return true;
    }

    void onHolderDestroyed() {
        holderGeneration++;
        Cycle job=current;
        if(job==null) return;
        job.destroyed=true;
        log(job,"destroyed");
        if(job.show==null) {
            // Do not reenter surface creation while Android is dispatching destruction.
            job.show=() -> {
                if(current!=job || !foreground) return;
                job.shown=true;
                log(job,"show");
                view.setVisibility(View.VISIBLE);
            };
            main.post(job.show);
        }
    }

    void onHolderCreated() {
        holderGeneration++;
        Cycle job=current;
        if(job==null) return;
        log(job,"created valid="+view.getHolder().getSurface().isValid());
        if(job.destroyed && job.shown && holderGeneration>job.generation &&
                view.getHolder().getSurface().isValid()) finish(job,"recreated",true);
    }

    private void finish(Cycle job,String reason,boolean resume) {
        if(job!=current) return;
        current=null; // detach ownership before potentially synchronous visibility callbacks
        if(job.timeout!=null) main.removeCallbacks(job.timeout);
        if(job.show!=null) main.removeCallbacks(job.show);
        if(view.getVisibility()!=View.VISIBLE) view.setVisibility(View.VISIBLE);
        log(job,reason);
        if(resume) job.done.run();
    }

    void cancel() {
        if(current!=null) finish(current,"cancelled",false);
    }
    void setForeground(boolean foreground) {
        this.foreground=foreground;
        if(!foreground && current!=null) finish(current,"background",true);
    }
    void close() {closed=true;cancel();}

    private void log(Cycle job,String phase) {
        android.util.Log.i("V1SurfaceCycle",phase+" cycle="+job.id+" beforeHolder="+job.generation+
            " holder="+holderGeneration+" elapsedMs="+(SystemClock.uptimeMillis()-job.began));
    }
}
