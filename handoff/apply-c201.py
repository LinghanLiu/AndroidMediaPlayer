from pathlib import Path
d=Path(r'D:\Unity\Project\AndroidMediaPlayer-v1-http-c201'); p=d/'app/src/main/java/io/github/linghanliu/player'
def edit(file,*changes):
 s=file.read_text('utf8')
 for a,b in changes:
  assert s.count(a)==1,(s.count(a),a)
  s=s.replace(a,b)
 file.write_bytes(s.encode())
edit(p/'V1StillSurface.java',
('''    static final class PostedFrame {''','''    /** Incoming fade only. Decode bounds already limit this one-time source-sized allocation. */
    static Bitmap opaqueAgainstBlack(Bitmap source) {
        if(!source.hasAlpha()) return source;
        Bitmap opaque=null;
        try {
            Bitmap.Config cfg=source.getConfig()==Bitmap.Config.RGBA_F16
                    ? Bitmap.Config.RGBA_F16 : Bitmap.Config.ARGB_8888;
            android.graphics.ColorSpace space=source.getColorSpace();
            opaque=space==null ? Bitmap.createBitmap(source.getWidth(),source.getHeight(),cfg) :
                Bitmap.createBitmap(source.getWidth(),source.getHeight(),cfg,false,space);
            Canvas c=new Canvas(opaque);
            c.drawColor(Color.BLACK);
            c.drawBitmap(source,null,new RectF(0,0,source.getWidth(),source.getHeight()),null);
            opaque.setHasAlpha(false);
            return opaque;
        } catch(RuntimeException | OutOfMemoryError failure) {
            if(opaque!=null) opaque.recycle();
            return source; // keep normal rendering available; caller skips blending alpha sources
        }
    }

    static final class PostedFrame {'''),
('''        void draw(Canvas canvas,Paint paint) {
            canvas.drawColor(Color.BLACK);
            canvas.drawBitmap(bitmap,null,destination,paint);
        }''','''        void draw(Canvas canvas,Paint paint) {
            canvas.drawColor(Color.BLACK);
            canvas.drawBitmap(bitmap,null,destination,paint);
        }
        void drawReveal(Canvas c,Paint paint,int alpha) {
            if(alpha<=0 || bitmap.hasAlpha()) return;
            // Integer placement, disjoint regions: every output pixel is blended exactly once.
            paint.setColor(Color.BLACK);
            paint.setAlpha(alpha);
            float l=destination.left,t=destination.top,r=destination.right,b=destination.bottom;
            if(t>0) c.drawRect(0,0,width,t,paint);
            if(b<height) c.drawRect(0,b,width,height,paint);
            if(l>0) c.drawRect(0,t,l,b,paint);
            if(r<width) c.drawRect(r,t,width,b,paint);
            c.drawBitmap(bitmap,null,destination,paint);
            paint.setAlpha(255);
        }'''))
edit(p/'PlaybackController.java',
('''                decoded=AndroidStillImageDecoder.decode(in.file,in.mime);
                StillInput owned=in; Bitmap pixels=decoded;''','''                decoded=AndroidStillImageDecoder.decode(in.file,in.mime);
                if(videoStill!=job) return;
                Bitmap opaque=V1StillSurface.opaqueAgainstBlack(decoded);
                if(opaque!=decoded) {decoded.recycle();decoded=opaque;}
                StillInput owned=in; Bitmap pixels=decoded;'''))
edit(p/'V1Crossfade.java',
('''        if(closed || !foreground || plane.getWidth()<=0 || plane.getHeight()<=0) return false;''','''        if(closed || !foreground || image.hasAlpha() ||
                plane.getWidth()<=0 || plane.getHeight()<=0) return false;'''),
('''        plane.setAlpha(0f);
        plane.setVisibility(View.VISIBLE);plane.invalidate();''','''        plane.revealAlpha=0;
        plane.setAlpha(1f);
        plane.setVisibility(View.VISIBLE);plane.invalidate();'''),
('''            plane.setAlpha(alpha);
            if(alpha<1f)''','''            plane.revealAlpha=Math.round(alpha*255f);
            plane.invalidate();
            if(alpha<1f)'''),
('''        plane.frame=null;
        hidePlane();''','''        plane.frame=null;plane.revealAlpha=-1;
        hidePlane();'''),
('''        V1StillSurface.PostedFrame frame;
        private final Paint''','''        V1StillSurface.PostedFrame frame;
        int revealAlpha=-1;
        private final Paint'''),
('''            if(f!=null && f.matches(getWidth(),getHeight())) f.draw(c,paint);''','''            if(f==null || !f.matches(getWidth(),getHeight())) return;
            if(revealAlpha>=0) f.drawReveal(c,paint,revealAlpha);
            else f.draw(c,paint);'''))
edit(p/'PlayerActivity.java',('V1 C20','V1 C20.1'))
edit(d/'app/build.gradle',('versionCode 25','versionCode 27'),('v1-http-c20','v1-http-c20.1'))
