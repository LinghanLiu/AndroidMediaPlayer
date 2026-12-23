from pathlib import Path
d=Path(r'D:\Unity\Project\AndroidMediaPlayer-v1-http-c202'); p=d/'app/src/main/java/io/github/linghanliu/player'
def edit(file,*changes):
 s=file.read_text('utf8')
 for a,b in changes:
  assert s.count(a)==1,(s.count(a),a)
  s=s.replace(a,b)
 file.write_bytes(s.encode())
edit(p/'V1PlaybackPorts.java',
('    private long nextCommand, stateSeq, lastPlaybackId;','    private long nextCommand, stateSeq, lastPlaybackId, committedPlayId;'),
('''                adHoc=true; activeOnDemand=false; pendingVisit=false; targetEntry=null; committedEntry=null;''','''                adHoc=true; activeOnDemand=false; pendingVisit=false; targetEntry=null; committedEntry=null;committedPlayId=0;'''),
('''        if(image) {
            eof.start();''','''        if(image) {
            PlaybackController.Snapshot displayed=playback.getState();
            boolean animateStill=transition.action==PlaylistPolicy.Action.START &&
                StillChangePolicy.allow(different,displayed.playId,committedPlayId,
                    displayed.imageOutputReady && !displayed.blank);
            android.util.Log.i("V1StillTransition","request-still outgoing="+displayed.mediaKind+
                " phase="+displayed.phase+" animate="+animateStill);
            eof.start();'''),
('''            },animate);
            if(receipt!=0) track(lastPlaybackId,receipt,PlaybackController.EventType.PLAYING);''','''            },animateStill);
            if(receipt!=0) track(lastPlaybackId,receipt,PlaybackController.EventType.PLAYING);'''),
('''                committedEntry=targetEntry;
                pendingVisit=false;''','''                committedEntry=targetEntry;committedPlayId=event.snapshot.playId;
                pendingVisit=false;'''))
edit(p/'PlaybackController.java',
('    private IjkMediaPlayer player;','    private IjkMediaPlayer player;\n    private final VideoOutputProof videoOutputProof=new VideoOutputProof();'),
('''            if(animate && switchEffects!=null && canKeepVideo()) {
                stageVideoStill''','''            if(player!=null && !still)
                android.util.Log.i("V1StillTransition","video-to-still animate="+animate+" gate="+videoStillGate());
            if(animate && switchEffects!=null && canKeepVideo()) {
                stageVideoStill'''),
('''        return player!=null && !still && rendered && videoPresent && !audioOnly && !blank &&
                !seekPending && !previewSeekPending && surface!=null && surface.isValid() &&
                (phase==Phase.PLAYING || phase==Phase.PAUSED || phase==Phase.COMPLETED);''','''        return "ready".equals(videoStillGate());
    }
    private String videoStillGate() {
        if(player==null || still) return "no-outgoing-video";
        if(blank) return "blank";
        if(seekPending || previewSeekPending) return "seek";
        if(phase!=Phase.PLAYING && phase!=Phase.PAUSED && phase!=Phase.COMPLETED) return "not-playing-phase";
        if(surface==null || !surface.isValid()) return "surface-invalid";
        if(!videoOutputProof.matches(generation,player,surface) || !rendered || !videoPresent || audioOnly)
            return "await-current-video-render";
        return "ready";'''),
('''        if(!job.noFade && canKeepVideo()) {''','''        android.util.Log.i("V1StillTransition","image-prepared gate="+videoStillGate()+" interrupted="+job.noFade);
        if(!job.noFade && canKeepVideo()) {'''),
('''        if(!job.reveal) {commitVideoStill(job,false);return;}''','''        android.util.Log.i("V1StillTransition","reveal-armed="+job.reveal);
        if(!job.reveal) {commitVideoStill(job,false);return;}'''),
('''        job.deadline=() -> commitVideoStill(job,false);''','''        job.deadline=() -> {
            android.util.Log.i("V1StillTransition","reveal-watchdog");
            commitVideoStill(job,false);
        };'''),
('''        if(next==null && player!=null) {''','''        if(next!=surface) videoOutputProof.clear();
        if(next!=surface && player!=null) {'''),
('''                    if(switchEffects!=null && wantPlay && (phase==Phase.STARTING || phase==Phase.PLAYING) &&
                            surface!=null && surface.isValid())
                        switchEffects.onVideoFirstFrame(playId);''','''                    if(surface!=null && surface.isValid()) {
                        videoOutputProof.record(gen,p,surface);
                        audioOnly=false; // real video output supersedes an earlier audio-only metadata guess
                        if(switchEffects!=null && wantPlay && (phase==Phase.STARTING || phase==Phase.PLAYING))
                            switchEffects.onVideoFirstFrame(playId);
                    }'''),
('''    private void releaseSession() {
        videoWidth''','''    private void releaseSession() {
        videoOutputProof.clear();
        videoWidth'''))
edit(p/'PlayerActivity.java',('V1 C20.1','V1 C20.2'))
edit(d/'app/build.gradle',('versionCode 27','versionCode 28'),('v1-http-c20.1','v1-http-c20.2'))
