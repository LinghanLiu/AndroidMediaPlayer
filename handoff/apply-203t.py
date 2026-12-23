from pathlib import Path
d=Path(r'D:\Unity\Project\AndroidMediaPlayer-v1-http-c203t'); p=d/'app/src/main/java/io/github/linghanliu/player'
def edit(file,*changes):
 s=file.read_text('utf8')
 for a,b in changes:
  assert s.count(a)==1,(s.count(a),a)
  s=s.replace(a,b)
 file.write_bytes(s.encode())
edit(p/'V1StillSurface.java',
('    private PostedFrame visual;','''    private PostedFrame visual;
    private V1StillWarm diagnosticWarm;
    void setDiagnosticWarm(V1StillWarm warm) {diagnosticWarm=warm;}
    boolean hasNoStill() {return bitmap==null;}
    boolean postWarmBlackBuffer() {
        if(bitmap!=null || !isShown() || !getHolder().getSurface().isValid()) return false;
        Canvas c=null;
        boolean black=false;
        try {
            c=getHolder().lockCanvas();
            if(c!=null && c.getWidth()>0 && c.getHeight()>0) {c.drawColor(Color.BLACK);black=true;}
        } catch(RuntimeException unavailable) {black=false;}
        finally {
            if(c!=null) {
                try {getHolder().unlockCanvasAndPost(c);}
                catch(RuntimeException unavailable) {black=false;}
            }
        }
        return black;
    }'''),
('''    @Override public void surfaceCreated(SurfaceHolder holder) {
        posted=false; geometryReady=false; changed(); drawStill();
    }''','''    @Override public void surfaceCreated(SurfaceHolder holder) {
        posted=false; geometryReady=false; changed(); drawStill();
        if(diagnosticWarm!=null) diagnosticWarm.onHolderCreated();
    }'''),
('''    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        posted=false; geometryReady=false; changed();
    }''','''    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        posted=false; geometryReady=false; changed();
        if(diagnosticWarm!=null) diagnosticWarm.onHolderDestroyed();
    }'''))
edit(p/'PlaybackController.java',
('    private Surface surface;','''    private Surface surface;
    private V1StillWarm stillWarm;
    private boolean stillWarmWaiting;
    void setStillWarm(V1StillWarm warm) {stillWarm=warm;}'''),
('''        } else if (surface != null && pendingLoaded && !initStarted) {
            if (next.isValid()) open(pendingFile, generation, effective == LoopMode.CONTINUOUS);
        }
    }''','''        } else {
            openWhenSurfaceReady();
        }
    }

    private void openWhenSurfaceReady() {
        if(!stillWarmWaiting && surface!=null && surface.isValid() && pendingLoaded && !initStarted)
            open(pendingFile,generation,effective==LoopMode.CONTINUOUS);
    }

    private void requestStillPrime(long gen,long id) {
        if(stillWarm==null) return;
        stillWarmWaiting=true;
        boolean requested=stillWarm.request(safe -> {
            if(closed || generation!=gen || playId!=id) return;
            stillWarmWaiting=false;
            if(safe) openWhenSurfaceReady();
            else fail(id,"Diagnostic still Surface did not safely hide; playback was not started.");
        });
        if(!requested) stillWarmWaiting=false;
    }'''),
('''return playOwned(pathOrUri,mode,lease,false);''','''return playOwned(pathOrUri,mode,lease,false,false);'''),
('''AutoCloseable lease,boolean animateFromStillToVideo) {''','''AutoCloseable lease,boolean animateFromStillToVideo,boolean knownVideo) {'''),
('''            replace(id,animateFromStillToVideo,true,() -> {
            releaseSession();''','''            final boolean primeStill=knownVideo && !still &&
                (player==null || (videoPresent && !audioOnly));
            replace(id,animateFromStillToVideo,true,() -> {
            releaseSession();'''),
('''            emit(id, EventType.ACCEPTED, null);
            emit(id, EventType.PREPARING, null);
            main.postDelayed(() -> {
                if (generation == gen && (phase == Phase.PREPARING || phase == Phase.STARTING))''','''            emit(id, EventType.ACCEPTED, null);
            emit(id, EventType.PREPARING, null);
            if(primeStill) requestStillPrime(gen,id);
            main.postDelayed(() -> {
                if (generation == gen && (phase == Phase.PREPARING || phase == Phase.STARTING))'''),
('''                if (surface != null && surface.isValid()) open(local, gen, effective == LoopMode.CONTINUOUS);
                else refresh();''','''                openWhenSurfaceReady();
                if(!initStarted) refresh();'''),
('''            p.setSurface(surface);
            p.setDataSource(local.getAbsolutePath());''','''            android.util.Log.i("V1StillWarm","native-video-bind uptime="+SystemClock.uptimeMillis()+" play="+playId);
            p.setSurface(surface);
            p.setDataSource(local.getAbsolutePath());'''),
('''    private void releaseSession() {
        videoOutputProof.clear();''','''    private void releaseSession() {
        if(stillWarm!=null) stillWarm.cancel();
        stillWarmWaiting=false;
        videoOutputProof.clear();'''))
edit(p/'V1PlaybackPorts.java',
('''lease,animate && kind==PlaylistPolicy.Media.VIDEO);''','''lease,animate && kind==PlaylistPolicy.Media.VIDEO,kind==PlaylistPolicy.Media.VIDEO);'''))
edit(p/'PlayerActivity.java',
('''    private V1Crossfade crossfade;''','''    private V1Crossfade crossfade;
    private V1StillWarm stillWarm;'''),
('''        root.addView(stoppedCurtain,new FrameLayout.LayoutParams(-1,-1));
        crossfade=''','''        root.addView(stoppedCurtain,new FrameLayout.LayoutParams(-1,-1));
        stillWarm=new V1StillWarm(stillSurface,stoppedCurtain);
        stillSurface.setDiagnosticWarm(stillWarm);
        playback.setStillWarm(stillWarm);
        crossfade='''),
('''        if(crossfade!=null) crossfade.setForeground(true);''','''        if(crossfade!=null) crossfade.setForeground(true);
        if(stillWarm!=null) stillWarm.setForeground(true);'''),
('''        if(crossfade!=null) crossfade.setForeground(false);''','''        if(crossfade!=null) crossfade.setForeground(false);
        if(stillWarm!=null) stillWarm.setForeground(false);'''),
('''        if(crossfade!=null) crossfade.close();''','''        if(crossfade!=null) crossfade.close();
        if(stillWarm!=null) stillWarm.close();'''),
('V1 C20.2','V1 C20.3-T'))
edit(d/'app/build.gradle',('versionCode 28','versionCode 31'),('v1-http-c20.2','v1-http-c20.3-t'))
