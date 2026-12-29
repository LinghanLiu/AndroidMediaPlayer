package io.github.linghanliu.player;

import android.view.Surface;

/** Dedicated live NDI receiver that blits RGBA frames directly to SurfaceView's ANativeWindow. */
final class NdiLivePlayer {
    interface Callback {
        void onFirstFrame(int width, int height);
        void onSizeChanged(int width, int height);
        void onError(String message);
    }

    private final String ndiName;
    private final String urlAddress;
    private final Surface surface;
    private final Callback callback;
    private volatile boolean released;
    private volatile float measuredFps;
    private volatile int videoWidth, videoHeight;
    private Thread worker;

    NdiLivePlayer(String ndiName, String urlAddress, Surface surface, Callback callback) {
        this.ndiName = ndiName;
        this.urlAddress = urlAddress == null ? "" : urlAddress;
        this.surface = surface;
        this.callback = callback;
    }

    void startAsync() {
        worker = new Thread(this::runLoop, "AMP-ndi-rx");
        worker.setPriority(Thread.MAX_PRIORITY - 1);
        worker.start();
    }

    float getOutputFps() { return measuredFps; }

    void release() {
        released = true;
        NdiNative.abortDirect();
        Thread t = worker;
        if (t != null && t != Thread.currentThread()) {
            t.interrupt();
            try {
                t.join(3000L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void runLoop() {
        if (!NdiNative.isAvailable()) {
            if (!released) callback.onError("NDI native library is unavailable");
            return;
        }
        long handle = NdiNative.startReceiver(ndiName, urlAddress, surface);
        if (handle == 0L) {
            if (!released) callback.onError("Could not connect to NDI source: " + ndiName);
            return;
        }
        try {
            int[] dims = new int[2];
            boolean firstFrame = false;
            long fpsWindowStart = System.nanoTime();
            int fpsFrames = 0;
            while (!released) {
                int r = NdiNative.renderNextFrame(handle, 30, dims);
                if (r < 0) break;
                if (r > 0) {
                    int w = dims[0], h = dims[1];
                    if (w > 0 && h > 0 && (w != videoWidth || h != videoHeight)) {
                        videoWidth = w;
                        videoHeight = h;
                        if (firstFrame && !released) callback.onSizeChanged(w, h);
                    }
                    if (!firstFrame && !released) {
                        firstFrame = true;
                        callback.onFirstFrame(videoWidth, videoHeight);
                    }
                    fpsFrames += r;
                    long now = System.nanoTime();
                    long elapsed = now - fpsWindowStart;
                    if (elapsed >= 500_000_000L) {
                        measuredFps = (float) (fpsFrames * 1_000_000_000.0 / elapsed);
                        fpsFrames = 0;
                        fpsWindowStart = now;
                    }
                }
            }
        } catch (RuntimeException e) {
            if (!released) callback.onError("NDI playback error: " + e.getMessage());
        } finally {
            NdiNative.stopReceiver(handle);
        }
    }
}
