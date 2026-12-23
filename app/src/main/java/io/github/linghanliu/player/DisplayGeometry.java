package io.github.linghanliu.player;

/** Pixel bounds used by the native view, still compositor and sampled preview. */
final class DisplayGeometry {
    private DisplayGeometry() {}
    static final class Bounds {
        final int left, top, width, height;
        Bounds(int left,int top,int width,int height) {
            this.left=left;this.top=top;this.width=width;this.height=height;
        }
    }
    static Bounds fit(int windowWidth,int windowHeight,double ratio,boolean fill) {
        if(windowWidth<1 || windowHeight<1) return new Bounds(0,0,0,0);
        if(fill || !Double.isFinite(ratio) || ratio<=0)
            return new Bounds(0,0,windowWidth,windowHeight);
        int w=windowWidth,h=windowHeight;
        if(ratio >= (double)w/h) h=Math.max(1,(int)Math.round(w/ratio));
        else w=Math.max(1,(int)Math.round(h*ratio));
        return new Bounds((windowWidth-w)/2,(windowHeight-h)/2,w,h);
    }
    static double videoRatio(int width,int height,int sarNum,int sarDen,int codedWidth,int codedHeight) {
        if(width<1 || height<1) return 0d;
        double sar=sarNum>0 && sarDen>0 ? (double)sarNum/sarDen : 1d;
        // The IJK native auto-rotation path reports oriented frame dimensions,
        // while rotated frames still carry the selected stream's coded SAR.
        if(codedWidth>0 && codedHeight>0 && codedWidth!=codedHeight &&
           width==codedHeight && height==codedWidth) sar=1d/sar;
        return (double)width/height*sar;
    }
}