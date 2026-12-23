from pathlib import Path
d=Path(r'D:\Unity\Project\AndroidMediaPlayer-v1-http-c19')
p=d/'app/src/main/java/io/github/linghanliu/player'
def change(file,*edits):
 s=file.read_text(encoding='utf-8')
 for a,b in edits:
  assert s.count(a)==1,(file,a)
  s=s.replace(a,b)
 file.write_text(s,encoding='utf-8',newline='') if False else file.write_bytes(s.encode())
change(p/'PlaybackController.java',
('void arm(long id,V1StillSurface.PostedFrame still);','void arm(long id,V1StillSurface.PostedFrame still,boolean incomingVideo);\n        void onVideoFirstFrame(long id);\n        void onVideoSurfaceLost();'),
('boolean incomingStillTransition,Runnable start','boolean allowTransition,boolean incomingVideo,Runnable start'),
('if(incomingStillTransition &&','if(allowTransition &&'),
('switchEffects.arm(id,old);','switchEffects.arm(id,old,incomingVideo);'),
('replace(id,animate,() -> {','replace(id,animate,false,() -> {'),
('        surface = next;','        if(next==null && player!=null && switchEffects!=null) switchEffects.onVideoSurfaceLost();\n        surface = next;'),
('return playOwned(pathOrUri,mode,lease,true);','return playOwned(pathOrUri,mode,lease,false);'),
('AutoCloseable lease,boolean animate) {','AutoCloseable lease,boolean animateFromStillToVideo) {'),
('replace(id,false,() -> {','replace(id,animateFromStillToVideo,true,() -> {'),
('''                    videoPresent=true; previewSeekPending=false; refresh(); outputHasStarted(); return true;''','''                    // The callback and rendering readiness belong to this active IJK generation.
                    // It signals submission to the Surface, not observed HDMI scanout.
                    if(switchEffects!=null && surface!=null && surface.isValid())
                        switchEffects.onVideoFirstFrame(playId);
                    videoPresent=true; previewSeekPending=false; refresh(); outputHasStarted(); return true;'''))
change(p/'V1PlaybackPorts.java',
('''        boolean image=false;
        for(PlaylistPolicy.Entry e:conf.entries) if(e.id.equals(item.entryId)) {
            image=e.media==PlaylistPolicy.Media.STILL_IMAGE;break;
        }''','''        PlaylistPolicy.Media kind=null;
        for(PlaylistPolicy.Entry e:conf.entries) if(e.id.equals(item.entryId)) { kind=e.media;break; }
        boolean image=kind==PlaylistPolicy.Media.STILL_IMAGE;'''),
('lease,animate);','lease,animate && kind==PlaylistPolicy.Media.VIDEO);'))
change(p/'V1Crossfade.java',
('    static final long COMPOSITOR_SETTLE_MS=34L;','    static final long COMPOSITOR_SETTLE_MS=34L;\n    static final long VIDEO_WAIT_MS=2500L;'),
('    private boolean fadePending;','    private boolean fadePending, incomingVideo, videoFirstFrame;\n    private long readyDeadline;'),
('public void arm(long nextId,V1StillSurface.PostedFrame frame) {','public void arm(long nextId,V1StillSurface.PostedFrame frame,boolean video) {'),
('        playId=nextId;','        playId=nextId;\n        incomingVideo=video;'),
('''        main.postDelayed(waitLimit,MAX_WAIT_FOR_OUTPUT_MS);
    }

    void observe''','''        long wait=video?VIDEO_WAIT_MS:MAX_WAIT_FOR_OUTPUT_MS;
        readyDeadline=SystemClock.uptimeMillis()+wait;
        main.postDelayed(waitLimit,wait);
    }

    @Override public void onVideoFirstFrame(long id) {
        if(plane.frame!=null && incomingVideo && playId==id) videoFirstFrame=true;
    }

    @Override public void onVideoSurfaceLost() {
        if(plane.frame!=null && incomingVideo) cut();
    }

    void observe'''),
('''        if(p.playId!=playId || event.type!=PlaybackController.EventType.PLAYING || fadePending) return;
        if(!p.imageOutputReady || !"image".equals(p.mediaKind)) {cut();return;}
        fadePending=true;''','''        if(p.playId!=playId || fadePending) return;
        if(incomingVideo && ("audio".equals(p.mediaKind) ||
                event.type==PlaybackController.EventType.COMPLETED)) {cut();return;}
        if(event.type!=PlaybackController.EventType.PLAYING) return;
        if(incomingVideo) {
            if(SystemClock.uptimeMillis()>=readyDeadline) {cut();return;}
            if(!videoFirstFrame || !p.videoOutputReady || !"video".equals(p.mediaKind)) return;
        } else if(!p.imageOutputReady || !"image".equals(p.mediaKind)) {cut();return;}
        final boolean video=incomingVideo;
        fadePending=true;'''),
('"Fade started image to image at "+FADE_MS+" ms"','"Fade started image to "+(video?"video":"image")+" at "+FADE_MS+" ms"'),
('        fadePending=false;','        fadePending=incomingVideo=videoFirstFrame=false;\n        readyDeadline=0;'))
change(p/'PlayerActivity.java',('V1 C18','V1 C19'))
change(d/'app/build.gradle',('versionCode 23','versionCode 24'),('v1-http-c18','v1-http-c19'))
