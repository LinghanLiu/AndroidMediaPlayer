from pathlib import Path
d=Path(r'D:\Unity\Project\AndroidMediaPlayer-v1-http-c204'); p=d/'app/src/main/java/io/github/linghanliu/player'
def edit(file,*changes):
 s=file.read_text('utf8')
 for a,b in changes:
  assert s.count(a)==1,(s.count(a),a)
  s=s.replace(a,b)
 file.write_bytes(s.encode())
edit(p/'PlaybackController.java',
('''boolean revealStill(Bitmap image,boolean fill,Runnable opaque);''','''boolean revealStill(Bitmap image,boolean fill,Runnable opaque,Runnable failed);'''),
('''job.reveal=switchEffects.revealStill(bitmap,fillWindow,() -> commitVideoStill(job,true));''','''job.reveal=switchEffects.revealStill(bitmap,fillWindow,
                () -> commitVideoStill(job,true), () -> commitVideoStill(job,false));'''))
f=p/'V1Crossfade.java'
s=f.read_text('utf8')
a=s.index('    @Override public boolean revealStill(')
b=s.index('    @Override public void stillSurfacePosted()',a)
s=s[:a]+'''    @Override public boolean revealStill(Bitmap image,boolean fill,Runnable opaque,Runnable failed) {
        if(closed || !foreground) return false;
        cut();
        if(!mediaReveal.start(image,fill,opaque,failed)) return false;
        revealingStill=true;
        preview.setTransitionActive(true);
        return true;
    }

'''+s[b:]
f.write_bytes(s.encode())
edit(f,
('    private final V1StillSurface still;','    private final V1StillSurface still;\n    private final V1MediaReveal mediaReveal;'),
('''V1Crossfade(Context context,V1StillSurface still,V1SurfacePreview preview,View curtain) {
        this.still=still;this.preview=preview;this.curtain=curtain;''','''V1Crossfade(Context context,V1StillSurface still,V1SurfacePreview preview,View curtain,V1MediaReveal mediaReveal) {
        this.still=still;this.preview=preview;this.curtain=curtain;this.mediaReveal=mediaReveal;'''),
('''        fadePending=incomingVideo=videoFirstFrame=revealingStill=false;
        readyDeadline=0;
        boolean hadFrame=plane.frame!=null;''','''        boolean hadFrame=plane.frame!=null || revealingStill;
        mediaReveal.cut();
        fadePending=incomingVideo=videoFirstFrame=revealingStill=false;
        readyDeadline=0;'''),
('''        plane.frame=null;plane.revealAlpha=-1;''','''        plane.frame=null;'''),
('''        int revealAlpha=-1;
''',''),
('''            if(revealAlpha>=0) f.drawReveal(c,paint,revealAlpha);
            else f.draw(c,paint);''','''            f.draw(c,paint);'''))
edit(p/'PlayerActivity.java',
('''        crossfade=new V1Crossfade(this,stillSurface,preview,stoppedCurtain);''','''        V1MediaReveal mediaReveal=new V1MediaReveal(this);
        root.addView(mediaReveal,new FrameLayout.LayoutParams(-1,-1));
        crossfade=new V1Crossfade(this,stillSurface,preview,stoppedCurtain,mediaReveal);'''),
('V1 C20.2','V1 C20.4'))
edit(d/'app/build.gradle',('versionCode 28','versionCode 32'),('v1-http-c20.2','v1-http-c20.4'))
