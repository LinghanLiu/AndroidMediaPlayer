from pathlib import Path
d=Path(r'D:\Unity\Project\AndroidMediaPlayer-v1-http-c203s'); p=d/'app/src/main/java/io/github/linghanliu/player'
def edit(file,*changes):
 s=file.read_text('utf8')
 for a,b in changes:
  assert s.count(a)==1,(s.count(a),a)
  s=s.replace(a,b)
 file.write_bytes(s.encode())
edit(p/'PlaybackController.java',
('    private Surface surface;','''    private Surface surface;
    private V1SurfaceCycle surfaceCycle;
    private boolean videoSurfaceWaiting;
    private long surfaceBindingSerial;
    void setVideoSurfaceCycle(V1SurfaceCycle next) {surfaceCycle=next;}'''),
('''            if(player==null) videoOutputProof.clear();''','''            surfaceBindingSerial++;
            if(player==null) videoOutputProof.clear();'''),
('''        } else if (surface != null && pendingLoaded && !initStarted) {
            if (next.isValid()) open(pendingFile, generation, effective == LoopMode.CONTINUOUS);
        }
    }''','''        } else {
            openWhenSurfaceReady();
        }
    }

    private void openWhenSurfaceReady() {
        if(!videoSurfaceWaiting && surface!=null && surface.isValid() && pendingLoaded && !initStarted)
            open(pendingFile,generation,effective==LoopMode.CONTINUOUS);
    }

    private void requestVideoSurfaceCycle(long gen,long id) {
        if(surfaceCycle==null || surface==null || !surface.isValid()) return;
        videoSurfaceWaiting=true;
        boolean requested=surfaceCycle.request(() -> {
            if(closed || generation!=gen || playId!=id) return;
            videoSurfaceWaiting=false;
            openWhenSurfaceReady();
        });
        if(!requested) videoSurfaceWaiting=false;
    }'''),
('''return playOwned(pathOrUri,mode,lease,false);''','''return playOwned(pathOrUri,mode,lease,false,false);'''),
('''AutoCloseable lease,boolean animateFromStillToVideo) {''','''AutoCloseable lease,boolean animateFromStillToVideo,boolean knownVideo) {'''),
('''            replace(id,animateFromStillToVideo,true,() -> {
            releaseSession();''','''            final boolean keepStillPath=still;
            final boolean cycleEligible=knownVideo && !keepStillPath &&
                (player==null || (videoPresent && !audioOnly));
            replace(id,animateFromStillToVideo,true,() -> {
            releaseSession();'''),
('''            emit(id, EventType.ACCEPTED, null);
            emit(id, EventType.PREPARING, null);
            main.postDelayed(() -> {
                if (generation == gen && (phase == Phase.PREPARING || phase == Phase.STARTING))''','''            emit(id, EventType.ACCEPTED, null);
            emit(id, EventType.PREPARING, null);
            if(cycleEligible) requestVideoSurfaceCycle(gen,id);
            main.postDelayed(() -> {
                if (generation == gen && (phase == Phase.PREPARING || phase == Phase.STARTING))'''),
('''                if (surface != null && surface.isValid()) open(local, gen, effective == LoopMode.CONTINUOUS);
                else refresh();''','''                openWhenSurfaceReady();
                if(!initStarted) refresh();'''),
('''            p.setSurface(surface);
            p.setDataSource(local.getAbsolutePath());''','''            android.util.Log.i("V1SurfaceCycle","native-bind serial="+surfaceBindingSerial+
                " valid="+(surface!=null && surface.isValid())+" play="+playId);
            p.setSurface(surface);
            p.setDataSource(local.getAbsolutePath());'''),
('''    private void releaseSession() {
        videoOutputProof.clear();''','''    private void releaseSession() {
        if(surfaceCycle!=null) surfaceCycle.cancel();
        videoSurfaceWaiting=false;
        videoOutputProof.clear();'''))
edit(p/'V1PlaybackPorts.java',
('''lease,animate && kind==PlaylistPolicy.Media.VIDEO);''','''lease,animate && kind==PlaylistPolicy.Media.VIDEO,kind==PlaylistPolicy.Media.VIDEO);'''))
edit(p/'PlayerActivity.java',
('''    private V1Crossfade crossfade;''','''    private V1Crossfade crossfade;
    private V1SurfaceCycle surfaceCycle;'''),
('''        root.addView(surface, new FrameLayout.LayoutParams(-1, -1));''','''        root.addView(surface, new FrameLayout.LayoutParams(-1, -1));
        surfaceCycle=new V1SurfaceCycle(surface);
        playback.setVideoSurfaceCycle(surfaceCycle);'''),
('''preview.setSurfaceView(surface); playback.setSurface(holder.getSurface()); }''','''preview.setSurfaceView(surface); playback.setSurface(holder.getSurface()); surfaceCycle.onHolderCreated(); }'''),
('''preview.setSurfaceView(null); playback.setSurface(null); }''','''preview.setSurfaceView(null); playback.setSurface(null); surfaceCycle.onHolderDestroyed(); }'''),
('''        if(crossfade!=null) crossfade.setForeground(true);''','''        if(crossfade!=null) crossfade.setForeground(true);
        if(surfaceCycle!=null) surfaceCycle.setForeground(true);'''),
('''        if(crossfade!=null) crossfade.setForeground(false);''','''        if(crossfade!=null) crossfade.setForeground(false);
        if(surfaceCycle!=null) surfaceCycle.setForeground(false);'''),
('''        if(crossfade!=null) crossfade.close();''','''        if(crossfade!=null) crossfade.close();
        if(surfaceCycle!=null) surfaceCycle.close();'''),
('V1 C20.2','V1 C20.3-S'))
edit(d/'app/build.gradle',('versionCode 28','versionCode 30'),('v1-http-c20.2','v1-http-c20.3-s'))
