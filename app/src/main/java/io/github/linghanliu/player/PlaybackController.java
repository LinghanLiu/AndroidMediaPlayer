package io.github.linghanliu.player;

import androidmediaplayer.playlist.DevicePlayerSettingsStore;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.SystemClock;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.Surface;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import tv.danmaku.ijk.media.player.IMediaPlayer;
import tv.danmaku.ijk.media.player.IjkMediaPlayer;

/** Android-only direct playback. All JNI commands, events and surface changes run on main. */
public final class PlaybackController implements AutoCloseable {
    public enum LoopMode { NONE, STANDARD, CONTINUOUS }
    public enum Phase { IDLE, PREPARING, PREPARED, STARTING, PLAYING, PAUSED, STOPPED, COMPLETED, ERROR }
    public enum EventType { ACCEPTED, PREPARING, PREPARED, PLAYING, PAUSED, STOPPED, SEEKED, COMPLETED, VOLUME_CHANGED, BLANK_CHANGED, LOOP_CHANGED, ERROR }

    public static final class Snapshot {
        public final Phase phase;
        public final String source, videoDecoder, error;
        public final long positionMs, durationMs;
        public final long playId;
        public final float volume, outputFps, decodeFps;
        public final boolean blank, videoOutputReady, imageOutputReady;
        public final String mediaKind;
        public final LoopMode requestedLoop, effectiveLoop;

        private Snapshot(Phase phase, String source, long positionMs, long durationMs, long playId,
                         float volume, boolean blank, LoopMode requestedLoop, LoopMode effectiveLoop,
                         String videoDecoder, String error, boolean videoOutputReady, boolean imageOutputReady,
                         String mediaKind, float outputFps, float decodeFps) {
            this.phase=phase; this.source=source; this.positionMs=positionMs; this.durationMs=durationMs;
            this.playId=playId; this.volume=volume; this.blank=blank; this.requestedLoop=requestedLoop;
            this.effectiveLoop=effectiveLoop; this.videoDecoder=videoDecoder; this.error=error; this.videoOutputReady=videoOutputReady;
            this.imageOutputReady=imageOutputReady; this.mediaKind=mediaKind;
            this.outputFps=outputFps; this.decodeFps=decodeFps;
        }
    }

    public static final class Event {
        public final long commandId;
        public final EventType type;
        public final Snapshot snapshot;
        public final String detail;
        private Event(long id, EventType type, Snapshot snapshot, String detail) {
            this.commandId=id; this.type=type; this.snapshot=snapshot; this.detail=detail;
        }
    }

    public interface Listener { void onEvent(Event event); }

    private final Context context;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Handler incoming = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final ExecutorService stillIo = Executors.newSingleThreadExecutor();
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final AtomicLong nextId = new AtomicLong();
    private Phase phase = Phase.IDLE;
    private String source = "", decoder = "", error = "";
    private long position, duration, playId, startId, seekId, pauseId;
    private float volume = 1f, outputFps, decodeFps;
    private boolean blank, closed, videoPresent, audioOnly, rendered, wantPlay, sawOutputWhilePaused;
    private boolean seekPending, previewSeekPending;
    private LoopMode requested = LoopMode.NONE, effective = LoopMode.NONE;
    private volatile Snapshot current = state();
    private Surface surface;
    private IjkMediaPlayer player;
    private SyncMediaCodecPlayer syncPlayer;
    private NdiLivePlayer ndiPlayer;
    private String activeNdiName, activeNdiUrl;
    private boolean externalMirror;
    private String pendingNdiName, pendingNdiUrl;
    private long pendingNdiId, pendingNdiGen;
    private SyncMediaCodecPlayer.ClockProvider syncClock;
    private boolean syncRenderClockEnabled;
    private final StandaloneLoopClock standaloneLoopClock = new StandaloneLoopClock();

    private static final class StandaloneLoopClock implements SyncMediaCodecPlayer.ClockProvider {
        private volatile long anchorNs = Long.MIN_VALUE;
        private volatile long pausedAtNs = 0L;
        void reset() { anchorNs = Long.MIN_VALUE; pausedAtNs = 0L; }
        void onPause() { if (pausedAtNs == 0L) pausedAtNs = System.nanoTime(); }
        void onResume() {
            long p = pausedAtNs;
            if (p > 0L && anchorNs != Long.MIN_VALUE) {
                anchorNs += (System.nanoTime() - p);
            }
            pausedAtNs = 0L;
        }
        void onSeek(long posMs) {
            anchorNs = System.nanoTime() - Math.max(0L, posMs) * 1_000_000L;
            pausedAtNs = 0L;
        }
        @Override public long localStartAnchorNs() { return anchorNs; }
        @Override public void reportRenderDriftMs(long driftMs) { }
        @Override public boolean isMasterRole() { return true; }
        @Override public long currentBarrierSeq() { return 0L; }
        @Override public void notifyFrame0Ready(long barrierSeq) {
            if (anchorNs == Long.MIN_VALUE) {
                anchorNs = System.nanoTime() + 25_000_000L;
            }
        }
    }
    private final VideoOutputProof videoOutputProof=new VideoOutputProof();
    private File staged, pendingFile;
    private AutoCloseable mediaLease;
    private final java.util.ArrayList<AutoCloseable> unreleasedNativeLeases = new java.util.ArrayList<>();
    private boolean initStarted, pendingLoaded, pendingVerified, continuousArmed;
    private long resumeAfterSurfaceSwapMs;
    private volatile long generation;
    private V1StillSurface stillSurface;
    interface SwitchEffects {
        V1StillSurface.PostedFrame retainStill();
        void prewarmVideoTail(File videoFile,long durationMs,int videoWidth,int videoHeight);
        void captureVideoFrame(File videoFile,long positionMs,long durationMs,int videoWidth,int videoHeight,
                               java.util.function.Consumer<V1StillSurface.PostedFrame> done);
        void arm(long id,V1StillSurface.PostedFrame still,boolean incomingVideo,int fadeMs);
        void onVideoFirstFrame(long id);
        void onVideoSurfaceLost();
        boolean revealStill(Bitmap image,boolean fill,int fadeMs,Runnable opaque,Runnable failed);
        void stillSurfacePosted();
        void cut();
    }
    private SwitchEffects switchEffects;
    void setSwitchEffects(SwitchEffects effect) { switchEffects=effect; }
    void setSyncRenderClock(boolean enabled, SyncMediaCodecPlayer.ClockProvider clock) {
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post(() -> setSyncRenderClock(enabled, clock)); return; }
        syncRenderClockEnabled = enabled;
        syncClock = clock;
    }
    private long captureToken;
    private Runnable pendingCaptureCancel;

    private void cancelPendingCapture() {
        captureToken++;
        Runnable cancel=pendingCaptureCancel;
        pendingCaptureCancel=null;
        if(cancel!=null) cancel.run();
    }

    private void replace(long id,boolean allowTransition,boolean incomingVideo,int fadeMs,Runnable start) {
        replace(id,allowTransition,incomingVideo,fadeMs,start,null);
    }

    private void replace(long id,boolean allowTransition,boolean incomingVideo,int fadeMs,Runnable start,Runnable onCancel) {
        cancelPendingCapture();
        cancelVideoStill();
        if(switchEffects!=null) {
            Snapshot before=current;
            if(allowTransition && incomingVideo && fadeMs>0 && !before.blank && before.videoOutputReady &&
                    !still && player!=null &&
                    (before.phase==Phase.PLAYING || before.phase==Phase.PAUSED || before.phase==Phase.COMPLETED)) {
                final long token=++captureToken;
                pendingCaptureCancel=onCancel;
                final File outFile=pendingFile;
                final long outDur=duration;
                final long outPos=before.phase==Phase.COMPLETED && outDur>0 ? outDur : position;
                final int outW=videoWidth>0 ? videoWidth : codedWidth;
                final int outH=videoHeight>0 ? videoHeight : codedHeight;
                try { if(player.isPlaying()) player.pause(); } catch(RuntimeException ignored) { }
                switchEffects.captureVideoFrame(outFile,outPos,outDur,outW,outH,frame -> {
                    if(closed || token!=captureToken) return;
                    pendingCaptureCancel=null;
                    switchEffects.arm(id,frame,true,fadeMs);
                    start.run();
                });
                return;
            }
            V1StillSurface.PostedFrame old=null;
            if(allowTransition && fadeMs>0 && !before.blank && before.imageOutputReady &&
                    (before.phase==Phase.PLAYING || before.phase==Phase.PAUSED || before.phase==Phase.COMPLETED))
                old=switchEffects.retainStill();
            // Arm null preserves the existing black curtain while new media prepares.
            switchEffects.arm(id,old,incomingVideo,fadeMs);
        }
        start.run();
    }
    private SurfaceViewGeometryListener videoGeometryListener;
    private java.util.function.IntConsumer videoRotationListener;
    private int videoRotationDegrees;
    private boolean fillWindow;
    private int videoWidth,videoHeight,videoSarNum,videoSarDen,codedWidth,codedHeight;

    @FunctionalInterface interface SurfaceViewGeometryListener {
        void changed(boolean fillWindow,double videoRatio);
    }
    void setVideoGeometryListener(SurfaceViewGeometryListener listener) {
        videoGeometryListener=listener;
        updateVideoGeometry();
    }
    void setVideoRotationListener(java.util.function.IntConsumer listener) {
        videoRotationListener=listener;
        if (listener != null) listener.accept(videoRotationDegrees);
    }
    private void setVideoRotation(int degrees) {
        int norm = ((degrees % 360) + 360) % 360;
        if (videoRotationDegrees == norm) return;
        videoRotationDegrees = norm;
        if (videoRotationListener != null) videoRotationListener.accept(norm);
    }
    void setFillWindow(boolean next) {
        if(Looper.myLooper()!=Looper.getMainLooper()) {main.post(() -> setFillWindow(next));return;}
        if(closed || fillWindow==next) return;
        if(switchEffects!=null) switchEffects.cut();
        if(videoStill!=null) videoStill.noFade=true;
        fillWindow=next;
        if(stillSurface!=null) stillSurface.setFillWindow(next);
        updateVideoGeometry();
    }
    private void updateVideoGeometry() {
        if(videoGeometryListener!=null) videoGeometryListener.changed(externalMirror ? false : fillWindow,
            DisplayGeometry.videoRatio(videoWidth,videoHeight,videoSarNum,videoSarDen,codedWidth,codedHeight));
    }
    private java.util.function.Consumer<Boolean> stillVisibility;
    private boolean still, stillPosted, welcomeProgram, infiniteStill;
    private StillPlaybackClock stillClock;
    private Bitmap stillBitmap;
    private boolean sharedRevealBitmap;
    private final Runnable stillEnd=this::onStillTimer;
    private int ndiDurationMs = -1;
    private long ndiStartedUptimeMs = 0L;
    private final Runnable ndiEnd = this::onNdiTimer;
    private final Runnable stillTick=new Runnable() {
        @Override public void run() {
            if(closed || !still || phase!=Phase.PLAYING) return;
            updateMetrics(); refresh();
            main.postDelayed(this,250L);
        }
    };

    @FunctionalInterface interface StillLoader { StillInput open() throws IOException; }
    static final class StillInput implements AutoCloseable {
        final File file; final String mime; final AutoCloseable hold; final boolean temporary;
        final Bitmap preRendered;
        StillInput(File file,String mime,AutoCloseable hold,boolean temporary) {
            this.file=file; this.mime=mime; this.hold=hold; this.temporary=temporary; this.preRendered=null;
        }
        StillInput(Bitmap preRendered, AutoCloseable hold) {
            this.file=null; this.mime="image/png"; this.hold=hold; this.temporary=false; this.preRendered=preRendered;
        }
        @Override public void close() { if(temporary && file!=null) discard(file); closeLease(hold); }
    }

    void setStillSurface(V1StillSurface view,java.util.function.Consumer<Boolean> visibility) {
        stillSurface=view; stillVisibility=visibility;
        if(view!=null) view.setFillWindow(fillWindow);
    }

    long playStill(int durationMs,StillLoader loader) {return playStill(durationMs,loader,true);}
    long playStill(int durationMs,StillLoader loader,boolean animate) {
        return playStill(durationMs,loader,animate,DevicePlayerSettingsStore.DEFAULT_TRANSITION_DURATION_MS);
    }

    long playWelcome(int durationMs, StillLoader loader, boolean animate, int fadeMs) {
        return playStillInternal(durationMs, loader, animate, fadeMs, true);
    }

    long playStill(int durationMs,StillLoader loader,boolean animate,int fadeMs) {
        return playStillInternal(durationMs, loader, animate, fadeMs, false);
    }

    private long playStillInternal(int durationMs,StillLoader loader,boolean animate,int fadeMs,boolean isWelcome) {
        return submit(id -> {
            if(!AndroidStillImageDecoder.supported()) {reject(id,"Still images require Android 9 or later.");return;}
            final boolean isInfinite = isWelcome && durationMs <= 0;
            final int effectiveDurMs = isInfinite ? StillPlaybackClock.MAX_DURATION_MS : durationMs;
            if(stillSurface==null || loader==null || effectiveDurMs<StillPlaybackClock.MIN_DURATION_MS ||
                    effectiveDurMs>StillPlaybackClock.MAX_DURATION_MS) {reject(id,"Invalid still image configuration");return;}
            if(player!=null && !still)
                android.util.Log.i("V1StillTransition","video-to-still animate="+animate+" gate="+videoStillGate());
            // Even at 0ms, keep an already visible video until the normal next still is ready.
            // The 0ms branch below never instantiates or draws an overlay.
            if(animate && switchEffects!=null && canKeepVideo() && !isWelcome) {
                cancelPendingCapture();
                stageVideoStill(id,effectiveDurMs,fadeMs,loader);
                return;
            }
            replace(id,animate,false,fadeMs,() -> {
            releaseSession();
            still=true; welcomeProgram=isWelcome; infiniteStill=isInfinite; stillClock=new StillPlaybackClock(effectiveDurMs);
            playId=startId=id; source=""; requested=effective=LoopMode.NONE;
            position=0; duration=isInfinite ? 0 : effectiveDurMs; decoder=error=""; phase=Phase.PREPARING; wantPlay=true;
            long gen=generation;
            emit(id,EventType.ACCEPTED,null);
            emit(id,EventType.PREPARING,null);
            main.postDelayed(() -> {
                if(generation==gen && (phase==Phase.PREPARING || phase==Phase.STARTING))
                    fail(id,"Timed out waiting for the still image output");
            },60_000L);
            stillIo.execute(() -> decodeStill(loader,gen,id));
            });
        });
    }

    long playStillUri(String pathOrUri,String mime,int durationMs) {
        return playStillUri(pathOrUri,mime,durationMs,DevicePlayerSettingsStore.DEFAULT_TRANSITION_DURATION_MS);
    }

    long playStillUri(String pathOrUri,String mime,int durationMs,int fadeMs) {
        return playStill(durationMs,() -> {
            Uri uri=Uri.parse(pathOrUri);
            String scheme=uri.getScheme();
            if(scheme==null || "file".equalsIgnoreCase(scheme)) {
                String path=scheme==null?pathOrUri:uri.getPath();
                if(path==null) throw new IOException("Invalid still source");
                return new StillInput(new File(path),mime,null,false);
            }
            if(!"content".equalsIgnoreCase(scheme)) throw new IOException("Expected local still image");
            File copy=File.createTempFile("v1-still-", ".img", context.getCacheDir());
            boolean transferred=false;
            try {
                try(InputStream in=context.getContentResolver().openInputStream(uri);
                        FileOutputStream out=new FileOutputStream(copy)) {
                    if(in==null) throw new IOException("Still source unavailable");
                    long bytes=0;
                    byte[] buffer=new byte[65536];
                    for(int n;(n=in.read(buffer))!=-1;) {
                        if(Thread.currentThread().isInterrupted()) throw new IOException("Still input cancelled");
                        bytes+=n;
                        if(bytes>AndroidStillImageDecoder.MAX_INPUT_BYTES) throw new IOException("Still input too large");
                        out.write(buffer,0,n);
                    }
                }
                transferred=true;
                return new StillInput(copy,mime,null,true);
            } finally {if(!transferred) discard(copy);}
        },true,fadeMs);
    }

    // A non-destructive preflight: old playback and its native lease stay live.
    private static final long IMAGE_STAGE_MS=3500L, FADE_HANDOFF_MARGIN_MS=350L, DIRECT_STILL_POST_MS=350L;
    private volatile VideoStill videoStill;
    private static final class VideoStill {
        final long id, gen;
        final int duration,fadeMs;
        final IjkMediaPlayer old;
        Bitmap bitmap;
        StillInput input;
        Runnable deadline;
        boolean reveal, frozenOld, noFade, play=true, directStarted, directPosted;
        VideoStill(long id,long gen,int duration,int fadeMs,IjkMediaPlayer old) {
            this.id=id;this.gen=gen;this.duration=duration;this.fadeMs=fadeMs;this.old=old;
        }
    }
    private boolean canKeepVideo() {
        return "ready".equals(videoStillGate());
    }
    private String videoStillGate() {
        if(player==null || still) return "no-outgoing-video";
        if(blank) return "blank";
        if(seekPending || previewSeekPending) return "seek";
        if(phase!=Phase.PLAYING && phase!=Phase.PAUSED && phase!=Phase.COMPLETED) return "not-playing-phase";
        if(surface==null || !surface.isValid()) return "surface-invalid";
        if(!videoOutputProof.matches(generation,player,surface) || !rendered || !videoPresent || audioOnly)
            return "await-current-video-render";
        return "ready";
    }
    private void stageVideoStill(long id,int duration,int fadeMs,StillLoader loader) {
        VideoStill superseded=videoStill;
        cancelVideoStill();
        if(superseded!=null && superseded.frozenOld && isActive(superseded.old,superseded.gen) && phase==Phase.PLAYING) {
            try {superseded.old.start();}
            catch(RuntimeException unavailable) {fail(id,"Could not resume previous video");return;}
        }
        switchEffects.cut();
        final VideoStill job=new VideoStill(id,generation,duration,fadeMs,player);
        videoStill=job;
        emit(id,EventType.ACCEPTED,null);
        job.deadline=() -> {
            if(videoStill==job) {
                cancelVideoStill();
                // Decode did not finish. It is safer to leave the existing video intact.
                reject(id,"Image preparation timed out; previous video retained.");
            }
        };
        main.postDelayed(job.deadline,IMAGE_STAGE_MS);
        stillIo.execute(() -> {
            StillInput in=null; Bitmap decoded=null; boolean delivered=false;
            try {
                if(videoStill!=job) return;
                in=loader.open();
                if(videoStill!=job) return;
                decoded=AndroidStillImageDecoder.decode(in.file,in.mime);
                if(videoStill!=job) return;
                if(job.fadeMs>0) {
                    Bitmap opaque=V1StillSurface.opaqueAgainstBlack(decoded);
                    if(opaque!=decoded) {decoded.recycle();decoded=opaque;}
                }
                StillInput owned=in; Bitmap pixels=decoded;
                delivered=main.post(() -> acceptVideoStill(job,owned,pixels));
            } catch(IOException | RuntimeException | OutOfMemoryError bad) {
                main.post(() -> {
                    if(videoStill==job) {
                        cancelVideoStill();
                        reject(id,"Image could not be prepared; previous video retained.");
                    }
                });
            } finally {
                if(!delivered) {if(decoded!=null) decoded.recycle();if(in!=null) in.close();}
            }
        });
    }
    private void acceptVideoStill(VideoStill job,StillInput input,Bitmap bitmap) {
        if(videoStill!=job || !isActive(job.old,job.gen)) {bitmap.recycle();input.close();return;}
        main.removeCallbacks(job.deadline);
        job.input=input;job.bitmap=bitmap;
        android.util.Log.i("V1StillTransition","image-prepared gate="+videoStillGate()+" interrupted="+job.noFade);
        if(job.fadeMs==0) {
            if(!job.noFade && canKeepVideo()) beginDirectStill(job);
            else commitVideoStill(job,false);
            return;
        }
        if(!job.noFade && canKeepVideo()) {
            try {if(phase==Phase.PLAYING && job.old.isPlaying()) {job.old.pause();job.frozenOld=true;}}
            catch(RuntimeException unavailable) {commitVideoStill(job,false);return;}
            job.reveal=switchEffects.revealStill(bitmap,fillWindow,job.fadeMs,
                () -> commitVideoStill(job,true), () -> commitVideoStill(job,false));
        }
        android.util.Log.i("V1StillTransition","reveal-armed="+job.reveal);
        if(!job.reveal) {commitVideoStill(job,false);return;}
        // If the View is gone or frame callbacks stall, finish as an ordinary hard cut.
        job.deadline=() -> {
            android.util.Log.i("V1StillTransition","reveal-watchdog");
            commitVideoStill(job,false);
        };
        main.postDelayed(job.deadline,job.fadeMs+FADE_HANDOFF_MARGIN_MS);
    }
    private void beginDirectStill(VideoStill job) {
        job.directStarted=true;
        job.deadline=() -> {
            android.util.Log.i("V1StillTransition","direct-still post deadline; falling back");
            commitVideoStill(job,false);
        };
        main.postDelayed(job.deadline,DIRECT_STILL_POST_MS);
        // It is the final normal still Surface, not an overlay. The old video remains
        // attached and running until the first normal still buffer is queued.
        stillSurface.present(job.bitmap,() -> {
            if(videoStill!=job || job.directPosted) return;
            job.directPosted=true;
            android.util.Log.i("V1StillTransition","direct-still normal Surface posted; cut now");
            // Leave the Surface callback traversal before detaching the video Surface.
            main.post(() -> commitVideoStill(job,false));
        });
    }

    private void commitVideoStill(VideoStill job,boolean keepOverlay) {
        if(videoStill!=job) return;
        videoStill=null;
        main.removeCallbacks(job.deadline);
        if(!keepOverlay && !job.directPosted && switchEffects!=null) switchEffects.arm(job.id,null,false,0);
        releaseSession(); // occurs only at alpha 1 (after a rendered-frame settle), or on fallback
        final long gen=generation;
        still=true;stillClock=new StillPlaybackClock(job.duration);stillBitmap=job.bitmap;sharedRevealBitmap=job.reveal;mediaLease=job.input;
        playId=startId=job.id; source=""; requested=effective=LoopMode.NONE;
        position=0;duration=job.duration;decoder=error="";wantPlay=job.play;
        phase=Phase.PREPARING;emit(job.id,EventType.PREPARING,null);
        phase=Phase.PREPARED;emit(job.id,EventType.PREPARED,null);
        if(wantPlay) {phase=Phase.STARTING;refresh();}
        else {phase=Phase.PAUSED;emit(pauseId,EventType.PAUSED,null);}
        stillVisibility.accept(true);
        if(job.directPosted) {
            stillPresented(gen); // existing final still buffer; do not repaint or insert a blackout
        } else {
            stillSurface.present(stillBitmap,() -> {
                stillPresented(gen);
                if(keepOverlay && generation==gen && switchEffects!=null) switchEffects.stillSurfacePosted();
            });
        }
        main.postDelayed(() -> {
            if(generation==gen && !stillPosted) fail(job.id,"Timed out waiting for the still image output");
        },2500L);
    }
    private void cancelVideoStill() {
        VideoStill job=videoStill;
        if(job==null) return;
        videoStill=null;
        main.removeCallbacks(job.deadline);
        if(job.directStarted && stillSurface!=null) stillSurface.present(null,null);
        // A View display list may reference pixels during reveal. Let Android/GC retire those.
        if(job.bitmap!=null && !job.reveal) job.bitmap.recycle();
        if(job.input!=null) job.input.close();
    }
    private void interruptVideoStill(boolean play) {
        VideoStill job=videoStill;
        if(job==null) return;
        job.noFade=true;job.play=play;
        if(job.bitmap!=null) commitVideoStill(job,false);
    }

    private void decodeStill(StillLoader loader,long gen,long id) {
        StillInput input=null;
        Bitmap image=null;
        boolean posted=false;
        final long barrierSeq = (syncRenderClockEnabled && syncClock != null) ? syncClock.currentBarrierSeq() : 0L;
        try {
            if(generation!=gen) return;
            input=loader.open();
            if(generation!=gen) return;
            image=input.preRendered!=null ? input.preRendered : AndroidStillImageDecoder.decode(input.file,input.mime);
            final Bitmap result=image;
            final StillInput sourceInput=input;
            posted=main.post(() -> {
                if(closed || generation!=gen) { result.recycle(); sourceInput.close(); return; }
                stillBitmap=result;
                mediaLease=sourceInput;
                phase=Phase.PREPARED;
                emit(playId,EventType.PREPARED,null);
                if(wantPlay) {phase=Phase.STARTING;refresh();}
                else {phase=Phase.PAUSED;emit(pauseId,EventType.PAUSED,null);}
                if (syncRenderClockEnabled && syncClock != null) {
                    syncClock.notifyFrame0Ready(barrierSeq);
                    presentStillAtSyncEpoch(gen, SystemClock.uptimeMillis());
                } else {
                    stillVisibility.accept(true);
                    stillSurface.present(stillBitmap,() -> stillPresented(gen));
                }
            });
        } catch(IOException | RuntimeException | OutOfMemoryError invalid) {
            main.post(() -> { if(!closed && generation==gen) fail(id,"Image rejected or unavailable (expected bounded PNG or JPEG)"); });
        } finally {
            if(!posted) {
                if(image!=null) image.recycle();
                if(input!=null) input.close();
            }
        }
    }

    /** Holds a decoded still image until MultiBoxSync's shared GO epoch so all boxes flip on the same frame. */
    private void presentStillAtSyncEpoch(long gen, long waitStartMs) {
        if (closed || generation != gen || !still || stillBitmap == null) return;
        SyncMediaCodecPlayer.ClockProvider clk = syncClock;
        if (clk == null || !syncRenderClockEnabled) {
            stillVisibility.accept(true);
            stillSurface.present(stillBitmap, () -> stillPresented(gen));
            return;
        }
        long anc = clk.localStartAnchorNs();
        long elapsedWait = SystemClock.uptimeMillis() - waitStartMs;
        if (anc == Long.MIN_VALUE && elapsedWait < 3500L) {
            main.postDelayed(() -> presentStillAtSyncEpoch(gen, waitStartMs), 8L);
            return;
        }
        if (anc != Long.MIN_VALUE) {
            long aheadMs = (anc - System.nanoTime()) / 1_000_000L;
            if (aheadMs > 12L && aheadMs < 2000L) {
                main.postDelayed(() -> presentStillAtSyncEpoch(gen, waitStartMs), Math.min(aheadMs - 8L, 30L));
                return;
            }
        }
        stillVisibility.accept(true);
        stillSurface.present(stillBitmap, () -> stillPresented(gen));
    }

    private void stillPresented(long gen) {
        if(closed || generation!=gen || !still) return;
        boolean first=!stillPosted;
        stillPosted=true;
        if(first && wantPlay && phase==Phase.STARTING) startStill();
        else refresh();
    }

    private void startStill() {
        if(!stillPosted) {phase=Phase.STARTING;refresh();return;}
        stillClock.start(SystemClock.uptimeMillis());
        position=stillClock.position(SystemClock.uptimeMillis());
        phase=Phase.PLAYING;
        emit(startId,EventType.PLAYING,"Image posted to its output surface");
        scheduleStill();
    }

    private void scheduleStill() {
        main.removeCallbacks(stillEnd);main.removeCallbacks(stillTick);
        if(phase!=Phase.PLAYING || stillClock==null) return;
        if(infiniteStill) {
            main.postDelayed(stillTick, 500L);
            return;
        }
        long remMs = stillClock.remaining(SystemClock.uptimeMillis());
        if (syncRenderClockEnabled && syncClock != null && duration > 0 && duration < StillPlaybackClock.MAX_DURATION_MS) {
            long anc = syncClock.localStartAnchorNs();
            if (anc != Long.MIN_VALUE) {
                long syncRemMs = (anc + duration * 1_000_000L - System.nanoTime()) / 1_000_000L;
                remMs = Math.max(0L, syncRemMs);
            }
        }
        main.postDelayed(stillEnd, remMs);
        main.postDelayed(stillTick,250L);
    }

    private void onStillTimer() {
        if(closed || !still || infiniteStill || stillClock==null || phase!=Phase.PLAYING) return;
        if (syncRenderClockEnabled && syncClock != null && duration > 0 && duration < StillPlaybackClock.MAX_DURATION_MS) {
            long anc = syncClock.localStartAnchorNs();
            if (anc != Long.MIN_VALUE) {
                long syncRemMs = (anc + duration * 1_000_000L - System.nanoTime()) / 1_000_000L;
                if (syncRemMs > 8L) { scheduleStill(); return; }
                stillClock.pause(SystemClock.uptimeMillis());
                position = duration;
                phase = Phase.COMPLETED; wantPlay = false;
                main.removeCallbacks(stillTick);
                emit(playId, EventType.COMPLETED, null);
                return;
            }
        }
        long now=SystemClock.uptimeMillis();
        if(stillClock.remaining(now)>0) {scheduleStill();return;}
        stillClock.pause(now);
        position=duration;
        phase=Phase.COMPLETED;wantPlay=false;
        main.removeCallbacks(stillTick);
        emit(playId,EventType.COMPLETED,null);
    }

    public PlaybackController(Context context) {
        this.context = context.getApplicationContext();
    }

    public void addListener(Listener listener) { listeners.addIfAbsent(listener); }
    public void removeListener(Listener listener) { listeners.remove(listener); }
    public Snapshot getState() { return current; }

    /** Owned by the SurfaceView holder. Do not release its Surface. */
    public void setSurface(Surface next) {
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post(() -> setSurface(next)); return; }
        if (closed) return;
        boolean surfaceChanged = (next != surface);
        if(surfaceChanged) {
            if(player==null) videoOutputProof.clear();
            else videoOutputProof.invalidateBinding(generation);
        }
        if(surfaceChanged && player!=null) {
            if(videoStill!=null) interruptVideoStill(videoStill.play);
            if(switchEffects!=null) switchEffects.onVideoSurfaceLost();
            if(rgaBridge!=null) { rgaBridge.close(); rgaBridge=null; }
        }
        surface = next;
        if (surfaceChanged && player != null && pendingFile != null && pendingLoaded) {
            // IjkMediaPlayer + RK3528 MediaCodec cannot reliably hot-swap SurfaceView <-> SurfaceTexture;
            // cleanly release and reopen at the current playback position when the new Surface arrives.
            boolean canResume = phase != Phase.COMPLETED && phase != Phase.STOPPED && phase != Phase.ERROR;
            if (canResume && position > 0L && (duration <= 0L || position < duration - 300L)) {
                resumeAfterSurfaceSwapMs = position;
            } else {
                resumeAfterSurfaceSwapMs = 0L;
            }
            IjkMediaPlayer old = player;
            player = null;
            initStarted = false;
            try { old.setSurface(null); } catch (RuntimeException ignored) { }
            try { old.release(); } catch (RuntimeException ignored) { }
            if (canResume && surface != null && surface.isValid()) {
                open(pendingFile, generation, effective == LoopMode.CONTINUOUS);
            }
        } else if (surfaceChanged && syncPlayer != null && pendingFile != null && pendingLoaded) {
            SyncMediaCodecPlayer oldSync = syncPlayer;
            syncPlayer = null;
            initStarted = false;
            oldSync.release();
            if (surface != null && surface.isValid()) {
                open(pendingFile, generation, effective == LoopMode.CONTINUOUS);
            }
        } else if (surfaceChanged && player != null && activeRemoteUrl != null) {
            boolean canResume = phase != Phase.COMPLETED && phase != Phase.STOPPED && phase != Phase.ERROR;
            if (canResume && position > 0L && (duration <= 0L || position < duration - 300L)) {
                resumeAfterSurfaceSwapMs = position;
            } else {
                resumeAfterSurfaceSwapMs = 0L;
            }
            IjkMediaPlayer old = player;
            player = null;
            initStarted = false;
            try { old.setSurface(null); } catch (RuntimeException ignored) { }
            try { old.release(); } catch (RuntimeException ignored) { }
            if (canResume) {
                if (surface != null && surface.isValid()) {
                    openRemoteIjkLocked(playId, generation, activeRemoteUrl);
                } else {
                    pendingRemoteUrl = activeRemoteUrl;
                    pendingRemoteId = playId;
                    pendingRemoteGen = generation;
                }
            }
        } else if (player != null) {
            try { player.setSurface(next); } catch (RuntimeException e) { fail(playId, "Could not attach output surface"); }
        } else if (surfaceChanged && ndiPlayer != null && activeNdiName != null) {
            NdiLivePlayer oldNdi = ndiPlayer;
            ndiPlayer = null;
            oldNdi.release();
            pendingNdiName = activeNdiName;
            pendingNdiUrl = activeNdiUrl;
            pendingNdiId = playId;
            pendingNdiGen = generation;
            if (surface != null && surface.isValid()) {
                startPendingNdi();
            }
        } else if (surface != null && pendingLoaded && !initStarted) {
            if (next.isValid()) open(pendingFile, generation, effective == LoopMode.CONTINUOUS);
        } else if (surface != null && next.isValid() && pendingNdiName != null && ndiPlayer == null) {
            startPendingNdi();
        } else if (surface != null && next.isValid() && pendingRemoteUrl != null && player == null) {
            String urlToOpen = pendingRemoteUrl;
            long idToOpen = pendingRemoteId;
            long genToOpen = pendingRemoteGen;
            pendingRemoteUrl = null;
            if (genToOpen == generation) openRemoteIjkLocked(idToOpen, genToOpen, urlToOpen);
        }
        if (surfaceChanged && surfaceChangeListener != null) {
            surfaceChangeListener.onSurfaceChanged(next);
        }
    }

    private volatile boolean projectionGlSurface = false;
    private Runnable glSurfaceResetCallback;
    private RkRga10BitBridge rgaBridge;
    void setProjectionGlSurface(boolean enabled) { projectionGlSurface = enabled; }
    void setGlSurfaceResetCallback(Runnable cb) { glSurfaceResetCallback = cb; }

    private String selectCodecForSurface(IMediaPlayer mp, String mime, int profile, int level) {
        String hardware = selectHardwareDecoder(mime);
        boolean rgaAvail = RkRga10BitBridge.isAvailable();
        android.util.Log.i("AmpRga10Bit", "selectCodec: mime=" + mime + " profile=" + profile
                + " gl=" + projectionGlSurface + " hw=" + hardware + " rgaAvail=" + rgaAvail);
        // HEVC RExt 4:4:4 (profile=4) is not supported by RK3528 rkvdec silicon;
        // return null so IjkPlayer cleanly uses FFmpeg SW decoding instead of black-screening on HW.
        if ("video/hevc".equalsIgnoreCase(mime) && profile == 4) {
            android.util.Log.i("AmpRga10Bit", "HEVC RExt 4:4:4 (profile=4) -> fallback to FFmpeg SW");
            return null;
        }
        // Attach RGA2 10-bit->8-bit bridge for all 10-bit 4:2:0 HEVC (Main10=2, HDR10=4096, HDR10+=8192)
        // on both ProjectionGlView and direct SurfaceView so RK3528 never feeds unsampleable nv12_10 (0x17)
        // buffers into Mali-450 GPU composition / rotated SurfaceView / scrcpy.
        boolean isHevc10Bit = "video/hevc".equalsIgnoreCase(mime)
                && (profile == 2 || profile == 4096 || profile == 8192);
        if (isHevc10Bit && hardware != null && rgaAvail) {
            final IjkMediaPlayer targetPlayer = (mp instanceof IjkMediaPlayer) ? (IjkMediaPlayer) mp : null;
            final long expectedGen = generation;
            final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
            main.post(() -> {
                try {
                    if (closed || player == null || player != targetPlayer || generation != expectedGen) return;
                    if (surface == null || !surface.isValid()) return;
                    if (rgaBridge != null) { rgaBridge.close(); rgaBridge = null; }
                    rgaBridge = new RkRga10BitBridge(surface);
                    player.setSurface(rgaBridge.getInputSurface());
                    // ImageReader drops MediaCodec's KEY_ROTATION SurfaceTexture transform; apply MP4 rotation in GL UV.
                    if (pendingFile != null) {
                        int rot = readVideoRotation(pendingFile);
                        if (rot != 0) setVideoRotation(rot);
                    }
                    android.util.Log.i("AmpRga10Bit", "Attached RK3528 RGA2 HW 10-bit->8-bit bridge for " + hardware
                            + " (gl=" + projectionGlSurface + ")");
                } catch (Throwable t) {
                    android.util.Log.w("AmpRga10Bit", "Failed to attach RGA2 bridge: " + t.getMessage());
                } finally {
                    latch.countDown();
                }
            });
            try { latch.await(500, java.util.concurrent.TimeUnit.MILLISECONDS); }
            catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        }
        if (hardware != null) return hardware;
        return IjkMediaPlayer.DefaultMediaCodecSelector.sInstance.onMediaCodecSelect(mp, mime, profile, level);
    }

    private static int readVideoRotation(File file) {
        android.media.MediaMetadataRetriever mmr = new android.media.MediaMetadataRetriever();
        try {
            mmr.setDataSource(file.getAbsolutePath());
            String r = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
            return r != null ? Integer.parseInt(r.trim()) : 0;
        } catch (RuntimeException ignored) {
            return 0;
        } finally {
            try { mmr.release(); } catch (Exception ignored) { }
        }
    }

    public interface SurfaceChangeListener { void onSurfaceChanged(Surface surface); }
    private volatile SurfaceChangeListener surfaceChangeListener;
    public void setSurfaceChangeListener(SurfaceChangeListener listener) { this.surfaceChangeListener = listener; }

    Surface currentSurface() { return surface; }

    /** Hand the hardware SurfaceView to an external zero-copy decoder (e.g. AirPlay Mirroring). */
    public long beginExternalMirror(String label) {
        return submit(id -> {
            cancelPendingCapture();
            cancelVideoStill();
            if (switchEffects != null) switchEffects.cut();
            releaseSession();
            externalMirror = true;
            playId = id;
            startId = id;
            source = label == null ? "AirPlay" : label;
            requested = LoopMode.NONE;
            effective = LoopMode.NONE;
            position = 0;
            duration = 0;
            decoder = "AirPlay";
            error = "";
            videoPresent = true;
            audioOnly = false;
            wantPlay = true;
            rendered = true;
            phase = Phase.PLAYING;
            emit(id, EventType.ACCEPTED, null);
            emit(id, EventType.PLAYING, "External mirror session active");
        });
    }

    public void updateExternalMirrorSize(int w, int h) {
        main.post(() -> {
            if (closed || !externalMirror || w <= 0 || h <= 0) return;
            videoWidth = w;
            videoHeight = h;
            updateVideoGeometry();
            refresh();
        });
    }

    public void endExternalMirror() {
        main.post(() -> {
            if (closed || !externalMirror) return;
            externalMirror = false;
            releaseSession();
            phase = Phase.STOPPED;
            emit(nextId.incrementAndGet(), EventType.STOPPED, "External mirror ended");
        });
    }

    /**
     * Play an HTTP/HTTPS/HLS stream URL or remote photo (used by DLNA and AirPlay).
     * Automatically routes image/* (e.g. phone gallery DLNA photos) to the still-image renderer
     * and video/audio/HLS streams to IjkMediaPlayer + HttpIjkDataSource.
     */
    private volatile long remoteProbeSeq = 0L;
    private final java.util.concurrent.atomic.AtomicReference<java.net.HttpURLConnection> activeRemoteConn =
            new java.util.concurrent.atomic.AtomicReference<>();
    private String activeRemoteUrl = null;
    private long activeRemoteUrlMs = 0L;
    private String pendingRemoteUrl = null;
    private long pendingRemoteId = 0L;
    private long pendingRemoteGen = 0L;

    private void abortActiveRemoteConn() {
        RemoteImageLoader.cancelTag(null);
        final java.net.HttpURLConnection oldConn = activeRemoteConn.getAndSet(null);
        if (oldConn != null) {
            io.execute(() -> {
                try { oldConn.disconnect(); } catch (RuntimeException ignored) { }
            });
        }
    }

    public long playRemoteUrl(String url, String title) {
        return playRemoteUrl(url, title, null);
    }

    public long playRemoteUrl(String url, String title, String thumbnailUrl) {
        return submit(id -> {
            if (url == null || !(url.startsWith("http://") || url.startsWith("https://"))) {
                reject(id, "Unsupported remote cast URL");
                return;
            }
            long now = android.os.SystemClock.uptimeMillis();
            if (url.equals(activeRemoteUrl)
                    && (phase == Phase.PREPARING || phase == Phase.STARTING || (still && phase == Phase.PLAYING))
                    && (now - activeRemoteUrlMs) < 3000L) {
                android.util.Log.d("AmpHttpIjk", "Deduped duplicate remote cast request: " + url);
                emit(id, EventType.ACCEPTED, null);
                return;
            }

            final long probeGen = ++remoteProbeSeq;
            abortActiveRemoteConn();
            activeRemoteUrl = url;
            activeRemoteUrlMs = now;

            final boolean keepCurrentStill = still && player == null;
            if (!keepCurrentStill) {
                cancelPendingCapture();
                cancelVideoStill();
                if (switchEffects != null) switchEffects.cut();
                releaseSession();
                // Restore probe tracking cleared by releaseSession()
                remoteProbeSeq = probeGen;
                activeRemoteUrl = url;
                activeRemoteUrlMs = now;
                playId = id;
                startId = id;
                source = (title != null && !title.isEmpty()) ? title : url;
                requested = LoopMode.NONE;
                effective = LoopMode.NONE;
                position = duration = 0;
                decoder = "";
                error = "";
                phase = Phase.PREPARING;
                wantPlay = true;
                emit(id, EventType.ACCEPTED, null);
                emit(id, EventType.PREPARING, null);
            } else {
                emit(id, EventType.ACCEPTED, null);
            }

            final long gen = generation;
            final java.util.concurrent.atomic.AtomicBoolean fullReady = new java.util.concurrent.atomic.AtomicBoolean(false);
            if (thumbnailUrl != null && !thumbnailUrl.isEmpty()) {
                Thread thumbThread = new Thread(() -> {
                    RemoteImageLoader.LoadedPhoto thumb = RemoteImageLoader.loadImage(
                            context, thumbnailUrl, "thumb-" + probeGen,
                            () -> closed || remoteProbeSeq != probeGen || fullReady.get());
                    if (thumb == null || thumb.bitmap == null) return;
                    if (closed || remoteProbeSeq != probeGen || fullReady.get()) {
                        thumb.bitmap.recycle();
                        return;
                    }
                    android.util.Log.i("AmpRemoteImg", "DLNA thumbnail preview ready ("
                            + (thumb.bytesLength / 1024) + "KB, dl=" + thumb.downloadMs + "ms, dec=" + thumb.decodeMs + "ms)");
                    final Bitmap thumbBmp = thumb.bitmap;
                    main.post(() -> {
                        if (closed || remoteProbeSeq != probeGen || fullReady.get()) {
                            thumbBmp.recycle();
                            return;
                        }
                        presentRemoteStill(id, thumbBmp);
                        activeRemoteUrl = url;
                        activeRemoteUrlMs = android.os.SystemClock.uptimeMillis();
                    });
                }, "AMP-remote-thumb");
                thumbThread.setDaemon(true);
                thumbThread.start();
            }
            Thread probe = new Thread(() -> {
                RemoteImageLoader.LoadedPhoto photo = RemoteImageLoader.loadImage(
                        context, url, probeGen, () -> closed || remoteProbeSeq != probeGen);
                if (closed || remoteProbeSeq != probeGen) {
                    if (photo != null && photo.bitmap != null) photo.bitmap.recycle();
                    return;
                }
                if (photo != null && photo.bitmap != null) {
                    fullReady.set(true);
                    RemoteImageLoader.cancelTag("thumb-" + probeGen);
                    final long postStart = android.os.SystemClock.uptimeMillis();
                    final Bitmap readyBmp = photo.bitmap;
                    final RemoteImageLoader.LoadedPhoto stats = photo;
                    main.post(() -> {
                        if (closed || remoteProbeSeq != probeGen) {
                            readyBmp.recycle();
                            return;
                        }
                        long tPresentStart = android.os.SystemClock.uptimeMillis();
                        presentRemoteStill(id, readyBmp);
                        long presentMs = android.os.SystemClock.uptimeMillis() - tPresentStart;
                        long totalMs = android.os.SystemClock.uptimeMillis() - now;
                        android.util.Log.i("AmpRemoteImg", "DLNA photo TIMING ("
                                + (stats.bytesLength / 1024) + "KB, "
                                + readyBmp.getWidth() + "x" + readyBmp.getHeight()
                                + ") | dl=" + stats.downloadMs + "ms"
                                + " | dec=" + stats.decodeMs + "ms"
                                + " | uiQueue=" + (tPresentStart - postStart) + "ms"
                                + " | present=" + presentMs + "ms"
                                + " | TOTAL=" + totalMs + "ms");
                        // Keep activeRemoteUrl set so late duplicate Play calls are still deduped
                        activeRemoteUrl = url;
                        activeRemoteUrlMs = android.os.SystemClock.uptimeMillis();
                    });
                    return;
                }
                main.post(() -> {
                    if (closed || remoteProbeSeq != probeGen) return;
                    if (keepCurrentStill) {
                        cancelPendingCapture();
                        cancelVideoStill();
                        if (switchEffects != null) switchEffects.cut();
                        releaseSession();
                        remoteProbeSeq = probeGen;
                        activeRemoteUrl = url;
                        activeRemoteUrlMs = android.os.SystemClock.uptimeMillis();
                        playId = id;
                        startId = id;
                        source = (title != null && !title.isEmpty()) ? title : url;
                        requested = LoopMode.NONE;
                        effective = LoopMode.NONE;
                        position = duration = 0;
                        decoder = "";
                        error = "";
                        phase = Phase.PREPARING;
                        wantPlay = true;
                        emit(id, EventType.PREPARING, null);
                    } else if (generation != gen) {
                        return;
                    }
                    openRemoteIjkLocked(id, generation, url);
                });
            }, "AMP-remote-probe");
            probe.setDaemon(true);
            probe.start();
        });
    }

    /**
     * Swap a remote DLNA/AirPlay photo in-place when already displaying a still image,
     * avoiding SurfaceView teardown/recreation and background thread hops on every photo swipe.
     */
    private void presentRemoteStill(long id, Bitmap readyBmp) {
        if (still && player == null && stillSurface != null) {
            Bitmap oldBmp = stillBitmap;
            boolean oldShared = sharedRevealBitmap;
            boolean oldRetained = stillSurface.isRetainedForTransition(oldBmp);
            stillBitmap = readyBmp;
            sharedRevealBitmap = false;
            welcomeProgram = false;
            stillClock = new StillPlaybackClock(StillPlaybackClock.MAX_DURATION_MS);
            playId = startId = id;
            position = 0;
            duration = StillPlaybackClock.MAX_DURATION_MS;
            phase = Phase.STARTING;
            wantPlay = true;
            stillPosted = false;
            final long gen = generation;
            stillSurface.present(readyBmp, () -> stillPresented(gen));
            if (oldBmp != null && oldBmp != readyBmp && !oldRetained && !oldShared) {
                oldBmp.recycle();
            }
            return;
        }
        playStill(StillPlaybackClock.MAX_DURATION_MS, () -> new StillInput(readyBmp, null), false);
    }

    private void openRemoteIjkLocked(long id, long gen, String url) {
        if (surface == null || !surface.isValid()) {
            pendingRemoteUrl = url;
            pendingRemoteId = id;
            pendingRemoteGen = gen;
            return;
        }
        pendingRemoteUrl = null;
        try {
                IjkMediaPlayer p = new IjkMediaPlayer();
                player = p;
                initStarted = true;
                p.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-all-videos", 1);
                p.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-hevc", 1);
                // When ProjectionGlView is active, disable MediaCodec auto-rotate so IjkPlayer always reports
                // the true MP4 rotation via MEDIA_INFO_VIDEO_ROTATION_CHANGED and GL rotates UV cleanly
                // (works uniformly for 8-bit OES, 10-bit RGA2, local files, and DLNA/AirPlay portrait videos).
                p.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-auto-rotate", projectionGlSurface ? 0 : 1);
                p.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "overlay-format", IjkMediaPlayer.SDL_FCC_RV32);
                p.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "framedrop", 5);
                p.setOption(IjkMediaPlayer.OPT_CATEGORY_CODEC, "skip_loop_filter", 48);
                p.setOption(IjkMediaPlayer.OPT_CATEGORY_CODEC, "threads", 4);
                p.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "enable-accurate-seek", 1);
                p.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "start-on-prepared", 0);
                p.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "render-wait-start", 0);
                p.setOnMediaCodecSelectListener(this::selectCodecForSurface);
                p.setScreenOnWhilePlaying(false);
                p.setSurface(surface);
                p.setDataSource(new HttpIjkDataSource(context, url));
                p.setVolume(volume, volume);
                p.setLooping(false);
                p.setOnPreparedListener(mp -> {
                    if (!isActive(p, gen)) return;
                    videoPresent = videoPresent || p.getVideoWidth() > 0;
                    updateMetrics();
                    if (videoWidth <= 0 || videoHeight <= 0) {
                        videoWidth = p.getVideoWidth();
                        videoHeight = p.getVideoHeight();
                    }
                    audioOnly = !videoPresent && videoWidth <= 0 && videoHeight <= 0;
                    updateVideoGeometry();
                    phase = Phase.PREPARED;
                    if (resumeAfterSurfaceSwapMs > 0L) {
                        long targetMs = resumeAfterSurfaceSwapMs;
                        resumeAfterSurfaceSwapMs = 0L;
                        try { p.seekTo(targetMs); } catch (RuntimeException ignored) { }
                    }
                    emit(playId, EventType.PREPARED, null);
                    if (wantPlay) startCurrent();
                    else { phase = Phase.PAUSED; emit(pauseId, EventType.PAUSED, null); }
                });
                p.setOnVideoSizeChangedListener((mp, w, h, n, d) -> {
                    if (!isActive(p, gen) || w < 1 || h < 1) return;
                    videoPresent = true;
                    audioOnly = false;
                    videoWidth = w;
                    videoHeight = h;
                    if (n > 0 && d > 0) { videoSarNum = n; videoSarDen = d; }
                    updateVideoGeometry();
                });
                p.setOnInfoListener((mp, what, extra) -> {
                    if (!isActive(p, gen)) return false;
                    if (what == IMediaPlayer.MEDIA_INFO_VIDEO_ROTATION_CHANGED) {
                        setVideoRotation(extra);
                        return true;
                    }
                    if (what == IMediaPlayer.MEDIA_INFO_VIDEO_SEEK_RENDERING_START) {
                        previewSeekPending = false;
                        refresh();
                        return true;
                    }
                    if (what == IMediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                        if (surface != null && surface.isValid()) {
                            videoOutputProof.record(gen, p, surface);
                            audioOnly = false;
                            if (switchEffects != null && wantPlay && (phase == Phase.STARTING || phase == Phase.PLAYING)) {
                                switchEffects.onVideoFirstFrame(playId);
                            }
                        }
                        videoPresent = true;
                        audioOnly = false;
                        previewSeekPending = false;
                        refresh();
                        outputHasStarted();
                        return true;
                    }
                    if (what == IMediaPlayer.MEDIA_INFO_AUDIO_RENDERING_START && audioOnly) {
                        outputHasStarted();
                        return true;
                    }
                    return false;
                });
                p.setOnCompletionListener(mp -> {
                    if (!isActive(p, gen)) return;
                    updateMetrics();
                    if (duration > 0) position = duration;
                    phase = Phase.COMPLETED;
                    wantPlay = false;
                    emit(playId, EventType.COMPLETED, null);
                });
                p.setOnSeekCompleteListener(mp -> {
                    if (!isActive(p, gen)) return;
                    seekPending = false;
                    previewSeekPending = false;
                    updateMetrics();
                    emit(seekId, EventType.SEEKED, null);
                });
                p.setOnErrorListener((mp, what, extra) -> {
                    if (isActive(p, gen)) fail(playId, "IJK cast stream error " + what + "/" + extra);
                    return true;
                });
                p.prepareAsync();
            } catch (RuntimeException | LinkageError e) {
                fail(id, "IJK could not open cast stream (" + e.getClass().getSimpleName() + ")");
            }
    }

    public long play(String pathOrUri) { return play(pathOrUri, LoopMode.CONTINUOUS); }

    public long play(String pathOrUri, LoopMode mode) { return playOwned(pathOrUri,mode,null); }

    /** Takes ownership at queue insertion. Only native release, cancellation or rejection releases it. */
    public long playOwned(String pathOrUri,LoopMode mode,AutoCloseable lease) {return playOwned(pathOrUri,mode,lease,false);}
    public long playOwned(String pathOrUri,LoopMode mode,AutoCloseable lease,boolean animateFromStillToVideo) {
        return playOwned(pathOrUri,mode,lease,animateFromStillToVideo,DevicePlayerSettingsStore.DEFAULT_TRANSITION_DURATION_MS);
    }

    public long playOwned(String pathOrUri,LoopMode mode,AutoCloseable lease,boolean animateFromStillToVideo,int fadeMs) {
        return submit(id -> {
            if (pathOrUri == null || pathOrUri.trim().isEmpty() || mode == null) {
                closeLease(lease); reject(id, "A local path or URI and loop mode are required"); return;
            }
            Uri uri = Uri.parse(pathOrUri);
            String scheme = uri.getScheme();
            if (scheme != null && !"content".equalsIgnoreCase(scheme) && !"file".equalsIgnoreCase(scheme)) {
                closeLease(lease); reject(id, "Only local paths, file:// or content:// sources are supported"); return;
            }
            replace(id,animateFromStillToVideo,true,fadeMs,() -> {
            releaseSession();
            mediaLease=lease;
            long gen = generation;
            playId=id; startId=id; source=pathOrUri; requested=mode;
            effective=mode == LoopMode.CONTINUOUS ? LoopMode.STANDARD : mode;
            position=duration=0; decoder=error=""; phase=Phase.PREPARING; wantPlay=true;
            emit(id, EventType.ACCEPTED, null);
            emit(id, EventType.PREPARING, null);
            main.postDelayed(() -> {
                if (generation == gen && (phase == Phase.PREPARING || phase == Phase.STARTING))
                    fail(playId, "Timed out waiting for preparation or first output");
            }, 60_000L);
            io.execute(() -> stageAndPrepare(uri, scheme, pathOrUri, gen, id));
            }, () -> { closeLease(lease); reject(id, "Superseded before video capture completed"); });
        }, () -> closeLease(lease));
    }

    public long playNdi(String ndiName, String urlAddress) {
        return playNdiOwned(ndiName, urlAddress, null, -1);
    }

    public long playNdiOwned(String ndiName, String urlAddress, AutoCloseable lease) {
        return playNdiOwned(ndiName, urlAddress, lease, -1);
    }

    public long playNdiOwned(String ndiName, String urlAddress, AutoCloseable lease, int durationLimitMs) {
        return submit(id -> {
            cancelPendingCapture();
            cancelVideoStill();
            if (switchEffects != null) switchEffects.cut();
            if (!NdiNative.isAvailable()) {
                closeLease(lease);
                reject(id, "NDI native library is unavailable");
                return;
            }
            releaseSession();
            mediaLease = lease;
            final long gen = generation;
            playId = id;
            startId = id;
            source = ndiName == null ? "" : ndiName;
            requested = LoopMode.NONE;
            effective = LoopMode.NONE;
            position = 0;
            ndiDurationMs = durationLimitMs > 0 ? durationLimitMs : -1;
            ndiStartedUptimeMs = SystemClock.uptimeMillis();
            duration = ndiDurationMs > 0 ? ndiDurationMs : 0;
            decoder = "NDI";
            error = "";
            videoPresent = true;
            audioOnly = false;
            wantPlay = true;
            phase = Phase.STARTING;
            pendingNdiName = ndiName == null ? "" : ndiName;
            pendingNdiUrl = urlAddress == null ? "" : urlAddress;
            pendingNdiId = id;
            pendingNdiGen = gen;
            emit(id, EventType.ACCEPTED, null);
            emit(id, EventType.PREPARING, null);
            if (ndiDurationMs > 0) {
                main.postDelayed(ndiEnd, ndiDurationMs);
            }
            if (surface != null && surface.isValid()) {
                startPendingNdi();
            } else {
                main.postDelayed(() -> {
                    if (!closed && generation == gen && pendingNdiName != null && ndiPlayer == null) {
                        if (surface != null && surface.isValid()) {
                            startPendingNdi();
                        } else {
                            fail(playId, "Playback display surface is not ready");
                        }
                    }
                }, 2500L);
            }
        }, () -> closeLease(lease));
    }

    private void startPendingNdi() {
        final String ndiName = pendingNdiName;
        final String urlAddress = pendingNdiUrl;
        final long id = pendingNdiId;
        final long gen = pendingNdiGen;
        if (ndiName == null || surface == null || !surface.isValid() || generation != gen) return;
        pendingNdiName = null;
        pendingNdiUrl = null;
        activeNdiName = ndiName;
        activeNdiUrl = urlAddress;
        NetworkSetupManager.ensureDualNicLocalRoutesAsync();
        final NdiLivePlayer[] holder = new NdiLivePlayer[1];
        NdiLivePlayer np = new NdiLivePlayer(ndiName, urlAddress, surface, new NdiLivePlayer.Callback() {
            @Override public void onFirstFrame(int w, int h) {
                main.post(() -> {
                    if (closed || ndiPlayer != holder[0] || generation != gen) return;
                    videoPresent = true;
                    videoWidth = w;
                    videoHeight = h;
                    updateVideoGeometry();
                    if (switchEffects != null) switchEffects.onVideoFirstFrame(id);
                    refresh();
                    outputHasStarted();
                });
            }
            @Override public void onSizeChanged(int w, int h) {
                main.post(() -> {
                    if (closed || ndiPlayer != holder[0] || generation != gen) return;
                    videoWidth = w;
                    videoHeight = h;
                    updateVideoGeometry();
                    refresh();
                });
            }
            @Override public void onError(String message) {
                main.post(() -> {
                    if (closed || ndiPlayer != holder[0] || generation != gen) return;
                    fail(playId, message);
                });
            }
        });
        holder[0] = np;
        ndiPlayer = np;
        np.startAsync();
    }

    public long pause() {
        return submit(id -> {
            if(videoStill!=null && videoStill.bitmap!=null) {
                pauseId=id;emit(id,EventType.ACCEPTED,null);interruptVideoStill(false);return;
            }
            if(videoStill!=null) interruptVideoStill(false);
            if (!(phase == Phase.PREPARING || phase == Phase.PREPARED || phase == Phase.STARTING || phase == Phase.PLAYING)) {
                reject(id, "Playback cannot be paused in " + phase); return;
            }
            wantPlay=false; pauseId=id;
            emit(id, EventType.ACCEPTED, null);
            if (phase == Phase.PREPARING) return;
            if(still) {
                long now=SystemClock.uptimeMillis();
                stillClock.pause(now); position=stillClock.position(now);
                main.removeCallbacks(stillEnd);main.removeCallbacks(stillTick);
                phase=Phase.PAUSED;emit(id,EventType.PAUSED,null);return;
            }
            if(syncPlayer!=null) {
                if (!syncRenderClockEnabled) standaloneLoopClock.onPause();
                syncPlayer.setPaused(true);
                updateMetrics();
                phase=Phase.PAUSED;
                emit(id,EventType.PAUSED,null);
                return;
            }
            try {
                if (player != null && player.isPlaying()) player.pause();
            }
            catch (RuntimeException e) { fail(id, "Pause failed"); return; }
            updateMetrics();
            phase=Phase.PAUSED;
            emit(id, EventType.PAUSED, null);
        });
    }

    public long resume() {
        return submit(id -> {
            if(videoStill!=null && videoStill.bitmap!=null) {
                interruptVideoStill(false);
            } else if(videoStill!=null) interruptVideoStill(true);
            if (!(phase == Phase.PREPARING || phase == Phase.PAUSED || phase == Phase.PREPARED)) {
                reject(id, "Playback cannot resume in " + phase); return;
            }
            wantPlay=true; startId=id;
            emit(id, EventType.ACCEPTED, null);
            if (phase != Phase.PREPARING) {
                if(still) startStill();
                else if(syncPlayer!=null) {
                    if (!syncRenderClockEnabled) standaloneLoopClock.onResume();
                    syncPlayer.setPaused(false);
                    phase=Phase.STARTING; refresh();
                    outputHasStarted();
                } else startCurrent();
            }
        });
    }

    public long stop() {
        return submit(id -> {
            cancelPendingCapture();
            cancelVideoStill();
            if(switchEffects!=null) switchEffects.cut();
            emit(id, EventType.ACCEPTED, null);
            releaseSession(); phase=Phase.STOPPED; position=duration=0; decoder=error="";
            emit(id, EventType.STOPPED, null);
        });
    }

    public long seek(long positionMs) {
        return submit(id -> {
            if(videoStill!=null) interruptVideoStill(videoStill.play);
            if(switchEffects!=null) switchEffects.cut();
            if(still && stillClock!=null) {
                if(!(phase==Phase.PLAYING || phase==Phase.PAUSED || phase==Phase.PREPARED || phase==Phase.STARTING) ||
                        !stillClock.seek(positionMs,SystemClock.uptimeMillis())) {reject(id,"Seek unavailable or outside the image duration");return;}
                emit(id,EventType.ACCEPTED,null);
                position=positionMs;
                emit(id,EventType.SEEKED,null);
                scheduleStill();return;
            }
            if(syncPlayer!=null) {
                if (positionMs < 0 || (duration > 0 && positionMs > duration) ||
                    !(phase == Phase.PREPARED || phase == Phase.PLAYING || phase == Phase.PAUSED || phase == Phase.STARTING)) {
                    reject(id, "Seek unavailable or outside the current duration"); return;
                }
                emit(id, EventType.ACCEPTED, null);
                if (!syncRenderClockEnabled) standaloneLoopClock.onSeek(positionMs);
                syncPlayer.seekTo(positionMs);
                position = positionMs;
                emit(id, EventType.SEEKED, null);
                return;
            }
            if (player == null || positionMs < 0 || (duration > 0 && positionMs > duration) ||
                !(phase == Phase.PREPARED || phase == Phase.PLAYING || phase == Phase.PAUSED || phase == Phase.STARTING || phase == Phase.COMPLETED)) {
                reject(id, "Seek unavailable or outside the current duration"); return;
            }
            seekPending=true; previewSeekPending=videoPresent; seekId=id;
            emit(id, EventType.ACCEPTED, null);
            try {
                player.seekTo(positionMs);
                position = positionMs;
                refresh();
            } catch (RuntimeException e) {
                seekPending=false; previewSeekPending=false; reject(id, "Seek failed");
            }
        });
    }

    public long setVolume(float next) {
        return submit(id -> {
            if (Float.isNaN(next) || next < 0f || next > 1f) { reject(id, "Volume must be in [0, 1]"); return; }
            emit(id, EventType.ACCEPTED, null);
            try {
                if (player != null) player.setVolume(next, next);
                if (syncPlayer != null) syncPlayer.setVolume(next);
            }
            catch (RuntimeException e) { reject(id, "Setting volume failed"); return; }
            volume=next;
            emit(id, EventType.VOLUME_CHANGED, null);
        });
    }

    /** Gently adjust playback speed (0.94x - 1.06x) for multi-box phase-locked sync. */
    public void setSpeed(float next) {
        if (Float.isNaN(next) || next < 0.5f || next > 2.0f) return;
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post(() -> setSpeed(next)); return; }
        if (closed || still || player == null) return;
        try { player.setSpeed(next); } catch (RuntimeException ignored) { }
    }

    /** If native continuity was not configured on open, the current session uses standard looping. */
    public long setLoopMode(LoopMode mode) {
        return submit(id -> {
            if (mode == null) { reject(id, "Loop mode is required"); return; }
            emit(id, EventType.ACCEPTED, null);
            LoopMode next=effectiveFor(mode);
            try {
                if (player != null) player.setLooping(next != LoopMode.NONE);
                if (syncPlayer != null) syncPlayer.setLooping(next != LoopMode.NONE);
            }
            catch (RuntimeException e) { reject(id, "Changing loop mode failed"); return; }
            requested=mode;
            effective=next;
            emit(id, EventType.LOOP_CHANGED,
                 mode == LoopMode.CONTINUOUS && next == LoopMode.STANDARD
                     ? "Continuous loop is unverified for this session; using standard loop" : null);
        });
    }

    private LoopMode effectiveFor(LoopMode mode) {
        if (mode != LoopMode.CONTINUOUS) return mode;
        return (initStarted ? continuousArmed : pendingVerified) ? LoopMode.CONTINUOUS : LoopMode.STANDARD;
    }

    public long setBlank(boolean next) {
        return submit(id -> {
            if(next) {
                cancelPendingCapture();
                if(switchEffects!=null) switchEffects.cut();
            }
            emit(id, EventType.ACCEPTED, null);
            blank=next;
            if(next && videoStill!=null) interruptVideoStill(videoStill.play);
            emit(id, EventType.BLANK_CHANGED, null);
        });
    }

    private interface Command { void run(long id); }
    private long submit(Command action) { return submit(action, () -> { }); }

    private long submit(Command action,Runnable discard) {
        long id = nextId.incrementAndGet();
        if(!incoming.post(() -> {
            if (!closed) action.run(id);
            else { discard.run(); reject(id, "Playback controller is closed"); }
        })) discard.run();
        return id;
    }

    private void stageAndPrepare(Uri uri, String scheme, String input, long gen, long id) {
        File temp = null;
        boolean transferred = false;
        try {
            if (generation != gen) return;
            File local;
            if ("content".equalsIgnoreCase(scheme)) {
                // This FFmpeg build only exposes file://. Copy the content URI to a private file.
                String last = uri.getLastPathSegment();
                String ext = last == null ? "" : last.replaceFirst("^.*[.]", ".");
                if (!ext.matches("[.][A-Za-z0-9]{1,8}")) ext=".media";
                temp=File.createTempFile("v1-play-", ext, context.getCacheDir());
                try (InputStream stream = context.getContentResolver().openInputStream(uri);
                     FileOutputStream output = new FileOutputStream(temp)) {
                    if (stream == null) throw new IOException("Provider returned no stream");
                    byte[] buffer=new byte[262144];
                    for (int n; (n=stream.read(buffer)) != -1;) {
                        if (generation != gen || Thread.currentThread().isInterrupted()) return;
                        output.write(buffer, 0, n);
                    }
                }
                local=temp;
            } else {
                String path = scheme == null ? input : uri.getPath();
                if (path == null) throw new IOException("Invalid local path");
                local=new File(path);
            }
            if (!local.isFile() || !local.canRead() || local.length() == 0) throw new IOException("Source unavailable or empty");
            boolean verified=local.length() <=  64L * 1024 * 1024
                    && IjkLoopPolicy.isVerifiedAsset(local);
            final File privateCopy=temp;
            main.post(() -> {
                if (closed || generation != gen) { discard(privateCopy); return; }
                staged=privateCopy;
                pendingFile=local;
                pendingLoaded=true;
                pendingVerified=verified;
                effective=effectiveFor(requested);
                if (surface != null && surface.isValid()) open(local, gen, effective == LoopMode.CONTINUOUS);
                else refresh();
            });
            transferred=true;
        } catch (IOException | SecurityException e) {
            main.post(() -> {
                if (generation == gen && !closed) fail(id, "Cannot read the local media source");
            });
        } finally {
            if (!transferred) discard(temp);
        }
    }

    private void open(File local, long gen, boolean verified) {
        initStarted=true; continuousArmed=verified;
        boolean useSyncClock = syncRenderClockEnabled && syncClock != null;
        boolean wantSeamlessSelfLoop = requested != LoopMode.NONE;
        if ((useSyncClock || wantSeamlessSelfLoop) && surface != null && surface.isValid()) {
            SyncMediaCodecPlayer.ClockProvider provider = useSyncClock ? syncClock : standaloneLoopClock;
            if (!useSyncClock) {
                standaloneLoopClock.reset();
                effective = LoopMode.CONTINUOUS;
            }
            openSyncMediaCodec(local, gen, verified, provider);
            return;
        }
        openIjk(local, gen, verified);
    }

    private void openSyncMediaCodec(File local, long gen, boolean verified, SyncMediaCodecPlayer.ClockProvider provider) {
        final SyncMediaCodecPlayer[] holder = new SyncMediaCodecPlayer[1];
        final SyncMediaCodecPlayer sp = new SyncMediaCodecPlayer(local, surface, requested != LoopMode.NONE,
                projectionGlSurface, provider, new SyncMediaCodecPlayer.Callback() {
            @Override public void onPrepared(int w, int h, long durMs, String decName) {
                main.post(() -> {
                    if (closed || syncPlayer != holder[0] || generation != gen) return;
                    videoPresent = true;
                    audioOnly = false;
                    videoWidth = w; videoHeight = h;
                    duration = Math.max(0L, durMs);
                    decoder = decName;
                    updateVideoGeometry();
                    phase = Phase.PREPARED;
                    emit(playId, EventType.PREPARED, null);
                    if (wantPlay) {
                        phase = Phase.STARTING;
                        refresh();
                    } else {
                        holder[0].setPaused(true);
                        phase = Phase.PAUSED;
                        emit(pauseId, EventType.PAUSED, null);
                    }
                });
            }
            @Override public void onRotation(int degrees) {
                main.post(() -> {
                    if (closed || syncPlayer != holder[0] || generation != gen) return;
                    setVideoRotation(degrees);
                });
            }
            @Override public void onFirstFrame() {
                main.post(() -> {
                    if (closed || syncPlayer != holder[0] || generation != gen) return;
                    videoPresent = true;
                    if (switchEffects != null && wantPlay && (phase == Phase.STARTING || phase == Phase.PLAYING))
                        switchEffects.onVideoFirstFrame(playId);
                    refresh();
                    outputHasStarted();
                });
            }
            @Override public void onCompleted() {
                main.post(() -> {
                    if (closed || syncPlayer != holder[0] || generation != gen) return;
                    updateMetrics();
                    phase = Phase.COMPLETED;
                    wantPlay = false;
                    emit(playId, EventType.COMPLETED, null);
                });
            }
            @Override public void onError(String message) {
                main.post(() -> {
                    if (closed || syncPlayer != holder[0] || generation != gen) return;
                    android.util.Log.w("SyncMediaCodec", "Falling back to IJK: " + message);
                    syncPlayer = null;
                    holder[0].release();
                    if (surface != null && surface.isValid()) openIjk(local, gen, verified);
                    else fail(playId, message);
                });
            }
        });
        holder[0] = sp;
        syncPlayer = sp;
        sp.setVolume(volume);
        sp.startAsync();
    }

    private void openIjk(File local, long gen, boolean verified) {
        try {
            IjkMediaPlayer p = new IjkMediaPlayer();
            player=p;
            p.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-all-videos", 1);
            p.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-hevc", 1);
            // When ProjectionGlView is active, rotate in GL UV via MEDIA_INFO_VIDEO_ROTATION_CHANGED.
            p.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-auto-rotate", projectionGlSurface ? 0 : 1);
            p.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "overlay-format", IjkMediaPlayer.SDL_FCC_RV32);
            p.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "framedrop", 5);
            p.setOption(IjkMediaPlayer.OPT_CATEGORY_CODEC, "skip_loop_filter", 48);
            p.setOption(IjkMediaPlayer.OPT_CATEGORY_CODEC, "threads", 4);
            p.setOnMediaCodecSelectListener(this::selectCodecForSurface);
            p.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "start-on-prepared", 0);
            // Explicit upstream default: never request a paused/pre-start rendering notification.
            p.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "render-wait-start", 0);
            p.setScreenOnWhilePlaying(false);
            p.setSurface(surface);
            p.setDataSource(local.getAbsolutePath());
            p.setVolume(volume, volume);
            p.setLooping(effective != LoopMode.NONE);
            if (verified) p.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "ijk-continuous-loop-ms",
                                      IjkLoopPolicy.VERIFIED_CYCLE_MS);
            p.setOnPreparedListener(mp -> {
                if (!isActive(p, gen)) return;
                // getVideoWidth can be unset until the first size notification.
                videoPresent=videoPresent || p.getVideoWidth() > 0;
                try {
                    tv.danmaku.ijk.media.player.MediaInfo info=p.getMediaInfo();
                    if (info != null && info.mMeta != null) {
                        videoPresent=videoPresent || info.mMeta.mVideoStream != null;
                        audioOnly=!videoPresent && info.mMeta.mAudioStream != null;
                        if(info.mMeta.mVideoStream!=null) {
                            codedWidth=info.mMeta.mVideoStream.mWidth;
                            codedHeight=info.mMeta.mVideoStream.mHeight;
                            if(videoSarNum<=0 || videoSarDen<=0) {
                                videoSarNum=info.mMeta.mVideoStream.mSarNum;
                                videoSarDen=info.mMeta.mVideoStream.mSarDen;
                            }
                        }
                    }
                } catch (RuntimeException ignored) { }
                updateMetrics();
                if(videoWidth<=0 || videoHeight<=0) {
                    videoWidth=p.getVideoWidth(); videoHeight=p.getVideoHeight();
                }
                updateVideoGeometry();
                phase=Phase.PREPARED;
                if (resumeAfterSurfaceSwapMs > 0L) {
                    long targetMs = resumeAfterSurfaceSwapMs;
                    resumeAfterSurfaceSwapMs = 0L;
                    try { p.seekTo(targetMs); } catch (RuntimeException ignored) { }
                }
                emit(playId, EventType.PREPARED,
                     requested == LoopMode.CONTINUOUS && effective == LoopMode.STANDARD
                       ? "Continuous loop is unverified for this source; using standard loop" : null);
                if (wantPlay) startCurrent();
                else { phase=Phase.PAUSED; emit(pauseId, EventType.PAUSED, null); }
            });
            p.setOnVideoSizeChangedListener((mp, w, h, n, d) -> {
                if(!isActive(p,gen) || w<1 || h<1) return;
                videoPresent=true;
                videoWidth=w;videoHeight=h;
                if(n>0 && d>0) {videoSarNum=n;videoSarDen=d;}
                updateVideoGeometry();
            });
            p.setOnInfoListener((mp, what, extra) -> {
                if (!isActive(p, gen)) return false;
                if (what == IMediaPlayer.MEDIA_INFO_VIDEO_ROTATION_CHANGED) {
                    if (rgaBridge == null || extra != 0) setVideoRotation(extra);
                    return true;
                }
                if (what == IMediaPlayer.MEDIA_INFO_VIDEO_SEEK_RENDERING_START) {
                    previewSeekPending=false;
                    refresh();
                    return true;
                }
                if (what == IMediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                    // The callback and rendering readiness belong to this active IJK generation.
                    // It signals submission to the Surface, not observed HDMI scanout.
                    if(surface!=null && surface.isValid()) {
                        videoOutputProof.record(gen,p,surface);
                        audioOnly=false; // real video output supersedes an earlier audio-only metadata guess
                        if(switchEffects!=null && wantPlay && (phase==Phase.STARTING || phase==Phase.PLAYING))
                            switchEffects.onVideoFirstFrame(playId);
                    }
                    videoPresent=true; previewSeekPending=false; refresh(); outputHasStarted(); return true;
                }
                if (what == IMediaPlayer.MEDIA_INFO_AUDIO_RENDERING_START && audioOnly) {
                    outputHasStarted(); return true;
                }
                return false;
            });
            p.setOnCompletionListener(mp -> {
                if (!isActive(p, gen)) return;
                updateMetrics();
                phase=Phase.COMPLETED;
                wantPlay=false;
                emit(playId, EventType.COMPLETED, null);
            });
            p.setOnSeekCompleteListener(mp -> {
                if (!isActive(p, gen) || !seekPending) return;
                seekPending=false;
                updateMetrics();
                emit(seekId, EventType.SEEKED, null);
            });
            p.setOnErrorListener((mp, what, extra) -> {
                if (isActive(p, gen)) fail(playId, "IJK playback error " + what + "/" + extra);
                return true;
            });
            p.prepareAsync();
        } catch (IOException | RuntimeException | LinkageError e) {
            fail(playId, "IJK could not open the source (" + e.getClass().getSimpleName() + ")");
        }
    }

    private void startCurrent() {
        if (player == null) return;
        final long gen=generation;
        final long id=startId;
        try {
            phase=Phase.STARTING;
            refresh();
            player.start();
            if (rendered || sawOutputWhilePaused) outputHasStarted();
            main.postDelayed(() -> {
                if (generation == gen && phase == Phase.STARTING && startId == id)
                    fail(id, "Timed out waiting for first output");
            }, 15_000L);
        } catch (RuntimeException e) { fail(id, "IJK start failed"); }
    }

    private void outputHasStarted() {
        rendered=true;
        if (!wantPlay || phase == Phase.PAUSED) { sawOutputWhilePaused=true; return; }
        if (phase != Phase.STARTING) return;
        phase=Phase.PLAYING;
        updateMetrics();
        emit(startId, EventType.PLAYING, videoPresent ? "Video rendering started" : "Audio rendering started");
        main.removeCallbacks(tick);
        main.postDelayed(tick, 250L);
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (closed || phase != Phase.PLAYING || (player == null && syncPlayer == null && ndiPlayer == null)) return;
            updateMetrics(); refresh();
            if (switchEffects != null && !still && pendingFile != null && duration > 1500 && duration - position <= 2500) {
                int w = videoWidth > 0 ? videoWidth : codedWidth;
                int h = videoHeight > 0 ? videoHeight : codedHeight;
                if (w > 4096 || h > 4096) switchEffects.prewarmVideoTail(pendingFile, duration, w, h);
            }
            main.postDelayed(this, 250L);
        }
    };

    private void updateMetrics() {
        if(still && stillClock!=null) {position=stillClock.position(SystemClock.uptimeMillis());outputFps=0f;decodeFps=0f;return;}
        if(ndiPlayer!=null) {
            position=0L; duration=0L;
            decoder="NDI";
            float out=ndiPlayer.getOutputFps();
            outputFps=Float.isFinite(out) && out >= 0f ? out : 0f;
            decodeFps=outputFps;
            return;
        }
        if(syncPlayer!=null) {
            position=Math.max(0L, syncPlayer.getCurrentPositionMs());
            if(syncPlayer.getDurationMs()>0) duration=syncPlayer.getDurationMs();
            decoder="MediaCodec";
            float out=syncPlayer.getOutputFps();
            outputFps=Float.isFinite(out) && out >= 0f ? out : 0f;
            decodeFps=outputFps;
            return;
        }
        if (player == null) return;
        try {
            position=Math.max(0, player.getCurrentPosition());
            duration=Math.max(0, player.getDuration());
            int result=player.getVideoDecoder();
            decoder=result == IjkMediaPlayer.FFP_PROPV_DECODER_MEDIACODEC ? "MediaCodec"
                    : result == IjkMediaPlayer.FFP_PROPV_DECODER_AVCODEC ? "FFmpeg" : "";
            float out=player.getVideoOutputFramesPerSecond();
            float dec=player.getVideoDecodeFramesPerSecond();
            outputFps=Float.isFinite(out) && out >= 0f ? out : 0f;
            decodeFps=Float.isFinite(dec) && dec >= 0f ? dec : 0f;
        } catch (RuntimeException ignored) { }
    }

    private boolean isActive(IjkMediaPlayer p, long gen) { return !closed && p == player && generation == gen; }

    private static String selectHardwareDecoder(String mime) {
        if (mime == null || mime.isEmpty()) return null;
        try {
            for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
                if (info.isEncoder()) continue;
                String name=info.getName().toLowerCase(java.util.Locale.ROOT);
                boolean hardware=Build.VERSION.SDK_INT >= 29 ? info.isHardwareAccelerated()
                    : !(name.startsWith("omx.google.") || name.startsWith("c2.android.") || name.startsWith("c2.google."));
                if (!hardware) continue;
                for (String type : info.getSupportedTypes()) if (mime.equalsIgnoreCase(type)) return info.getName();
            }
        } catch (RuntimeException ignored) { }
        return null;
    }

    private Snapshot state() {
        return new Snapshot(phase,source,position,duration,playId,volume,blank,requested,effective,decoder,error,
            videoPresent && rendered && !seekPending && !previewSeekPending,still && stillPosted,
            (ndiPlayer!=null || pendingNdiName!=null)?"ndi":still?(welcomeProgram?"welcome":"image"):videoPresent?"video":audioOnly?"audio":null,outputFps,decodeFps);
    }

    private void refresh() { current=state(); }

    private void emit(long id, EventType type, String detail) {
        refresh();
        Event event=new Event(id, type, current, detail);
        for (Listener listener : listeners) {
            try { listener.onEvent(event); } catch (RuntimeException ignored) { }
        }
    }

    private void reject(long id, String detail) { emit(id, EventType.ERROR, detail); }

    private void fail(long id, String detail) {
        updateMetrics();
        emitFailureAfterRelease(id, detail);
    }

    private void emitFailureAfterRelease(long id, String detail) {
        VideoStill waiting=videoStill;
        if(switchEffects!=null) switchEffects.cut();
        cancelVideoStill();
        if(waiting!=null) reject(waiting.id,"Previous video ended in error before image handoff.");
        releaseSession();
        phase=Phase.ERROR;
        error=detail;
        emit(id, EventType.ERROR, detail);
    }

    private void onNdiTimer() {
        if (closed || (ndiPlayer == null && pendingNdiName == null) || ndiDurationMs <= 0) return;
        if (phase != Phase.PLAYING && phase != Phase.STARTING && phase != Phase.PREPARING) return;
        position = ndiDurationMs;
        phase = Phase.COMPLETED;
        wantPlay = false;
        emit(playId, EventType.COMPLETED, null);
    }

    private void releaseSession() {
        videoOutputProof.clear();
        outputFps=0f; decodeFps=0f;
        videoWidth=videoHeight=videoSarNum=videoSarDen=codedWidth=codedHeight=0;
        setVideoRotation(0);
        updateVideoGeometry();
        generation++;
        main.removeCallbacks(tick);
        main.removeCallbacks(stillEnd);
        main.removeCallbacks(stillTick);
        main.removeCallbacks(ndiEnd);
        ndiDurationMs = -1;
        ndiStartedUptimeMs = 0L;
        if(still) {
            boolean retained=stillSurface!=null && stillSurface.isRetainedForTransition(stillBitmap);
            if(stillSurface!=null) stillSurface.present(null,null);
            if(stillVisibility!=null) stillVisibility.accept(false);
            // Once referenced by a View display list, let Android/GC own native bitmap retirement.
            if(stillBitmap!=null && !retained && !sharedRevealBitmap) stillBitmap.recycle();
            sharedRevealBitmap=false;
            stillBitmap=null;
            stillClock=null;stillPosted=false;still=false;welcomeProgram=false;infiniteStill=false;
        }
        pendingVerified=continuousArmed=pendingLoaded=initStarted=videoPresent=audioOnly=rendered=wantPlay=sawOutputWhilePaused=seekPending=previewSeekPending=externalMirror=false;
        resumeAfterSurfaceSwapMs=0L;
        pendingFile=null;
        final SyncMediaCodecPlayer oldSync=syncPlayer;
        syncPlayer=null;
        boolean needSurfaceReset = false;
        if(oldSync!=null) {
            oldSync.release();
            if (oldSync.usedRgaBridge()) needSurfaceReset = true;
        }
        final NdiLivePlayer oldNdi=ndiPlayer;
        ndiPlayer=null;
        activeNdiName=null;
        activeNdiUrl=null;
        pendingNdiName=null;
        pendingNdiUrl=null;
        remoteProbeSeq++;
        abortActiveRemoteConn();
        activeRemoteUrl=null;
        pendingRemoteUrl=null;
        if(oldNdi!=null) oldNdi.release();
        final IjkMediaPlayer old=player;
        player=null;
        final RkRga10BitBridge oldRga = rgaBridge;
        rgaBridge = null;
        AutoCloseable previousLease=mediaLease;
        mediaLease=null;
        boolean nativeReleased=true;
        if (old != null) {
            try { old.setSurface(null); } catch (RuntimeException ignored) { }
            try { old.release(); } catch (RuntimeException ignored) { nativeReleased=false; }
        }
        if (oldRga != null) {
            oldRga.close();
            needSurfaceReset = true;
        }
        if (needSurfaceReset && glSurfaceResetCallback != null) {
            surface = null;
            glSurfaceResetCallback.run();
        }
        if(nativeReleased) closeLease(previousLease);
        else if(previousLease!=null) {
            // Don't permit an HTTP delete if native code may still own the source file.
            unreleasedNativeLeases.add(previousLease);
            android.util.Log.w("V1Playback", "Native release failed; an owned media file remains protected for this process.");
        }
        discard(staged);
        staged=null;
    }

    private static void closeLease(AutoCloseable lease) {
        if(lease!=null) try { lease.close(); } catch(Exception ignored) {
            android.util.Log.w("V1Playback", "Could not release an owned media lease");
        }
    }

    private static void discard(File f) { if (f != null && !f.delete()) android.util.Log.w("V1Playback", "Could not remove an owned cached media file"); }

    @Override public void close() {
        incoming.post(() -> {
            if (closed) return;
            closed=true;
            cancelPendingCapture();
            cancelVideoStill();
            if(switchEffects!=null) switchEffects.cut();
            releaseSession();
            phase=Phase.STOPPED;
            refresh();
            listeners.clear();
            io.shutdownNow();
            stillIo.shutdownNow();
        });
    }
}








