package io.github.linghanliu.player;
import android.graphics.Bitmap;
final class AndroidStillImageDecoder {
 static final long MAX_INPUT_BYTES=25L*1024*1024;
 static boolean supported(){return true;}
 static Bitmap decode(java.io.File f,String m){throw new AssertionError("Native decoders not invoked in this fixture");}
}