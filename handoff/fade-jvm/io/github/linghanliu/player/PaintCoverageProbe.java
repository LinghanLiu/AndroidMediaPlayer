package io.github.linghanliu.player;
import android.graphics.*;
public class PaintCoverageProbe {
 static void ok(boolean v,String s){if(!v)throw new AssertionError(s);System.out.println("PASS "+s);}
 static void verify(Bitmap image,boolean fill,int calls,String label){
  V1StillSurface.PostedFrame f=new V1StillSurface.PostedFrame(image,1920,1080,fill);Canvas c=new Canvas();Paint paint=new Paint();
  f.drawReveal(c,paint,127);
  ok(c.draw.size()==calls && paint.a==255,label+" count and restored paint");
  for(int xx:new int[]{0,319,959,1919})for(int yy:new int[]{0,139,140,539,939,940,1079}){
   int count=0;for(int[] r:c.draw)if(xx>=r[0]&&xx<r[2]&&yy>=r[1]&&yy<r[3]&&r[4]==127) count++;
   if(count!=1)throw new AssertionError(label+" double or missing alpha "+xx+","+yy+" count "+count);
  }
  ok(true,label+" disjoint coverage: each sampled pixel blended exactly once");
 }
 public static void main(String[] args){
  Bitmap image=new Bitmap();
  verify(image,false,3,"wide SOURCE");
  verify(image,true,1,"WINDOW fill");
  image.width=800;image.height=1080;verify(image,false,3,"portrait SOURCE");
  image.alpha=true;
  Bitmap flat=V1StillSurface.opaqueAgainstBlack(image);ok(flat!=image&&!flat.hasAlpha()&&flat.width==image.width&&flat.height==image.height,"one opaque same-size clone for alpha source");
  Canvas c=new Canvas();new V1StillSurface.PostedFrame(image,1920,1080,false).drawReveal(c,new Paint(),127);
  ok(c.draw.isEmpty(),"alpha source not blended unflattened");
  Bitmap.fail=true;ok(V1StillSurface.opaqueAgainstBlack(image)==image,"OOM preserves image for hard-cut fallback");
 }
}
