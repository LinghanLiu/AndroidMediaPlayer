package io.github.linghanliu.player;

import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.view.PixelCopy;
import android.view.Surface;
import android.view.SurfaceView;

import java.io.ByteArrayOutputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

/** One on-demand sampled copy of the actual video Surface, never a playback render path. */
final class V1SurfacePreview implements AutoCloseable {
    static final long MIN_INTERVAL_NS=1_000_000_000L;
    static final long MAX_AGE_NS=2_000_000_000L;
    private static final int MAX_SIDE=640;
    private static final int JPEG_QUALITY=65;
    private static final int MAX_JPEG_BYTES=350_000;
    private final PlaybackController playback;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final ExecutorService encoder=Executors.newSingleThreadExecutor();
    private final AtomicBoolean requestQueued=new AtomicBoolean();
    private final PlaybackController.Listener playbackListener=event -> observe(event.snapshot);
    private volatile Frame latest;
    private volatile SurfaceView view,stillView;
    private volatile long epoch;
    private volatile boolean foreground,closed;
    private long lastStartNs;
    private boolean startedBefore;
    private boolean inFlight;
    private long lastPlayId;
    private boolean copiedStateEligible;
    private String lastKind;

    static final class Frame {
        final byte[] jpeg;
        final long capturedAtNs,epoch,playId;
        final int width,height;
        final String mediaKind;
        Frame(byte[] jpeg,long capturedAtNs,long epoch,long playId,int width,int height,String mediaKind) {
            this.jpeg=jpeg; this.capturedAtNs=capturedAtNs; this.epoch=epoch; this.playId=playId;
            this.width=width; this.height=height; this.mediaKind=mediaKind;
        }
    }

    V1SurfacePreview(PlaybackController controller) {
        playback=controller;
        playback.addListener(playbackListener);
    }

    /** Must be dispatched for every holder creation, changed buffer and destruction. */
    void setSurfaceView(SurfaceView next) {
        if(Looper.myLooper()!=Looper.getMainLooper()) { main.post(() -> setSurfaceView(next)); return; }
        if(closed) return;
        invalidate();
        view=next;
    }

    void setStillView(SurfaceView next) {
        if(Looper.myLooper()!=Looper.getMainLooper()) {main.post(() -> setStillView(next));return;}
        if(closed) return;
        stillView=next;invalidate();
    }

    void stillSurfaceChanged() {
        if(Looper.myLooper()!=Looper.getMainLooper()) {main.post(this::stillSurfaceChanged);return;}
        if(!closed) invalidate();
    }

    void setForeground(boolean next) {
        if(Looper.myLooper()!=Looper.getMainLooper()) { main.post(() -> setForeground(next)); return; }
        if(closed || foreground==next) return;
        foreground=next;
        invalidate();
    }

    void request() {
        if(closed || !foreground || !requestQueued.compareAndSet(false,true)) return;
        main.post(() -> {
            requestQueued.set(false);
            captureIfEligible();
        });
    }

    Frame frame() {
        Frame candidate=latest;
        PlaybackController.Snapshot p=playback.getState();
        if(candidate==null || closed || !foreground || !eligible(p) || surfaceFor(p)==null ||
            candidate.epoch!=epoch || candidate.playId!=p.playId ||
            !java.util.Objects.equals(candidate.mediaKind,p.mediaKind)) return null;
        long age=System.nanoTime()-candidate.capturedAtNs;
        return age>=0 && age<=MAX_AGE_NS ? candidate : null;
    }

    private static boolean eligible(PlaybackController.Snapshot p) {
        if(p.blank) return false;
        if("image".equals(p.mediaKind)) return p.imageOutputReady &&
            (p.phase==PlaybackController.Phase.PLAYING || p.phase==PlaybackController.Phase.PAUSED ||
             p.phase==PlaybackController.Phase.COMPLETED);
        return p.phase==PlaybackController.Phase.PLAYING && p.videoOutputReady;
    }

    private void observe(PlaybackController.Snapshot p) {
        boolean ready=eligible(p);
        if(lastPlayId!=p.playId || copiedStateEligible!=ready || !java.util.Objects.equals(lastKind,p.mediaKind)) {
            lastPlayId=p.playId; lastKind=p.mediaKind;
            copiedStateEligible=ready;
            invalidate();
        }
    }

    private void invalidate() {
        epoch++;
        latest=null;
    }

    private SurfaceView surfaceFor(PlaybackController.Snapshot p) {
        return "image".equals(p.mediaKind)?stillView:view;
    }

    private void captureIfEligible() {
        PlaybackController.Snapshot p=playback.getState();
        SurfaceView v=surfaceFor(p);
        observe(p);
        if(closed || !foreground || inFlight || !eligible(p) || v==null || !v.isShown()) return;
        Surface surface=v.getHolder().getSurface();
        if(surface==null || !surface.isValid()) return;
        long now=System.nanoTime();
        if(startedBefore && now-lastStartNs<MIN_INTERVAL_NS) return;
        Rect frame=v.getHolder().getSurfaceFrame();
        int ww=frame.width(),hh=frame.height();
        if(ww<2 || hh<2) return;
        double scale=Math.min(1d,MAX_SIDE/(double)Math.max(ww,hh));
        int width=Math.max(1,(int)Math.round(ww*scale)),height=Math.max(1,(int)Math.round(hh*scale));
        Bitmap target;
        try {
            target=Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888);
        } catch(IllegalArgumentException | OutOfMemoryError allocationFailed) {
            lastStartNs=now; startedBefore=true; latest=null; return;
        }
        inFlight=true;
        lastStartNs=now;
        startedBefore=true;
        final long requestEpoch=epoch, playId=p.playId;
        final String mediaKind=p.mediaKind;
        try {
            PixelCopy.request(v,target,result -> {
                if(result!=PixelCopy.SUCCESS || !isCurrent(requestEpoch,playId)) {
                    target.recycle();
                    finish(requestEpoch,playId,null);
                    return;
                }
                long capturedAt=System.nanoTime();
                try {
                    encoder.execute(() -> {
                        Frame ready=null;
                        try {
                            if(isCurrent(requestEpoch,playId) && ("image".equals(mediaKind) || !nearBlack(target))) {
                                ByteArrayOutputStream out=new ByteArrayOutputStream(32768);
                                if(target.compress(Bitmap.CompressFormat.JPEG,JPEG_QUALITY,out) &&
                                        out.size()>0 && out.size()<=MAX_JPEG_BYTES) {
                                    ready=new Frame(out.toByteArray(),capturedAt,requestEpoch,playId,width,height,mediaKind);
                                }
                            }
                        } catch(RuntimeException | OutOfMemoryError ignored) {
                            // Failed/blank readbacks are never advertised as a picture.
                        } finally { target.recycle(); }
                        Frame resultFrame=ready;
                        main.post(() -> finish(requestEpoch,playId,resultFrame));
                    });
                } catch(RejectedExecutionException stopped) {
                    target.recycle();
                    finish(requestEpoch,playId,null);
                }
            },main);
        } catch(IllegalArgumentException | IllegalStateException failed) {
            target.recycle();
            finish(requestEpoch,playId,null);
        }
    }

    private boolean isCurrent(long requestedEpoch,long playId) {
        PlaybackController.Snapshot p=playback.getState();
        return !closed && foreground && epoch==requestedEpoch && playId==p.playId && eligible(p);
    }

    private void finish(long requestedEpoch,long playId,Frame frame) {
        inFlight=false;
        if(isCurrent(requestedEpoch,playId)) latest=frame;
    }

    /** RK firmwares can return successful but uniformly black Surface pixels. Treat that as absent. */
    private static boolean nearBlack(Bitmap image) {
        int w=image.getWidth(),h=image.getHeight();
        for(int y=0;y<10;y++) for(int x=0;x<14;x++) {
            int p=image.getPixel((2*x+1)*w/28,(2*y+1)*h/20);
            if(Color.alpha(p)>0 && Math.max(Color.red(p),Math.max(Color.green(p),Color.blue(p)))>10) return false;
        }
        return true;
    }

    @Override public void close() {
        closed=true;
        latest=null;
        playback.removeListener(playbackListener);
        // Let a job already owning a bitmap finish/recycle. PixelCopy callbacks can still arrive.
        encoder.shutdown();
    }
}


