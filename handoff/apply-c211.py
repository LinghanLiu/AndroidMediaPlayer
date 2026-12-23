from pathlib import Path
d=Path(r'D:\Unity\Project\AndroidMediaPlayer-v1-http-c211')
p=d/'app/src/main/java/io/github/linghanliu/player'
def edit(file,*changes):
 s=file.read_text('utf8')
 for a,b in changes:
  assert s.count(a)==1,(file,s.count(a),a)
  s=s.replace(a,b)
 file.write_bytes(s.encode())
edit(p/'PlaybackController.java',
('''            if(animate && fadeMs>0 && switchEffects!=null && canKeepVideo()) {''','''            // Even at 0ms, keep an already visible video until the normal next still is ready.
            // The 0ms branch below never instantiates or draws an overlay.
            if(animate && switchEffects!=null && canKeepVideo()) {'''),
('''    private static final long IMAGE_STAGE_MS=3500L, FADE_HANDOFF_MARGIN_MS=350L;''','''    private static final long IMAGE_STAGE_MS=3500L, FADE_HANDOFF_MARGIN_MS=350L, DIRECT_STILL_POST_MS=350L;'''),
('''        boolean reveal, frozenOld, noFade, play=true;''','''        boolean reveal, frozenOld, noFade, play=true, directStarted, directPosted;'''),
('''                Bitmap opaque=V1StillSurface.opaqueAgainstBlack(decoded);
                if(opaque!=decoded) {decoded.recycle();decoded=opaque;}''','''                if(job.fadeMs>0) {
                    Bitmap opaque=V1StillSurface.opaqueAgainstBlack(decoded);
                    if(opaque!=decoded) {decoded.recycle();decoded=opaque;}
                }'''),
('''        if(!job.noFade && canKeepVideo()) {
            try {if(phase==Phase.PLAYING''','''        if(job.fadeMs==0) {
            if(!job.noFade && canKeepVideo()) beginDirectStill(job);
            else commitVideoStill(job,false);
            return;
        }
        if(!job.noFade && canKeepVideo()) {
            try {if(phase==Phase.PLAYING'''),
('''    private void commitVideoStill(VideoStill job,boolean keepOverlay) {''','''    private void beginDirectStill(VideoStill job) {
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

    private void commitVideoStill(VideoStill job,boolean keepOverlay) {'''),
('''        if(!keepOverlay && switchEffects!=null) switchEffects.arm(job.id,null,false,0);''','''        if(!keepOverlay && !job.directPosted && switchEffects!=null) switchEffects.arm(job.id,null,false,0);'''),
('''        stillVisibility.accept(true);
        stillSurface.present(stillBitmap,() -> {
            stillPresented(gen);
            if(keepOverlay && generation==gen && switchEffects!=null) switchEffects.stillSurfacePosted();
        });''','''        stillVisibility.accept(true);
        if(job.directPosted) {
            stillPresented(gen); // existing final still buffer; do not repaint or insert a blackout
        } else {
            stillSurface.present(stillBitmap,() -> {
                stillPresented(gen);
                if(keepOverlay && generation==gen && switchEffects!=null) switchEffects.stillSurfacePosted();
            });
        }'''),
('''        main.removeCallbacks(job.deadline);
        // A View display list may reference pixels during reveal.''','''        main.removeCallbacks(job.deadline);
        if(job.directStarted && stillSurface!=null) stillSurface.present(null,null);
        // A View display list may reference pixels during reveal.'''))
edit(p/'PlayerActivity.java',('V1 C21','V1 C21.1'))
edit(d/'app/build.gradle',('versionCode 33','versionCode 34'),('v1-http-c21','v1-http-c21.1'))
