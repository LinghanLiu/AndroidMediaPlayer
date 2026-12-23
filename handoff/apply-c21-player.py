from pathlib import Path
d=Path(r'D:\Unity\Project\AndroidMediaPlayer-v1-http-c21'); p=d/'app/src/main/java/io/github/linghanliu/player'
def edit(file,*changes):
 s=file.read_text('utf8')
 for a,b in changes:
  assert s.count(a)==1,(file,s.count(a),a)
  s=s.replace(a,b)
 file.write_bytes(s.encode())
edit(p/'PlaybackController.java',
('package io.github.linghanliu.player;','package io.github.linghanliu.player;\n\nimport androidmediaplayer.playlist.DevicePlayerSettingsStore;'),
('''void arm(long id,V1StillSurface.PostedFrame still,boolean incomingVideo);''','''void arm(long id,V1StillSurface.PostedFrame still,boolean incomingVideo,int fadeMs);'''),
('''boolean revealStill(Bitmap image,boolean fill,Runnable opaque,Runnable failed);''','''boolean revealStill(Bitmap image,boolean fill,int fadeMs,Runnable opaque,Runnable failed);'''),
('''private void replace(long id,boolean allowTransition,boolean incomingVideo,Runnable start) {''','''private void replace(long id,boolean allowTransition,boolean incomingVideo,int fadeMs,Runnable start) {'''),
('''if(allowTransition && !before.blank''','''if(allowTransition && fadeMs>0 && !before.blank'''),
('''switchEffects.arm(id,old,incomingVideo);''','''switchEffects.arm(id,old,incomingVideo,fadeMs);'''),
('''    long playStill(int durationMs,StillLoader loader,boolean animate) {
        return submit(id -> {''','''    long playStill(int durationMs,StillLoader loader,boolean animate) {
        return playStill(durationMs,loader,animate,DevicePlayerSettingsStore.DEFAULT_TRANSITION_DURATION_MS);
    }

    long playStill(int durationMs,StillLoader loader,boolean animate,int fadeMs) {
        return submit(id -> {'''),
('''            if(animate && switchEffects!=null && canKeepVideo()) {
                stageVideoStill(id,durationMs,loader);''','''            if(animate && fadeMs>0 && switchEffects!=null && canKeepVideo()) {
                stageVideoStill(id,durationMs,fadeMs,loader);'''),
('''replace(id,animate,false,() -> {''','''replace(id,animate,false,fadeMs,() -> {'''),
('''    long playStillUri(String pathOrUri,String mime,int durationMs) {''','''    long playStillUri(String pathOrUri,String mime,int durationMs,int fadeMs) {'''),
('''        });
    }

    // A non-destructive preflight''','''        },true,fadeMs);
    }

    // A non-destructive preflight'''),
('''IMAGE_STAGE_MS=3500L, FADE_HANDOFF_MS=1350L;''','''IMAGE_STAGE_MS=3500L, FADE_HANDOFF_MARGIN_MS=350L;'''),
('''        final int duration;
        final IjkMediaPlayer old;''','''        final int duration,fadeMs;
        final IjkMediaPlayer old;'''),
('''VideoStill(long id,long gen,int duration,IjkMediaPlayer old) {
            this.id=id;this.gen=gen;this.duration=duration;this.old=old;''','''VideoStill(long id,long gen,int duration,int fadeMs,IjkMediaPlayer old) {
            this.id=id;this.gen=gen;this.duration=duration;this.fadeMs=fadeMs;this.old=old;'''),
('''private void stageVideoStill(long id,int duration,StillLoader loader)''','''private void stageVideoStill(long id,int duration,int fadeMs,StillLoader loader)'''),
('''new VideoStill(id,generation,duration,player)''','''new VideoStill(id,generation,duration,fadeMs,player)'''),
('''switchEffects.revealStill(bitmap,fillWindow,''','''switchEffects.revealStill(bitmap,fillWindow,job.fadeMs,'''),
('''main.postDelayed(job.deadline,FADE_HANDOFF_MS);''','''main.postDelayed(job.deadline,job.fadeMs+FADE_HANDOFF_MARGIN_MS);'''),
('''switchEffects.arm(job.id,null,false);''','''switchEffects.arm(job.id,null,false,0);'''),
('''    public long playOwned(String pathOrUri,LoopMode mode,AutoCloseable lease,boolean animateFromStillToVideo) {
        return submit(id -> {''','''    public long playOwned(String pathOrUri,LoopMode mode,AutoCloseable lease,boolean animateFromStillToVideo) {
        return playOwned(pathOrUri,mode,lease,animateFromStillToVideo,DevicePlayerSettingsStore.DEFAULT_TRANSITION_DURATION_MS);
    }

    public long playOwned(String pathOrUri,LoopMode mode,AutoCloseable lease,boolean animateFromStillToVideo,int fadeMs) {
        return submit(id -> {'''),
('''replace(id,animateFromStillToVideo,true,() -> {''','''replace(id,animateFromStillToVideo,true,fadeMs,() -> {'''))
edit(p/'V1PlaybackPorts.java',
('''                int imageDuration=StillPlaybackClock.DEFAULT_DURATION_MS;''','''                int imageDuration=StillPlaybackClock.DEFAULT_DURATION_MS;
                int fadeMs=androidmediaplayer.playlist.DevicePlayerSettingsStore.DEFAULT_TRANSITION_DURATION_MS;'''),
('''                    imageDuration=s.settings.imageDurationMs;''','''                    imageDuration=s.settings.imageDurationMs;
                    fadeMs=s.settings.transitionDurationMs;'''),
('''playback.playStillUri(uri,imageMime,imageDuration);''','''playback.playStillUri(uri,imageMime,imageDuration,fadeMs);'''),
('''            },animateStill);''','''            },animateStill,s.settings.transitionDurationMs);'''),
('''lease,animate && kind==PlaylistPolicy.Media.VIDEO);''','''lease,animate && kind==PlaylistPolicy.Media.VIDEO,s.settings.transitionDurationMs);'''))
edit(p/'V1Crossfade.java',
('    static final long FADE_MS=1000L;\n',''),
('    private long readyDeadline;','    private long readyDeadline;\n    private int armedFadeMs;'),
('''public void arm(long nextId,V1StillSurface.PostedFrame frame,boolean video)''','''public void arm(long nextId,V1StillSurface.PostedFrame frame,boolean video,int fadeMs)'''),
('''if(closed || !foreground || frame==null ||''','''if(closed || !foreground || frame==null || fadeMs<=0 ||'''),
('''        incomingVideo=video;''','''        incomingVideo=video;
        armedFadeMs=fadeMs;'''),
('''public boolean revealStill(Bitmap image,boolean fill,Runnable opaque,Runnable failed) {
        if(closed || !foreground) return false;''','''public boolean revealStill(Bitmap image,boolean fill,int fadeMs,Runnable opaque,Runnable failed) {
        if(closed || !foreground || fadeMs<=0) return false;'''),
('''mediaReveal.start(image,fill,opaque,failed)''','''mediaReveal.start(image,fill,fadeMs,opaque,failed)'''),
('''        final boolean video=incomingVideo;''','''        final boolean video=incomingVideo;
        final int duration=armedFadeMs;'''),
('''+FADE_MS+" ms"''','''+duration+" ms"'''),
('''if(elapsed>=FADE_MS)''','''if(elapsed>=duration)'''),
('''1f-(float)elapsed/FADE_MS''','''1f-(float)elapsed/duration'''),
('''main.postDelayed(fadeLimit,FADE_MS+100L)''','''main.postDelayed(fadeLimit,duration+100L)'''),
('''        readyDeadline=0;''','''        readyDeadline=0;armedFadeMs=0;'''))
edit(p/'V1MediaReveal.java',
('''static final long FADE_MS=1000L, SURFACE_WAIT_MS=170L, SETTLE_MS=34L;''','''static final long SURFACE_WAIT_MS=170L, SETTLE_MS=34L;'''),
('''        final Runnable opaque,failed;''','''        final Runnable opaque,failed;
        final int durationMs;'''),
('''Job(V1StillSurface.PostedFrame frame,Runnable opaque,Runnable failed) {
            this.frame=frame;this.opaque=opaque;this.failed=failed;''','''Job(V1StillSurface.PostedFrame frame,int durationMs,Runnable opaque,Runnable failed) {
            this.frame=frame;this.durationMs=durationMs;this.opaque=opaque;this.failed=failed;'''),
('''boolean start(Bitmap image,boolean fill,Runnable opaque,Runnable failed) {
        if(active!=null || image.hasAlpha()''','''boolean start(Bitmap image,boolean fill,int fadeMs,Runnable opaque,Runnable failed) {
        if(active!=null || fadeMs<=0 || image.hasAlpha()'''),
('''new Job(new V1StillSurface.PostedFrame(image,getWidth(),getHeight(),fill),opaque,failed)''','''new Job(new V1StillSurface.PostedFrame(image,getWidth(),getHeight(),fill),fadeMs,opaque,failed)'''),
('''static int opacity(long millis) {return (int)Math.round(255d*Math.max(0L,Math.min(FADE_MS,millis))/FADE_MS);}''','''static int opacity(long millis,int durationMs) {
        if(durationMs<=0) return 255;
        return (int)Math.round(255d*Math.max(0L,Math.min(durationMs,millis))/durationMs);
    }'''),
('''opacity(now-job.started)''','''opacity(now-job.started,job.durationMs)'''),
('''log("first-translucent");''','''log("first-translucent durationMs="+job.durationMs);'''))
edit(p/'PlayerActivity.java',('V1 C20.4','V1 C21'))
edit(d/'app/build.gradle',('versionCode 32','versionCode 33'),('v1-http-c20.4','v1-http-c21'))
