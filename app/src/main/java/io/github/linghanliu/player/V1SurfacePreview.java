package io.github.linghanliu.player;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.view.PixelCopy;
import android.view.Surface;
import android.view.SurfaceView;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.util.concurrent.atomic.AtomicBoolean;

/** One on-demand sampled copy of the actual video Surface, never a playback render path. */
final class V1SurfacePreview implements AutoCloseable {
    static final long MIN_INTERVAL_NS=100_000_000L; // Up to 10 FPS, adaptive under load.
    private static final long MMR_FALLBACK_INTERVAL_NS=650_000_000L; // ~1.5 FPS for AFBC 4K/8K videos
    static final long MAX_AGE_NS=2_000_000_000L;
    private static final int MAX_SIDE=480;
    private static final int JPEG_QUALITY=58;
    private static final int MAX_JPEG_BYTES=250_000;
    private final PlaybackController playback;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final HandlerThread copyThread;
    private final Handler copyHandler;
    private final AtomicBoolean requestQueued=new AtomicBoolean();
    private final PlaybackController.Listener playbackListener=event -> observe(event.snapshot);
    private volatile Frame latest;
    private volatile SurfaceView view;
    private volatile V1StillSurface stillView;
    private boolean fillVideo;
    private double videoRatio;
    private volatile long epoch;
    private volatile boolean foreground,closed,transitionActive;
    private long lastStartNs;
    private boolean startedBefore;
    private volatile boolean inFlight;
    private long lastPlayId;
    private boolean copiedStateEligible;
    private String lastKind;
    private volatile int consecutiveNearBlack;
    // Reused exclusively on copyThread while inFlight == true (and recycled on close).
    private Bitmap targetBuf;
    private Bitmap padBuf;
    private final Paint padPaint=new Paint();
    private final ByteArrayOutputStream jpegBuf=new ByteArrayOutputStream(32768);
    private MediaMetadataRetriever mmr;
    private String mmrSource;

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
        copyThread=new HandlerThread("AMP-preview-copy");
        copyThread.start();
        copyHandler=new Handler(copyThread.getLooper());
        playback.addListener(playbackListener);
    }

    /** Must be dispatched for every holder creation, changed buffer and destruction. */
    void setSurfaceView(SurfaceView next) {
        if(Looper.myLooper()!=Looper.getMainLooper()) { main.post(() -> setSurfaceView(next)); return; }
        if(closed) return;
        invalidate();
        view=next;
    }

    void setStillView(V1StillSurface next) {
        if(Looper.myLooper()!=Looper.getMainLooper()) {main.post(() -> setStillView(next));return;}
        if(closed) return;
        stillView=next;invalidate();
    }

    void setVideoAspect(boolean fill,double ratio) {
        if(closed || fillVideo==fill && Double.compare(videoRatio,ratio)==0) return;
        fillVideo=fill;videoRatio=ratio;
        invalidate();
    }

    void stillSurfaceChanged() {
        if(Looper.myLooper()!=Looper.getMainLooper()) {main.post(this::stillSurfaceChanged);return;}
        if(!closed) invalidate();
    }

    void setTransitionActive(boolean next) {
        if(closed || transitionActive==next) return;
        transitionActive=next;
        invalidate();
    }

    void setForeground(boolean next) {
        if(Looper.myLooper()!=Looper.getMainLooper()) { main.post(() -> setForeground(next)); return; }
        if(closed || foreground==next) return;
        foreground=next;
        invalidate();
    }

    void request() {
        if(closed || !foreground || transitionActive || inFlight || !requestQueued.compareAndSet(false,true)) return;
        main.post(() -> {
            requestQueued.set(false);
            captureIfEligible();
        });
    }

    Frame frame() {
        Frame candidate=latest;
        PlaybackController.Snapshot p=playback.getState();
        if(candidate==null || closed || !foreground || transitionActive || !eligible(p) || surfaceFor(p)==null ||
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
            consecutiveNearBlack=0;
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

    private Bitmap obtainTarget(int w,int h) {
        if(targetBuf!=null && !targetBuf.isRecycled() && targetBuf.getWidth()==w && targetBuf.getHeight()==h) {
            return targetBuf;
        }
        if(targetBuf!=null && !targetBuf.isRecycled()) targetBuf.recycle();
        targetBuf=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888);
        return targetBuf;
    }

    private Bitmap obtainPad(int w,int h) {
        if(padBuf!=null && !padBuf.isRecycled() && padBuf.getWidth()==w && padBuf.getHeight()==h) {
            return padBuf;
        }
        if(padBuf!=null && !padBuf.isRecycled()) padBuf.recycle();
        padBuf=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888);
        return padBuf;
    }

    private void captureIfEligible() {
        PlaybackController.Snapshot p=playback.getState();
        SurfaceView v=surfaceFor(p);
        observe(p);
        if(closed || !foreground || transitionActive || inFlight || !eligible(p) || v==null || !v.isShown()) return;
        if(v==stillView && !stillView.geometryReady()) return;
        Surface surface=v.getHolder().getSurface();
        if(surface==null || !surface.isValid()) return;
        long now=System.nanoTime();
        boolean useMmrFallback = !"image".equals(p.mediaKind) && consecutiveNearBlack >= 3 && resolveLocalFile(p.source) != null;
        long minInterval = useMmrFallback ? MMR_FALLBACK_INTERVAL_NS : MIN_INTERVAL_NS;
        if(startedBefore && now-lastStartNs<minInterval) return;
        Rect frame=v.getHolder().getSurfaceFrame();
        if(frame.width()<2 || frame.height()<2) return;
        int ww=v.getWidth(),hh=v.getHeight();
        if(ww<2 || hh<2) return;
        double scale=Math.min(1d,MAX_SIDE/(double)Math.max(ww,hh));
        final int width=Math.max(1,(int)Math.round(ww*scale)),height=Math.max(1,(int)Math.round(hh*scale));
        final DisplayGeometry.Bounds aperture=DisplayGeometry.fit(width,height,videoRatio,v==stillView || fillVideo);
        final boolean pad=aperture.width!=width || aperture.height!=height;

        if(useMmrFallback) {
            final File srcFile = resolveLocalFile(p.source);
            final long posUs = Math.max(0L, p.positionMs) * 1000L;
            final long requestEpoch=epoch, playId=p.playId;
            final String mediaKind=p.mediaKind;
            inFlight=true;
            lastStartNs=now;
            startedBefore=true;
            copyHandler.post(() -> captureViaRetriever(srcFile, posUs, aperture, width, height, pad, requestEpoch, playId, mediaKind));
            return;
        }

        final Bitmap target;
        try {
            target=obtainTarget(aperture.width,aperture.height);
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
                Frame ready=null;
                try {
                    if(result==PixelCopy.SUCCESS && isCurrent(requestEpoch,playId)) {
                        boolean black = !"image".equals(mediaKind) && nearBlack(target);
                        if (black) {
                            consecutiveNearBlack++;
                        } else {
                            consecutiveNearBlack = 0;
                            long capturedAt=System.nanoTime();
                            Bitmap formatted=target;
                            if(pad) {
                                formatted=obtainPad(width,height);
                                Canvas canvas=new Canvas(formatted);
                                canvas.drawColor(Color.BLACK);
                                canvas.drawBitmap(target,aperture.left,aperture.top,padPaint);
                            }
                            jpegBuf.reset();
                            if(formatted.compress(Bitmap.CompressFormat.JPEG,JPEG_QUALITY,jpegBuf) &&
                                    jpegBuf.size()>0 && jpegBuf.size()<=MAX_JPEG_BYTES) {
                                ready=new Frame(jpegBuf.toByteArray(),capturedAt,requestEpoch,playId,width,height,mediaKind);
                            }
                        }
                    }
                } catch(RuntimeException | OutOfMemoryError ignored) {
                    // Failed/blank readbacks are never advertised as a picture.
                } finally {
                    if(isCurrent(requestEpoch,playId) && ready!=null) latest=ready;
                    inFlight=false;
                }
            },copyHandler);
        } catch(IllegalArgumentException | IllegalStateException failed) {
            inFlight=false;
        }
    }

    private void captureViaRetriever(File srcFile, long posUs, DisplayGeometry.Bounds aperture,
                                     int width, int height, boolean pad,
                                     long requestEpoch, long playId, String mediaKind) {
        Frame ready=null;
        Bitmap decoded=null;
        try {
            if(!isCurrent(requestEpoch,playId)) return;
            String path=srcFile.getAbsolutePath();
            if(mmr==null || !path.equals(mmrSource)) {
                releaseMmr();
                MediaMetadataRetriever next=new MediaMetadataRetriever();
                next.setDataSource(path);
                mmr=next;
                mmrSource=path;
            }
            if(Build.VERSION.SDK_INT >= 27) {
                decoded=mmr.getScaledFrameAtTime(posUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                        aperture.width, aperture.height);
            } else {
                decoded=mmr.getFrameAtTime(posUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            }
            if(decoded!=null && isCurrent(requestEpoch,playId)) {
                long capturedAt=System.nanoTime();
                Bitmap formatted=decoded;
                if(pad || decoded.getWidth()!=width || decoded.getHeight()!=height) {
                    formatted=obtainPad(width,height);
                    Canvas canvas=new Canvas(formatted);
                    canvas.drawColor(Color.BLACK);
                    Rect dst=new Rect(aperture.left, aperture.top, aperture.left+aperture.width, aperture.top+aperture.height);
                    canvas.drawBitmap(decoded, null, dst, padPaint);
                }
                jpegBuf.reset();
                if(formatted.compress(Bitmap.CompressFormat.JPEG,JPEG_QUALITY,jpegBuf) &&
                        jpegBuf.size()>0 && jpegBuf.size()<=MAX_JPEG_BYTES) {
                    ready=new Frame(jpegBuf.toByteArray(),capturedAt,requestEpoch,playId,width,height,mediaKind);
                }
            }
        } catch(RuntimeException | OutOfMemoryError ignored) {
            releaseMmr();
        } finally {
            if(decoded!=null && !decoded.isRecycled()) decoded.recycle();
            if(isCurrent(requestEpoch,playId) && ready!=null) latest=ready;
            inFlight=false;
        }
    }

    private void releaseMmr() {
        if(mmr!=null) {
            try { mmr.release(); } catch(Exception ignored) { }
            mmr=null;
            mmrSource=null;
        }
    }

    private static File resolveLocalFile(String source) {
        if(source==null || source.isEmpty()) return null;
        try {
            Uri uri=Uri.parse(source);
            String scheme=uri.getScheme();
            String path=scheme==null ? source : ("file".equalsIgnoreCase(scheme) ? uri.getPath() : null);
            if(path==null || path.isEmpty()) return null;
            File f=new File(path);
            return f.isFile() ? f : null;
        } catch(RuntimeException ignored) {
            return null;
        }
    }

    private boolean isCurrent(long requestedEpoch,long playId) {
        PlaybackController.Snapshot p=playback.getState();
        return !closed && foreground && !transitionActive && epoch==requestedEpoch && playId==p.playId && eligible(p);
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
        copyHandler.post(() -> {
            releaseMmr();
            if(targetBuf!=null && !targetBuf.isRecycled()) targetBuf.recycle();
            if(padBuf!=null && !padBuf.isRecycled()) padBuf.recycle();
            targetBuf=null;
            padBuf=null;
            copyThread.quitSafely();
        });
    }
}
