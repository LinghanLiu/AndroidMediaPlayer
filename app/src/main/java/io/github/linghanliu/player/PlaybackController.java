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
        public final float volume;
        public final boolean blank, videoOutputReady, imageOutputReady;
        public final String mediaKind;
        public final LoopMode requestedLoop, effectiveLoop;

        private Snapshot(Phase phase, String source, long positionMs, long durationMs, long playId,
                         float volume, boolean blank, LoopMode requestedLoop, LoopMode effectiveLoop,
                         String videoDecoder, String error, boolean videoOutputReady, boolean imageOutputReady, String mediaKind) {
            this.phase=phase; this.source=source; this.positionMs=positionMs; this.durationMs=durationMs;
            this.playId=playId; this.volume=volume; this.blank=blank; this.requestedLoop=requestedLoop;
            this.effectiveLoop=effectiveLoop; this.videoDecoder=videoDecoder; this.error=error; this.videoOutputReady=videoOutputReady;
            this.imageOutputReady=imageOutputReady; this.mediaKind=mediaKind;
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
    private float volume = 1f;
    private boolean blank, closed, videoPresent, audioOnly, rendered, wantPlay, sawOutputWhilePaused;
    private boolean seekPending, previewSeekPending;
    private LoopMode requested = LoopMode.NONE, effective = LoopMode.NONE;
    private volatile Snapshot current = state();
    private Surface surface;
    private IjkMediaPlayer player;
    private final VideoOutputProof videoOutputProof=new VideoOutputProof();
    private File staged, pendingFile;
    private AutoCloseable mediaLease;
    private final java.util.ArrayList<AutoCloseable> unreleasedNativeLeases = new java.util.ArrayList<>();
    private boolean initStarted, pendingLoaded, pendingVerified, continuousArmed;
    private volatile long generation;
    private V1StillSurface stillSurface;
    interface SwitchEffects {
        V1StillSurface.PostedFrame retainStill();
        void arm(long id,V1StillSurface.PostedFrame still,boolean incomingVideo,int fadeMs);
        void onVideoFirstFrame(long id);
        void onVideoSurfaceLost();
        boolean revealStill(Bitmap image,boolean fill,int fadeMs,Runnable opaque,Runnable failed);
        void stillSurfacePosted();
        void cut();
    }
    private SwitchEffects switchEffects;
    void setSwitchEffects(SwitchEffects effect) { switchEffects=effect; }

    private void replace(long id,boolean allowTransition,boolean incomingVideo,int fadeMs,Runnable start) {
        cancelVideoStill();
        if(switchEffects!=null) {
            Snapshot before=current;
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
    private boolean fillWindow;
    private int videoWidth,videoHeight,videoSarNum,videoSarDen,codedWidth,codedHeight;

    @FunctionalInterface interface SurfaceViewGeometryListener {
        void changed(boolean fillWindow,double videoRatio);
    }
    void setVideoGeometryListener(SurfaceViewGeometryListener listener) {
        videoGeometryListener=listener;
        updateVideoGeometry();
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
        if(videoGeometryListener!=null) videoGeometryListener.changed(fillWindow,
            DisplayGeometry.videoRatio(videoWidth,videoHeight,videoSarNum,videoSarDen,codedWidth,codedHeight));
    }
    private java.util.function.Consumer<Boolean> stillVisibility;
    private boolean still, stillPosted;
    private StillPlaybackClock stillClock;
    private Bitmap stillBitmap;
    private boolean sharedRevealBitmap;
    private final Runnable stillEnd=this::onStillTimer;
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
        StillInput(File file,String mime,AutoCloseable hold,boolean temporary) {
            this.file=file; this.mime=mime; this.hold=hold; this.temporary=temporary;
        }
        @Override public void close() { if(temporary) discard(file); closeLease(hold); }
    }

    void setStillSurface(V1StillSurface view,java.util.function.Consumer<Boolean> visibility) {
        stillSurface=view; stillVisibility=visibility;
        if(view!=null) view.setFillWindow(fillWindow);
    }

    long playStill(int durationMs,StillLoader loader) {return playStill(durationMs,loader,true);}
    long playStill(int durationMs,StillLoader loader,boolean animate) {
        return playStill(durationMs,loader,animate,DevicePlayerSettingsStore.DEFAULT_TRANSITION_DURATION_MS);
    }

    long playStill(int durationMs,StillLoader loader,boolean animate,int fadeMs) {
        return submit(id -> {
            if(!AndroidStillImageDecoder.supported()) {reject(id,"Still images require Android 9 or later.");return;}
            if(stillSurface==null || loader==null || durationMs<StillPlaybackClock.MIN_DURATION_MS ||
                    durationMs>StillPlaybackClock.MAX_DURATION_MS) {reject(id,"Invalid still image configuration");return;}
            if(player!=null && !still)
                android.util.Log.i("V1StillTransition","video-to-still animate="+animate+" gate="+videoStillGate());
            // Even at 0ms, keep an already visible video until the normal next still is ready.
            // The 0ms branch below never instantiates or draws an overlay.
            if(animate && switchEffects!=null && canKeepVideo()) {
                stageVideoStill(id,durationMs,fadeMs,loader);
                return;
            }
            replace(id,animate,false,fadeMs,() -> {
            releaseSession();
            still=true; stillClock=new StillPlaybackClock(durationMs);
            playId=startId=id; source=""; requested=effective=LoopMode.NONE;
            position=0; duration=durationMs; decoder=error=""; phase=Phase.PREPARING; wantPlay=true;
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
        try {
            if(generation!=gen) return;
            input=loader.open();
            if(generation!=gen) return;
            image=AndroidStillImageDecoder.decode(input.file,input.mime);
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
                stillVisibility.accept(true);
                stillSurface.present(stillBitmap,() -> stillPresented(gen));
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
        main.postDelayed(stillEnd,stillClock.remaining(SystemClock.uptimeMillis()));
        main.postDelayed(stillTick,250L);
    }

    private void onStillTimer() {
        if(closed || !still || stillClock==null || phase!=Phase.PLAYING) return;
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
        if(next!=surface) {
            if(player==null) videoOutputProof.clear();
            else videoOutputProof.invalidateBinding(generation);
        }
        if(next!=surface && player!=null) {
            if(videoStill!=null) interruptVideoStill(videoStill.play);
            if(switchEffects!=null) switchEffects.onVideoSurfaceLost();
        }
        surface = next;
        if (player != null) {
            try { player.setSurface(next); } catch (RuntimeException e) { fail(playId, "Could not attach output surface"); }
        } else if (surface != null && pendingLoaded && !initStarted) {
            if (next.isValid()) open(pendingFile, generation, effective == LoopMode.CONTINUOUS);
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
        return enqueueVideo(pathOrUri,mode,lease,animateFromStillToVideo,fadeMs,true,()->true);
    }

    long prepareGroupOwned(String local, AutoCloseable hold, java.util.function.BooleanSupplier current) {
        return enqueueVideo(local,LoopMode.NONE,hold,false,0,false,current);
    }

    long beginGroupOwned(long expected, java.util.function.Consumer<Runnable> guard) {
        return submit(id -> {
            if (!syncOwned || syncStarted || playId!=expected || still || player==null || seekPending
                    || (phase!=Phase.PAUSED && phase!=Phase.PREPARED)) {reject(id,"Group video is no longer prepared");return;}
            guard.accept(() -> {
                syncStarted=true;wantPlay=true;startId=id;
                emit(id,EventType.ACCEPTED,null);
                startCurrent();
            });
        });
    }

    long stopGroupOwned(long expected) {
        return submit(id -> {
            if (!syncOwned || playId!=expected) return;
            if(switchEffects!=null) switchEffects.cut();
            releaseSession();phase=Phase.STOPPED;position=duration=0;emit(id,EventType.STOPPED,null);
        });
    }

    private boolean syncOwned,syncStarted;
    private long enqueueVideo(String pathOrUri,LoopMode mode,AutoCloseable lease,boolean animateFromStillToVideo,int fadeMs,boolean autoStart,java.util.function.BooleanSupplier current) {
        return submit(id -> {
            if(!current.getAsBoolean()){closeLease(lease);reject(id,"Group connection retired");return;}
            if(syncOwned&&autoStart){closeLease(lease);reject(id,"Stop synchronized playback first");return;}
            if (pathOrUri == null || pathOrUri.trim().isEmpty() || mode == null) {
                closeLease(lease); reject(id, "A local path or URI and loop mode are required"); return;
            }
            Uri uri = Uri.parse(pathOrUri);
            String scheme = uri.getScheme();
            if (scheme != null && !"content".equalsIgnoreCase(scheme) && !"file".equalsIgnoreCase(scheme)) {
                closeLease(lease); reject(id, "Only local paths, file:// or content:// sources are supported"); return;
            }
            replace(id,animateFromStillToVideo,true,fadeMs,() -> {
            if(!current.getAsBoolean()){closeLease(lease);reject(id,"Group connection retired");return;}
            releaseSession();
            mediaLease=lease;
            long gen = generation;
            playId=id; startId=id; source=pathOrUri; requested=mode;
            effective=mode == LoopMode.CONTINUOUS ? LoopMode.STANDARD : mode;
            position=duration=0; decoder=error=""; phase=Phase.PREPARING; wantPlay=autoStart; syncOwned=!autoStart; syncStarted=false;
            emit(id, EventType.ACCEPTED, null);
            emit(id, EventType.PREPARING, null);
            main.postDelayed(() -> {
                if (generation == gen && (phase == Phase.PREPARING || phase == Phase.STARTING))
                    fail(playId, "Timed out waiting for preparation or first output");
            }, 60_000L);
            io.execute(() -> stageAndPrepare(uri, scheme, pathOrUri, gen, id));
            });
        }, () -> closeLease(lease));
    }

    public long pause() {
        return submit(id -> {
            if(syncOwned){reject(id,"Stop synchronized playback first");return;}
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
            try { if (player != null && player.isPlaying()) player.pause(); }
            catch (RuntimeException e) { fail(id, "Pause failed"); return; }
            updateMetrics();
            phase=Phase.PAUSED;
            emit(id, EventType.PAUSED, null);
        });
    }

    public long resume() {
        return submit(id -> {
            if(syncOwned){reject(id,"Stop synchronized playback first");return;}
            if(videoStill!=null && videoStill.bitmap!=null) {
                interruptVideoStill(false);
            } else if(videoStill!=null) interruptVideoStill(true);
            if (!(phase == Phase.PREPARING || phase == Phase.PAUSED || phase == Phase.PREPARED)) {
                reject(id, "Playback cannot resume in " + phase); return;
            }
            wantPlay=true; startId=id;
            emit(id, EventType.ACCEPTED, null);
            if (phase != Phase.PREPARING) {if(still) startStill(); else startCurrent();}
        });
    }

    public long stop() {
        return submit(id -> {
            if(syncOwned){reject(id,"Stop synchronized playback first");return;}
            cancelVideoStill();
            if(switchEffects!=null) switchEffects.cut();
            emit(id, EventType.ACCEPTED, null);
            releaseSession(); phase=Phase.STOPPED; position=duration=0; decoder=error="";
            emit(id, EventType.STOPPED, null);
        });
    }

    public long seek(long positionMs) {
        return submit(id -> {
            if(syncOwned){reject(id,"Stop synchronized playback first");return;}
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
            if (player == null || positionMs < 0 || (duration > 0 && positionMs > duration) ||
                !(phase == Phase.PREPARED || phase == Phase.PLAYING || phase == Phase.PAUSED || phase == Phase.STARTING)) {
                reject(id, "Seek unavailable or outside the current duration"); return;
            }
            if (seekPending) { reject(id, "A seek is already pending"); return; }
            seekPending=true; previewSeekPending=videoPresent; seekId=id;
            emit(id, EventType.ACCEPTED, null);
            try {
                player.seekTo(positionMs);
            } catch (RuntimeException e) {
                seekPending=false; previewSeekPending=false; reject(id, "Seek failed");
            }
        });
    }

    public long setVolume(float next) {
        return submit(id -> {
            if (Float.isNaN(next) || next < 0f || next > 1f) { reject(id, "Volume must be in [0, 1]"); return; }
            emit(id, EventType.ACCEPTED, null);
            try { if (player != null) player.setVolume(next, next); }
            catch (RuntimeException e) { reject(id, "Setting volume failed"); return; }
            volume=next;
            emit(id, EventType.VOLUME_CHANGED, null);
        });
    }

    /** If native continuity was not configured on open, the current session uses standard looping. */
    public long setLoopMode(LoopMode mode) {
        return submit(id -> {
            if (mode == null) { reject(id, "Loop mode is required"); return; }
            emit(id, EventType.ACCEPTED, null);
            LoopMode next=effectiveFor(mode);
            try { if (player != null) player.setLooping(next != LoopMode.NONE); }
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
        try {
            IjkMediaPlayer p = new IjkMediaPlayer();
            player=p;
            p.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-all-videos", 1);
            p.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-hevc", 1);
            // Let the existing Android hardware decoder rotate the buffer, not app GL.
            p.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-auto-rotate", 1);
            p.setOnMediaCodecSelectListener((mp, mime, profile, level) -> {
                if ("video/hevc".equalsIgnoreCase(mime)) {
                    String hardware=selectHardwareHevc();
                    if (hardware != null) return hardware;
                }
                return IjkMediaPlayer.DefaultMediaCodecSelector.sInstance
                    .onMediaCodecSelect(mp, mime, profile, level);
            });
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
            if (closed || phase != Phase.PLAYING || player == null) return;
            updateMetrics(); refresh();
            main.postDelayed(this, 250L);
        }
    };

    private void updateMetrics() {
        if(still && stillClock!=null) {position=stillClock.position(SystemClock.uptimeMillis());return;}
        if (player == null) return;
        try {
            position=Math.max(0, player.getCurrentPosition());
            duration=Math.max(0, player.getDuration());
            int result=player.getVideoDecoder();
            decoder=result == IjkMediaPlayer.FFP_PROPV_DECODER_MEDIACODEC ? "MediaCodec"
                    : result == IjkMediaPlayer.FFP_PROPV_DECODER_AVCODEC ? "FFmpeg" : "";
        } catch (RuntimeException ignored) { }
    }

    private boolean isActive(IjkMediaPlayer p, long gen) { return !closed && p == player && generation == gen; }

    private static String selectHardwareHevc() {
        try {
            for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
                if (info.isEncoder()) continue;
                String name=info.getName().toLowerCase(java.util.Locale.ROOT);
                boolean hardware=Build.VERSION.SDK_INT >= 29 ? info.isHardwareAccelerated()
                    : !(name.startsWith("omx.google.") || name.startsWith("c2.android.") || name.startsWith("c2.google."));
                if (!hardware) continue;
                for (String type : info.getSupportedTypes()) if ("video/hevc".equalsIgnoreCase(type)) return info.getName();
            }
        } catch (RuntimeException ignored) { }
        return null;
    }

    private Snapshot state() {
        return new Snapshot(phase,source,position,duration,playId,volume,blank,requested,effective,decoder,error,
            videoPresent && rendered && !seekPending && !previewSeekPending,still && stillPosted,
            still?"image":videoPresent?"video":audioOnly?"audio":null);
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

    private void releaseSession() {
        videoOutputProof.clear();
        videoWidth=videoHeight=videoSarNum=videoSarDen=codedWidth=codedHeight=0;
        updateVideoGeometry();
        generation++;
        main.removeCallbacks(tick);
        main.removeCallbacks(stillEnd);
        main.removeCallbacks(stillTick);
        if(still) {
            boolean retained=stillSurface!=null && stillSurface.isRetainedForTransition(stillBitmap);
            if(stillSurface!=null) stillSurface.present(null,null);
            if(stillVisibility!=null) stillVisibility.accept(false);
            // Once referenced by a View display list, let Android/GC own native bitmap retirement.
            if(stillBitmap!=null && !retained && !sharedRevealBitmap) stillBitmap.recycle();
            sharedRevealBitmap=false;
            stillBitmap=null;
            stillClock=null;stillPosted=false;still=false;
        }
        syncOwned=syncStarted=false; pendingVerified=continuousArmed=pendingLoaded=initStarted=videoPresent=audioOnly=rendered=wantPlay=sawOutputWhilePaused=seekPending=previewSeekPending=false;
        pendingFile=null;
        final IjkMediaPlayer old=player;
        player=null;
        AutoCloseable previousLease=mediaLease;
        mediaLease=null;
        boolean nativeReleased=true;
        if (old != null) {
            try { old.setSurface(null); } catch (RuntimeException ignored) { }
            try { old.release(); } catch (RuntimeException ignored) { nativeReleased=false; }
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








