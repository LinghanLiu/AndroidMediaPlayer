from pathlib import Path
import re
d=Path(r'D:\Unity\Project\AndroidMediaPlayer-v1-http-c18')
p=d/'app/src/main/java/io/github/linghanliu/player'
def edit(p, f):
 raw=p.read_bytes()
 p.write_bytes(f(raw.decode('utf-8').replace('\r\n','\n')).encode('utf-8'))
def once(s,a,b):
 assert s.count(a)==1,a
 return s.replace(a,b)
def controller(s):
 i=s.index('    private static final long SWITCH_CAPTURE_WAIT_MS=')
 j=s.index('    private SurfaceViewGeometryListener',i)
 s=s[:i]+'''    interface SwitchEffects {
        V1StillSurface.PostedFrame retainStill();
        void arm(long id,V1StillSurface.PostedFrame still);
        void cut();
    }
    private SwitchEffects switchEffects;
    void setSwitchEffects(SwitchEffects effect) { switchEffects=effect; }

    private void replace(long id,boolean incomingStillTransition,Runnable start) {
        if(switchEffects!=null) {
            Snapshot before=current;
            V1StillSurface.PostedFrame old=null;
            if(incomingStillTransition && !before.blank && before.imageOutputReady &&
                    (before.phase==Phase.PLAYING || before.phase==Phase.PAUSED || before.phase==Phase.COMPLETED))
                old=switchEffects.retainStill();
            // Arm null preserves the existing black curtain while new media prepares.
            switchEffects.arm(id,old);
        }
        start.run();
    }
'''+s[j:]
 s=once(s,'            },() -> { });\n        });','            });\n        });')
 s=once(s,'            replace(id,animate && !pathOrUri.equals(source),() -> {','            replace(id,false,() -> {')
 s=once(s,'            },() -> closeLease(lease));\n        }, () -> closeLease(lease));','            });\n        }, () -> closeLease(lease));')
 s=re.sub(r'(?m)^\s{12,16}(?:finishReplaceImmediately|cancelReplace)\(\);\n','',s)
 s=once(s,'        fillWindow=next;','        if(switchEffects!=null) switchEffects.cut();\n        fillWindow=next;')
 s=once(s,'''            if(stillSurface!=null) stillSurface.present(null,null);
            if(stillVisibility!=null) stillVisibility.accept(false);
            if(stillBitmap!=null) {stillBitmap.recycle();stillBitmap=null;}''','''            boolean retained=stillSurface!=null && stillSurface.isRetainedForTransition(stillBitmap);
            if(stillSurface!=null) stillSurface.present(null,null);
            if(stillVisibility!=null) stillVisibility.accept(false);
            // Once referenced by a View display list, let Android/GC own native bitmap retirement.
            if(stillBitmap!=null && !retained) stillBitmap.recycle();
            stillBitmap=null;''')
 return s
edit(p/'PlaybackController.java',controller)
edit(p/'PlayerActivity.java',lambda s:once(once(s,'new V1Crossfade(this,surface,stillSurface,preview,stoppedCurtain)','new V1Crossfade(this,stillSurface,preview,stoppedCurtain)'),'V1 C17.1','V1 C18'))
edit(d/'app/build.gradle',lambda s:once(once(s,'versionCode 21','versionCode 23'),'v1-http-c17.1','v1-http-c18'))
def still(s):
 s=once(s,'    private Bitmap bitmap;', '''    private Bitmap bitmap;
    private boolean retainedForTransition;
    private PostedFrame visual;

    /** Borrow the decoded pixels only after they have been posted to the visible still surface. */
    PostedFrame retainForTransition(int w,int h) {
        PostedFrame f=visual;
        if(f==null || f.bitmap!=bitmap || bitmap.isRecycled() || !isShown() ||
                !getHolder().getSurface().isValid() || !f.matches(w,h)) return null;
        retainedForTransition=true;
        return f;
    }

    boolean isRetainedForTransition(Bitmap expected) {
        return expected!=null && expected==bitmap && retainedForTransition;
    }

    static final class PostedFrame {
        final Bitmap bitmap;
        final int width,height;
        final RectF destination;
        PostedFrame(Bitmap bitmap,int width,int height,boolean fill) {
            this.bitmap=bitmap;this.width=width;this.height=height;
            DisplayGeometry.Bounds b=DisplayGeometry.fit(width,height,
                (double)bitmap.getWidth()/bitmap.getHeight(),fill);
            destination=new RectF(b.left,b.top,b.left+b.width,b.top+b.height);
        }
        boolean matches(int w,int h) {return w==width && h==height;}
        void draw(Canvas canvas,Paint paint) {
            canvas.drawColor(Color.BLACK);
            canvas.drawBitmap(bitmap,null,destination,paint);
        }
    }''')
 s=once(s,'        bitmap=next;','        bitmap=next;\n        visual=null;\n        retainedForTransition=false;')
 s=once(s,'    private void changed() { if(surfaceChanged!=null) surfaceChanged.run(); }','    private void changed() { visual=null; if(surfaceChanged!=null) surfaceChanged.run(); }')
 s=once(s,'        boolean drawn=false;','        boolean drawn=false;\n        PostedFrame frame=null;')
 s=once(s,'''            canvas.drawColor(Color.BLACK);
            DisplayGeometry.Bounds b=DisplayGeometry.fit(canvas.getWidth(),canvas.getHeight(),
                (double)bitmap.getWidth()/bitmap.getHeight(),fill);
            canvas.drawBitmap(bitmap,null,new RectF(b.left,b.top,b.left+b.width,b.top+b.height),paint);''','''            frame=new PostedFrame(bitmap,canvas.getWidth(),canvas.getHeight(),fill);
            frame.draw(canvas,paint);''')
 s=once(s,'        if(drawn) geometryReady=true;','        if(drawn) {geometryReady=true;visual=frame;}')
 return s
edit(p/'V1StillSurface.java',still)
def fade(s):
 i=s.index('    static final class Frame {')
 j=s.index('    /** Must run before',i)
 s=s[:i]+'''    V1Crossfade(Context context,V1StillSurface still,V1SurfacePreview preview,View curtain) {
        this.still=still;this.preview=preview;this.curtain=curtain;
        plane=new Plane(context);
        plane.addOnLayoutChangeListener((view,l,t,r,b,ol,ot,or,ob) -> {
            V1StillSurface.PostedFrame frame=plane.frame;
            if(frame!=null && !frame.matches(r-l,b-t)) cut();
        });
        hidePlane();
        plane.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    @Override public V1StillSurface.PostedFrame retainStill() {
        if(closed || !foreground || plane.frame!=null) return null;
        return still.retainForTransition(plane.getWidth(),plane.getHeight());
    }

'''+s[j:]
 s=once(s,'private final SurfaceView video;\n    ','')
 s=once(s,'    private final CrossfadeGeometry.Budget budget=new CrossfadeGeometry.Budget();\n','')
 s=once(s,'    private static final long MIN_CAPTURE_INTERVAL_MS=120L;\n','')
 s=once(s,'MAX_WAIT_FOR_OUTPUT_MS=1250L','MAX_WAIT_FOR_OUTPUT_MS=60_000L')
 s=once(s,'private boolean foreground,closed,copyInFlight;','private boolean foreground,closed;')
 s=once(s,'private long lastCapture=-MIN_CAPTURE_INTERVAL_MS, playId, visualEpoch;','private long playId, visualEpoch;')
 s=once(s,'arm(long nextId,Frame frame)','arm(long nextId,V1StillSurface.PostedFrame frame)')
 s=once(s,'!frame.bounds.matchesViewport(plane.getWidth(),plane.getHeight())','!frame.matches(plane.getWidth(),plane.getHeight())')
 s=once(s,'            if(frame!=null) frame.recycle();\n','')
 s=once(s,'if(!p.videoOutputReady && !p.imageOutputReady) {cut();return;}','if(!p.imageOutputReady || !"image".equals(p.mediaKind)) {cut();return;}')
 s=once(s,'        String oldKind=plane.frame.kind,newKind=p.mediaKind;\n','')
 s=once(s,'"Fade started "+oldKind+" to "+newKind+" at "+FADE_MS+" ms"','"Fade started image to image at "+FADE_MS+" ms"')
 s=once(s,'        Frame prior=plane.frame;','        boolean hadFrame=plane.frame!=null;')
 i=s.index('        if(prior!=null) {')
 j=s.index('\n    }\n',i)
 s=s[:i]+'        if(hadFrame) preview.setTransitionActive(false);'+s[j:]
 i=s.index('        Frame frame;')
 s=s[:i]+'''        V1StillSurface.PostedFrame frame;
        private final Paint paint=new Paint(Paint.FILTER_BITMAP_FLAG);

        Plane(Context context) {super(context);}

        @Override protected void onDraw(Canvas c) {
            super.onDraw(c);
            V1StillSurface.PostedFrame f=frame;
            if(f!=null && f.matches(getWidth(),getHeight())) f.draw(c,paint);
        }
    }
}
'''
 for imp in ['android.graphics.Bitmap','android.graphics.Color','android.graphics.Rect','android.view.PixelCopy','android.view.SurfaceView','java.util.function.Consumer']:
  s=s.replace('import '+imp+';\n','')
 return s
edit(p/'V1Crossfade.java',fade)
