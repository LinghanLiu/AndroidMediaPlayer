
package io.github.linghanliu.player;
final class GeometryProbe {
    static int n;
    static void expect(int w,int h,double r,boolean fill,int l,int t,int cw,int ch){
        DisplayGeometry.Bounds b=DisplayGeometry.fit(w,h,r,fill);
        if(b.left!=l || b.top!=t || b.width!=cw || b.height!=ch)
            throw new AssertionError("unexpected aperture "+b.left+","+b.top+","+b.width+","+b.height);
        n++;
    }
    static void ratio(double value,double expected) {
        if(Math.abs(value-expected)>1e-10)throw new AssertionError(value+" != "+expected);
        n++;
    }
    public static void main(String[] args){
        expect(1920,1080,3,false,0,220,1920,640);
        expect(1920,1080,3,true,0,0,1920,1080);
        expect(640,360,3,false,0,73,640,213);
        expect(1920,1080,16d/9,false,0,0,1920,1080);
        expect(1920,1080,9d/16,false,656,0,608,1080);
        expect(1920,1080,1,false,420,0,1080,1080);
        expect(1080,1920,16d/9,false,0,656,1080,608);
        expect(1920,1080,0,false,0,0,1920,1080);
        expect(1920,1080,Double.NaN,false,0,0,1920,1080);
        expect(0,1080,3,false,0,0,0,0);
        expect(301,237,0.000001,false,150,0,1,237);
        expect(301,237,1000000,false,0,118,301,1);
        ratio(DisplayGeometry.videoRatio(640,480,2,1,640,480),8d/3);
        ratio(DisplayGeometry.videoRatio(480,640,2,1,640,480),3d/8);
        ratio(DisplayGeometry.videoRatio(640,480,0,0,640,480),4d/3);
        ratio(DisplayGeometry.videoRatio(480,640,1,1,640,480),3d/4);
        ratio(DisplayGeometry.videoRatio(0,480,2,1,640,480),0);
        expect(1920,1080,DisplayGeometry.videoRatio(480,640,2,1,640,480),false,757,0,405,1080);
        expect(1920,1080,DisplayGeometry.videoRatio(640,480,2,1,640,480),false,0,180,1920,720);
        System.out.println("PASS "+n+" deterministic fit/fill, viewport/pad, SAR/orientation geometry assertions (JVM only)");
    }
}
