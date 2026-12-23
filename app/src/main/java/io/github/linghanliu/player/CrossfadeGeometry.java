
package io.github.linghanliu.player;

/** Integer output pixels only. No downsize or implicit upsample is permitted. */
final class CrossfadeGeometry {
    static final int MAX_OUTPUT_SIDE=2560;
    static final long MAX_VIEWPORT_PIXELS=2560L*1440L;
    static final long MAX_SNAPSHOT_BYTES=16L*1024L*1024L;
    final int viewportWidth,viewportHeight,left,top,width,height;
    final long bytes;

    private CrossfadeGeometry(int vw,int vh,int left,int top,int w,int h) {
        viewportWidth=vw;viewportHeight=vh;this.left=left;this.top=top;width=w;height=h;
        bytes=4L*w*h; // Software ARGB_8888; caller checks the actual allocated size too.
    }

    static CrossfadeGeometry atDisplayPixels(int w,int h,float sx,float sy) {
        if(w<2 || h<2 || w>MAX_OUTPUT_SIDE || h>MAX_OUTPUT_SIDE ||
           (long)w*h>MAX_VIEWPORT_PIXELS || !Float.isFinite(sx) || !Float.isFinite(sy) ||
           sx<=0f || sy<=0f || sx>1f || sy>1f) return null;
        int vw=Math.round(w*sx),vh=Math.round(h*sy);
        if(vw<1 || vh<1 || vw>w || vh>h) return null;
        return new CrossfadeGeometry(w,h,(w-vw)/2,(h-vh)/2,vw,vh);
    }

    boolean matchesViewport(int w,int h) { return viewportWidth==w && viewportHeight==h; }

    /** Main-thread ledger includes pending PixelCopy, displayed and delayed-recycle bitmaps. */
    static final class Budget {
        private long used;
        boolean reserve(long bytes) {
            if(bytes<=0 || bytes>MAX_SNAPSHOT_BYTES-used) return false;
            used+=bytes;return true;
        }
        void release(long bytes) {
            if(bytes<=0 || bytes>used) throw new IllegalStateException("Invalid snapshot release");
            used-=bytes;
        }
        long reserved() {return used;}
    }
}
