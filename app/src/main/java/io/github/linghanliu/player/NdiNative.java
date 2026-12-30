package io.github.linghanliu.player;

import android.system.Os;
import android.view.Surface;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/** JNI bridge to official NDI (libndi.so) via libampndi.so. */
final class NdiNative {
    private static final boolean LOADED;

    static {
        boolean ok = false;
        try {
            // Configure NDI_CONFIG_DIR BEFORE loading libndi.so so its static constructors
            // see direct-TCP mode (skipping the 5-second RUDP/UDP fallback timeout).
            try {
                String dir = "/data/user/0/" + BuildConfig.APPLICATION_ID + "/files";
                File f = new File(dir, "ndi-config.v1.json");
                String cfg = "{\"ndi\":{\"tcp\":{\"recv\":{\"enable\":false}},"
                        + "\"rudp\":{\"recv\":{\"enable\":false}},"
                        + "\"unicast\":{\"recv\":{\"enable\":false}},"
                        + "\"multicast\":{\"recv\":{\"enable\":false}}}}\n";
                try (FileOutputStream fos = new FileOutputStream(f)) {
                    fos.write(cfg.getBytes(StandardCharsets.UTF_8));
                }
                Os.setenv("NDI_CONFIG_DIR", dir, true);
            } catch (Throwable cfgErr) {
                android.util.Log.w("NdiNative", "NDI config pre-init warning: " + cfgErr.getMessage());
            }
            try {
                System.loadLibrary("amp_avutil59");
                System.loadLibrary("amp_avcodec61");
            } catch (UnsatisfiedLinkError | SecurityException hxErr) {
                android.util.Log.w("NdiNative", "NDI|HX HW shim load warning: " + hxErr.getMessage());
            }
            System.loadLibrary("ndi");
            System.loadLibrary("ampndi");
            ok = true;
        } catch (UnsatisfiedLinkError | SecurityException e) {
            android.util.Log.w("NdiNative", "NDI native libraries unavailable: " + e.getMessage());
        }
        LOADED = ok;
    }

    private NdiNative() {}

    static boolean isAvailable() { return LOADED; }

    static String version() {
        return LOADED ? nativeVersion() : null;
    }

    static String[] discoverSources(int waitMs) {
        return LOADED ? nativeDiscoverSources(waitMs) : new String[0];
    }

    static long startReceiver(String ndiName, String urlAddress, Surface surface) {
        return LOADED ? nativeStartReceiver(ndiName, urlAddress, surface) : 0L;
    }

    static int renderNextFrame(long handle, int timeoutMs, int[] outDims) {
        return LOADED ? nativeRenderNextFrame(handle, timeoutMs, outDims) : -1;
    }

    static void abortDirect() {
        if (LOADED) nativeAbortDirect();
    }

    static void stopReceiver(long handle) {
        if (LOADED && handle != 0L) nativeStopReceiver(handle);
    }

    private static native String nativeVersion();
    private static native String[] nativeDiscoverSources(int waitMs);
    private static native long nativeStartReceiver(String ndiName, String urlAddress, Surface surface);
    private static native int nativeRenderNextFrame(long handle, int timeoutMs, int[] outDims);
    private static native void nativeAbortDirect();
    private static native void nativeStopReceiver(long handle);
}
