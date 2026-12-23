package io.github.linghanliu.player;

import android.hardware.HardwareBuffer;
import android.util.Log;

final class DownscaleNative {
    static final boolean available;
    static {
        boolean loaded=false;
        try {System.loadLibrary("amp_downscale_probe");loaded=true;}
        catch(LinkageError e){Log.w("Downscale","Native buffer metadata unavailable",e);}
        available=loaded;
    }
    static native int stride(HardwareBuffer buffer);
    static native String rgaAccess();
}
