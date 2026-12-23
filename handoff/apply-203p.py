from pathlib import Path
d=Path(r'D:\Unity\Project\AndroidMediaPlayer-v1-http-c203p'); p=d/'app/src/main/java/io/github/linghanliu/player'
def edit(file,*changes):
 s=file.read_text('utf8')
 for a,b in changes:
  assert s.count(a)==1,(s.count(a),a)
  s=s.replace(a,b)
 file.write_bytes(s.encode())
edit(p/'PlaybackController.java',
('    private IjkMediaPlayer player;','    private IjkMediaPlayer player;\n    private boolean warmEligible, warmIssued;'),
('''        void stillSurfacePosted();
        void cut();''','''        void stillSurfacePosted();
        void requestTransparentWarm(long id,String timing);
        void cut();'''),
('''return playOwned(pathOrUri,mode,lease,false);''','''return playOwned(pathOrUri,mode,lease,false,false);'''),
('''AutoCloseable lease,boolean animateFromStillToVideo) {''','''AutoCloseable lease,boolean animateFromStillToVideo,boolean knownVideo) {'''),
('''            replace(id,animateFromStillToVideo,true,() -> {
            releaseSession();
            mediaLease=lease;''','''            // This diagnostic is confined to cold video and real video-to-video.
            // A still→video transition that already provides a drawable is unchanged.
            final boolean eligible=!still && (player==null || (videoPresent && !audioOnly));
            replace(id,animateFromStillToVideo,true,() -> {
            releaseSession();
            warmEligible=eligible;
            if(knownVideo) issueTransparentWarm(id,"request");
            mediaLease=lease;'''),
('''                updateVideoGeometry();
                phase=Phase.PREPARED;
                emit(playId, EventType.PREPARED,''','''                updateVideoGeometry();
                if(videoPresent && !audioOnly) issueTransparentWarm(playId,"prepared");
                phase=Phase.PREPARED;
                emit(playId, EventType.PREPARED,'''),
('''    private void startCurrent() {''','''    private void issueTransparentWarm(long id,String timing) {
        if(!warmEligible || warmIssued || switchEffects==null) return;
        warmIssued=true;
        switchEffects.requestTransparentWarm(id,timing);
    }

    private void startCurrent() {'''),
('''        videoOutputProof.clear();
        videoWidth''','''        videoOutputProof.clear();
        warmEligible=warmIssued=false;
        videoWidth'''))
edit(p/'V1PlaybackPorts.java',
('''lease,animate && kind==PlaylistPolicy.Media.VIDEO);''','''lease,animate && kind==PlaylistPolicy.Media.VIDEO,kind==PlaylistPolicy.Media.VIDEO);'''))
edit(p/'V1Crossfade.java',
('''import android.graphics.Paint;''','''import android.graphics.Paint;
import android.graphics.Color;
import android.graphics.PorterDuff;'''),
('''    private long readyDeadline;''','''    private long readyDeadline;
    private long warmId,warmRequestedAt,warmDrawAt,warmFirstFrameAt;
    private Runnable warmTimeout,warmRemoval;
    private boolean warmPending;
    private static final long WARM_WAIT_MS=350L;
    private void warmLog(String phase) {
        android.util.Log.i("V1PlaneWarm",phase+" attempt="+warmId+" atMs="+SystemClock.uptimeMillis());
    }
    @Override public void requestTransparentWarm(long id,String timing) {
        if(closed || !foreground || plane.frame!=null || warmPending) return;
        warmId=id;warmRequestedAt=SystemClock.uptimeMillis();warmDrawAt=warmFirstFrameAt=0;
        final long epoch=visualEpoch;
        warmPending=true;
        plane.warmDraw=hardware -> {
            if(!warmPending || visualEpoch!=epoch || warmDrawAt!=0) return;
            warmDrawAt=SystemClock.uptimeMillis();
            warmLog("onDraw hardware="+hardware+" sinceRequestMs="+(warmDrawAt-warmRequestedAt)+
                " firstOrder="+(warmFirstFrameAt==0?"pending":"video-before-draw"));
            // Do not touch visibility while Android is traversing/drawing this View.
            warmRemoval=() -> {if(epoch==visualEpoch) finishWarm("drawn");};
            main.postDelayed(warmRemoval,34L);
        };
        warmLog("requested via="+timing);
        plane.setVisibility(View.VISIBLE);plane.invalidate();
        warmTimeout=() -> {if(epoch==visualEpoch) finishWarm("deadline");};
        main.postDelayed(warmTimeout,WARM_WAIT_MS);
    }
    private void finishWarm(String why) {
        if(warmTimeout!=null) main.removeCallbacks(warmTimeout);
        if(warmRemoval!=null) main.removeCallbacks(warmRemoval);
        warmTimeout=warmRemoval=null;
        plane.warmDraw=null;
        if(warmPending) {
            warmPending=false;
            warmLog("finished reason="+why+" observedDraw="+(warmDrawAt!=0));
            // A live crossfade must never be hidden by diagnostic cleanup.
            if(plane.frame==null) hidePlane();
        }
    }'''),
('''    @Override public void onVideoFirstFrame(long id) {
        if(plane.frame''','''    @Override public void onVideoFirstFrame(long id) {
        if(warmId==id && warmFirstFrameAt==0) {
            warmFirstFrameAt=SystemClock.uptimeMillis();
            warmLog("video-first sinceRequestMs="+(warmFirstFrameAt-warmRequestedAt)+
                " firstOrder="+(warmDrawAt>0?"draw-before-video":"draw-not-yet-observed"));
        }
        if(plane.frame'''),
('''    @Override public void cut() {
        visualEpoch++;''','''    @Override public void cut() {
        finishWarm("cancelled");
        warmId=warmRequestedAt=warmDrawAt=warmFirstFrameAt=0;
        visualEpoch++;'''),
('''        V1StillSurface.PostedFrame frame;
        int revealAlpha''','''        V1StillSurface.PostedFrame frame;
        java.util.function.Consumer<Boolean> warmDraw;
        int revealAlpha'''),
('''            if(f==null || !f.matches(getWidth(),getHeight())) return;
            if(revealAlpha>=0)''','''            if(f==null) {
                if(warmDraw!=null && getWidth()>0 && getHeight()>0) {
                    // Exact neutral blend. HWUI may legitimately elide it; onDraw is not a GPU fence.
                    c.drawColor(Color.TRANSPARENT,PorterDuff.Mode.SRC_OVER);
                    warmDraw.accept(c.isHardwareAccelerated());
                }
                return;
            }
            if(!f.matches(getWidth(),getHeight())) return;
            if(revealAlpha>=0)'''))
edit(p/'PlayerActivity.java',('V1 C20.2','V1 C20.3-P'))
edit(d/'app/build.gradle',('versionCode 28','versionCode 29'),('v1-http-c20.2','v1-http-c20.3-p-diagnostic'))
