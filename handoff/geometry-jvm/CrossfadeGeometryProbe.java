
package io.github.linghanliu.player;
final class CrossfadeGeometryProbe {
    static int passes;
    static void ok(boolean value,String label) {
        if(!value)throw new AssertionError(label);
        System.out.println("PASS "+label);passes++;
    }
    static void size(CrossfadeGeometry a,int x,int y,int w,int h,long bytes,String label) {
        ok(a!=null&&a.left==x&&a.top==y&&a.width==w&&a.height==h&&a.bytes==bytes,label);
    }
    public static void main(String[] ignored) {
        CrossfadeGeometry full=CrossfadeGeometry.atDisplayPixels(1920,1080,1,1);
        size(full,0,0,1920,1080,8294400,"Full HD exact coverage, 8,294,400 ARGB bytes");
        size(CrossfadeGeometry.atDisplayPixels(1920,1080,1,800f/1080),0,140,1920,800,6144000,"Wide fit visible content exact; native bars remain 140 pixels");
        size(CrossfadeGeometry.atDisplayPixels(1920,1080,608f/1920,1),656,0,608,1080,2626560,"Portrait fit content only, centered in full viewport");
        size(CrossfadeGeometry.atDisplayPixels(1920,1200,1,1),0,0,1920,1200,9216000,"1920x1200 fits full exact output");
        size(CrossfadeGeometry.atDisplayPixels(2560,1440,1,1),0,0,2560,1440,14745600,"1440p exact allowed, not scaled down");
        ok(CrossfadeGeometry.atDisplayPixels(3840,2160,1,800f/2160)==null,"4K viewport rejects rather than silently downsample even when letterboxed");
        ok(CrossfadeGeometry.atDisplayPixels(2560,1600,1,1)==null,"Output pixel budget rejected");
        ok(CrossfadeGeometry.atDisplayPixels(1920,1080,Float.NaN,0.8f)==null,"Invalid transform must hard-cut");
        ok(CrossfadeGeometry.atDisplayPixels(1920,1080,1.01f,1f)==null,"Crop/zoom transform does not risk silent approximation");
        ok(full.matchesViewport(1920,1080)&&!full.matchesViewport(1920,1081),"Retained frame cannot stretch after a layout size change");
        CrossfadeGeometry.Budget ledger=new CrossfadeGeometry.Budget();
        ok(ledger.reserve(full.bytes)&&ledger.reserve(full.bytes),"Two full-HD frames fit aggregate guard during handoff/recycle");
        ok(!ledger.reserve(full.bytes)&&ledger.reserved()==2*full.bytes,"Third full-HD allocation is skipped (no low-resolution fallback)");
        ledger.release(full.bytes);
        ok(ledger.reserve(full.bytes),"Budget and next exact switch restored when recycle completes");
        ledger.release(full.bytes);ledger.release(full.bytes);
        ok(ledger.reserved()==0,"Budget returned after stops");
        ok(!ledger.reserve(0)&&!ledger.reserve(CrossfadeGeometry.MAX_SNAPSHOT_BYTES+1),"Invalid allocation sizes rejected");
        System.out.println("PASS all "+passes+" geometry/memory assertions, JVM only.");
    }
}
