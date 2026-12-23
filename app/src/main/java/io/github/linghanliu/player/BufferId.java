package io.github.linghanliu.player;

import android.hardware.HardwareBuffer;
import android.util.Log;

/** Use the API-31 NDK buffer ID; Java getId is absent on some Android 13 devices. */
final class BufferId {
    private static final boolean loaded;
    static {
        boolean ok=false;
        try { System.loadLibrary("amp_bufferid");ok=true; }
        catch(LinkageError e){Log.w("WarpGLView","Buffer-ID bridge unavailable; using baseline import",e);}
        loaded=ok;
    }
    static boolean available(){return loaded;}
    static long id(HardwareBuffer buffer){return loaded?nativeId(buffer):0;}
    private static native long nativeId(HardwareBuffer buffer);
}
