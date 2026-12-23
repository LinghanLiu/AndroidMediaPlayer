from pathlib import Path
d=Path(r'D:\Unity\Project\AndroidMediaPlayer-v1-http-c20')
p=d/'app/src/main/java/io/github/linghanliu/player'
def change(file,*edits):
 s=file.read_text(encoding='utf-8')
 for a,b in edits:
  assert s.count(a)==1,(file,a,s.count(a))
  s=s.replace(a,b)
 file.write_bytes(s.encode())
f=p/'PlaybackController.java'
change(f,
('        void onVideoSurfaceLost();','''        void onVideoSurfaceLost();
        boolean revealStill(Bitmap image,boolean fill,Runnable opaque);
        void stillSurfacePosted();'''),
('        if(switchEffects!=null) {\n            Snapshot before=current;','''        cancelVideoStill();
        if(switchEffects!=null) {
            Snapshot before=current;'''),
('''            replace(id,animate,false,() -> {''','''            if(animate && switchEffects!=null && canKeepVideo()) {
                stageVideoStill(id,durationMs,loader);
                return;
            }
            replace(id,animate,false,() -> {'''),
('''    private void decodeStill(StillLoader loader,long gen,long id) {''','''    // A non-destructive preflight: old playback and its native lease stay live.
    private static final long IMAGE_STAGE_MS=3500L, FADE_HANDOFF_MS=1350L;
    private volatile VideoStill videoStill;
    private static final class VideoStill {
        final long id, gen;
        final int duration;
        final IjkMediaPlayer old;
        Bitmap bitmap;
        StillInput input;
        Runnable deadline;
        boolean reveal, noFade, play=true;
        VideoStill(long id,long gen,int duration,IjkMediaPlayer old) {
            this.id=id;this.gen=gen;this.duration=duration;this.old=old;
        }
    }
    private boolean canKeepVideo() {
        return player!=null && !still && rendered && videoPresent && !audioOnly && !blank &&
                !seekPending && !previewSeekPending && surface!=null && surface.isValid() &&
                (phase==Phase.PLAYING || phase==Phase.PAUSED || phase==Phase.COMPLETED);
    }
    private void stageVideoStill(long id,int duration,StillLoader loader) {
        cancelVideoStill();
        switchEffects.cut();
        final VideoStill job=new VideoStill(id,generation,duration,player);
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
        if(!job.noFade && canKeepVideo()) {
            try {if(phase==Phase.PLAYING && job.old.isPlaying()) job.old.pause();}
            catch(RuntimeException unavailable) {commitVideoStill(job,false);return;}
            job.reveal=switchEffects.revealStill(bitmap,fillWindow,() -> commitVideoStill(job,true));
        }
        if(!job.reveal) {commitVideoStill(job,false);return;}
        // If the View is gone or frame callbacks stall, finish as an ordinary hard cut.
        job.deadline=() -> commitVideoStill(job,false);
        main.postDelayed(job.deadline,FADE_HANDOFF_MS);
    }
    private void commitVideoStill(VideoStill job,boolean keepOverlay) {
        if(videoStill!=job) return;
        videoStill=null;
        main.removeCallbacks(job.deadline);
        if(!keepOverlay && switchEffects!=null) switchEffects.arm(job.id,null,false);
        releaseSession(); // occurs only at alpha 1 (after a rendered-frame settle), or on fallback
        final long gen=generation;
        still=true;stillClock=new StillPlaybackClock(job.duration);stillBitmap=job.bitmap;mediaLease=job.input;
        playId=startId=job.id; source=""; requested=effective=LoopMode.NONE;
        position=0;duration=job.duration;decoder=error="";wantPlay=job.play;
        phase=Phase.PREPARING;emit(job.id,EventType.PREPARING,null);
        phase=Phase.PREPARED;emit(job.id,EventType.PREPARED,null);
        if(wantPlay) {phase=Phase.STARTING;refresh();}
        else {phase=Phase.PAUSED;emit(pauseId,EventType.PAUSED,null);}
        stillVisibility.accept(true);
        stillSurface.present(stillBitmap,() -> {
            stillPresented(gen);
            if(keepOverlay && generation==gen && switchEffects!=null) switchEffects.stillSurfacePosted();
        });
        main.postDelayed(() -> {
            if(generation==gen && !stillPosted) fail(job.id,"Timed out waiting for the still image output");
        },2500L);
    }
    private void cancelVideoStill() {
        VideoStill job=videoStill;
        if(job==null) return;
        videoStill=null;
        main.removeCallbacks(job.deadline);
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

    private void decodeStill(StillLoader loader,long gen,long id) {'''),
('''        if(next==null && player!=null && switchEffects!=null) switchEffects.onVideoSurfaceLost();''','''        if(next==null && player!=null) {
            if(videoStill!=null) interruptVideoStill(videoStill.play);
            if(switchEffects!=null) switchEffects.onVideoSurfaceLost();
        }'''),
('''    public long pause() {
        return submit(id -> {''','''    public long pause() {
        return submit(id -> {
            if(videoStill!=null) interruptVideoStill(false);'''),
('''    public long resume() {
        return submit(id -> {''','''    public long resume() {
        return submit(id -> {
            if(videoStill!=null) interruptVideoStill(true);'''),
('''    public long stop() {
        return submit(id -> {''','''    public long stop() {
        return submit(id -> {
            cancelVideoStill();'''),
('''    public long seek(long positionMs) {
        return submit(id -> {''','''    public long seek(long positionMs) {
        return submit(id -> {
            if(videoStill!=null) interruptVideoStill(videoStill.play);'''),
('''                if(switchEffects!=null) switchEffects.cut();
            }
            emit(id, EventType.ACCEPTED, null);
            blank=next;''','''                if(switchEffects!=null) switchEffects.cut();
            }
            emit(id, EventType.ACCEPTED, null);
            blank=next;
            if(next && videoStill!=null) interruptVideoStill(videoStill.play);'''),
('''        if(closed || fillWindow==next) return;
        if(switchEffects!=null) switchEffects.cut();''','''        if(closed || fillWindow==next) return;
        if(switchEffects!=null) switchEffects.cut();
        if(videoStill!=null) videoStill.noFade=true;'''),
('''        if(switchEffects!=null) switchEffects.cut();
        releaseSession();
        phase=Phase.ERROR;''','''        VideoStill waiting=videoStill;
        if(switchEffects!=null) switchEffects.cut();
        cancelVideoStill();
        if(waiting!=null) reject(waiting.id,"Previous video ended in error before image handoff.");
        releaseSession();
        phase=Phase.ERROR;'''),
('''            closed=true;
            if(switchEffects!=null) switchEffects.cut();''','''            closed=true;
            cancelVideoStill();
            if(switchEffects!=null) switchEffects.cut();'''))
# Transfer shared HWUI bitmap ownership on commit instead of recycling under an in-flight display list.
change(f,('stillSurface.present(stillBitmap,() -> {\n            stillPresented(gen);','stillSurface.present(stillBitmap,() -> {\n            stillPresented(gen);'),
('    private Bitmap stillBitmap;','    private Bitmap stillBitmap;\n    private boolean sharedRevealBitmap;'),
('stillBitmap=job.bitmap;mediaLease=job.input;','stillBitmap=job.bitmap;sharedRevealBitmap=job.reveal;mediaLease=job.input;'),
('if(stillBitmap!=null && !retained) stillBitmap.recycle();','if(stillBitmap!=null && !retained && !sharedRevealBitmap) stillBitmap.recycle();\n            sharedRevealBitmap=false;'))
change(p/'V1Crossfade.java',
('import android.graphics.Canvas;','import android.graphics.Canvas;\nimport android.graphics.Bitmap;'),
('    private boolean fadePending, incomingVideo, videoFirstFrame;','    private boolean fadePending, incomingVideo, videoFirstFrame, revealingStill;'),
('''    void observe(PlaybackController.Event event) {''','''    @Override public boolean revealStill(Bitmap image,boolean fill,Runnable opaque) {
        if(closed || !foreground || plane.getWidth()<=0 || plane.getHeight()<=0) return false;
        cut();
        revealingStill=true;
        plane.frame=new V1StillSurface.PostedFrame(image,plane.getWidth(),plane.getHeight(),fill);
        plane.setAlpha(0f);
        plane.setVisibility(View.VISIBLE);plane.invalidate();
        preview.setTransitionActive(true);
        final long epoch=visualEpoch, began=SystemClock.uptimeMillis();
        fadeStep=() -> {
            if(epoch!=visualEpoch || !foreground) return;
            float alpha=Math.min(1f,(SystemClock.uptimeMillis()-began)/(float)FADE_MS);
            plane.setAlpha(alpha);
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

    void observe(PlaybackController.Event event) {'''),
('''        if(p.playId!=playId) return;''','''        if(revealingStill || p.playId!=playId) return;'''),
('''        fadePending=incomingVideo=videoFirstFrame=false;''','''        fadePending=incomingVideo=videoFirstFrame=revealingStill=false;'''))
change(p/'V1PlaybackPorts.java',
('''            if (lastPlaybackId<=0 || event.snapshot.playId!=lastPlaybackId) return;''','''            // Staging can fail while the previous video still owns the playback generation.
            if(pendingVisit && event.type==PlaybackController.EventType.ERROR &&
                    event.commandId==lastPlaybackId && event.snapshot.playId!=lastPlaybackId) {
                pendingVisit=false;targetEntry=committedEntry;lastPlaybackId=event.snapshot.playId;
            }
            if (lastPlaybackId<=0 || event.snapshot.playId!=lastPlaybackId) return;'''))
change(p/'PlayerActivity.java',('V1 C19','V1 C20'))
change(d/'app/build.gradle',('versionCode 24','versionCode 25'),('v1-http-c19','v1-http-c20'))
