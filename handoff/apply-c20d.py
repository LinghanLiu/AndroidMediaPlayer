from pathlib import Path
d=Path(r'D:\Unity\Project\AndroidMediaPlayer-v1-http-c20d'); p=d/'app/src/main/java/io/github/linghanliu/player'
def edit(file,*changes):
 s=file.read_text('utf8')
 for a,b in changes:
  assert s.count(a)==1,(s.count(a),a)
  s=s.replace(a,b)
 file.write_bytes(s.encode())
edit(p/'V1Crossfade.java',
('    private long readyDeadline;','''    private long readyDeadline;
    private int didStage;
    private static void diag(String phase) {
        android.util.Log.i("V1RevealCheck",phase+" uptime="+SystemClock.uptimeMillis());
    }'''),
('''        if(closed || !foreground || plane.getWidth()<=0 || plane.getHeight()<=0) return false;
        cut();
        revealingStill=true;''','''        if(closed || !foreground || plane.getWidth()<=0 || plane.getHeight()<=0) {
            diag("view-ineligible closed="+closed+" foreground="+foreground+
                " sizeReady="+(plane.getWidth()>0 && plane.getHeight()>0));
            return false;
        }
        cut();
        revealingStill=true;
        plane.debugReveal=true;plane.debugFirst=true;
        didStage=0;
        diag("reveal-armed");'''),
('''            plane.setAlpha(alpha);
            if(alpha<1f)''','''            plane.setAlpha(alpha);
            int stage=(int)(alpha*4);
            if(stage>didStage) {didStage=stage;diag("alpha-quarter="+stage);}
            if(alpha<1f)'''),
('''delayedFade=() -> {if(epoch==visualEpoch) opaque.run();};''','''delayedFade=() -> {if(epoch==visualEpoch) {diag("opaque-settle-complete");opaque.run();}};'''),
('''        if(!revealingStill) return;
        final long epoch=visualEpoch;''','''        if(!revealingStill) return;
        diag("normal-still-surface-post");
        final long epoch=visualEpoch;'''),
('''        fadePending=incomingVideo=videoFirstFrame=revealingStill=false;''','''        if(revealingStill) diag("reveal-cleared");
        plane.debugReveal=false;
        fadePending=incomingVideo=videoFirstFrame=revealingStill=false;'''),
('''        V1StillSurface.PostedFrame frame;
        private final Paint''','''        V1StillSurface.PostedFrame frame;
        boolean debugReveal,debugFirst;
        private final Paint'''),
('''            if(f!=null && f.matches(getWidth(),getHeight())) f.draw(c,paint);''','''            if(f!=null && f.matches(getWidth(),getHeight())) {
                if(debugReveal && debugFirst) {debugFirst=false;diag("first-view-draw hardware="+c.isHardwareAccelerated());}
                f.draw(c,paint);
            }'''))
edit(p/'PlaybackController.java',
('''    private boolean canKeepVideo() {''','''    private static void revealDiag(String detail) {
        android.util.Log.i("V1RevealCheck",detail+" uptime="+SystemClock.uptimeMillis());
    }
    private boolean canKeepVideo() {'''),
('''            if(animate && switchEffects!=null && canKeepVideo()) {''','''            if(animate && player!=null && !still) revealDiag("still-request eligible="+canKeepVideo()+
                " phase="+phase+" ready="+rendered+" video="+videoPresent+
                " seek="+(seekPending || previewSeekPending)+" blank="+blank);
            if(animate && switchEffects!=null && canKeepVideo()) {'''),
('''                reject(id,"Image preparation timed out; previous video retained.");''','''                revealDiag("backup-preparation-timeout");
                reject(id,"Image preparation timed out; previous video retained.");'''),
('''        job.input=input;job.bitmap=bitmap;''','''        job.input=input;job.bitmap=bitmap;
        revealDiag("backup-ready eligible="+canKeepVideo()+" interrupted="+job.noFade+" phase="+phase);'''),
('''            try {if(phase==Phase.PLAYING && job.old.isPlaying()) {job.old.pause();job.frozenOld=true;}}''','''            try {if(phase==Phase.PLAYING && job.old.isPlaying()) {job.old.pause();job.frozenOld=true;}}'''),
('''            job.reveal=switchEffects.revealStill(bitmap,fillWindow,() -> commitVideoStill(job,true));''','''            revealDiag("old-video-hold pausedByStage="+job.frozenOld+" phase="+phase);
            job.reveal=switchEffects.revealStill(bitmap,fillWindow,() -> commitVideoStill(job,true));'''),
('''        job.deadline=() -> commitVideoStill(job,false);''','''        job.deadline=() -> {revealDiag("handoff-watchdog");commitVideoStill(job,false);};'''),
('''        releaseSession(); // occurs only at alpha 1''','''        revealDiag("releasing-old keepOverlay="+keepOverlay);
        releaseSession(); // occurs only at alpha 1'''))
edit(d/'app/build.gradle',('versionCode 25','versionCode 26'),('v1-http-c20','v1-http-c20d-unpublished'))
