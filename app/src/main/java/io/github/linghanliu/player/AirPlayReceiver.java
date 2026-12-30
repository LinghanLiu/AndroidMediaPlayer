package io.github.linghanliu.player;

import android.content.Context;
import android.media.AudioManager;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.util.Log;
import android.view.Surface;
import io.github.jqssun.airplay.bridge.NativeBridge;
import io.github.jqssun.airplay.bridge.RaopCallbackHandler;
import java.io.File;
import java.net.NetworkInterface;
import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.Map;

/** Built-in Apple AirPlay 2 Screen Mirroring & Audio receiver backed by libairplay_native.so + RK3528 MediaCodec. */
final class AirPlayReceiver implements AutoCloseable {
    private static final String TAG = "AmpAirPlay";

    interface Host {
        void onAirPlayMirrorStart(String clientInfo);
        void onAirPlayMirrorStop();
        void onAirPlayVideoSize(int width, int height);
        void onAirPlayUrlPlay(String url);
        Surface acquireMirrorSurface();
    }

    private final Context context;
    private final Host host;
    private final Object codecLock = new Object();
    private NsdManager nsd;
    private NsdManager.RegistrationListener airplayReg;
    private NsdManager.RegistrationListener raopReg;
    private long handle;
    private volatile boolean started;
    private volatile boolean mirroring;
    private volatile boolean disconnecting;
    private volatile String deviceName = "智播系统";
    private volatile int port;
    private volatile int lastDisplayW = 1920, lastDisplayH = 1080;
    private volatile float clientVolumeDb = 0f;
    private volatile int videoW, videoH;
    private volatile boolean audioRunning;

    private MediaCodec codec;
    private boolean codecH265;
    private Surface boundSurface;
    private final MediaCodec.BufferInfo bufInfo = new MediaCodec.BufferInfo();

    AirPlayReceiver(Context context, Host host) {
        this.context = context.getApplicationContext();
        this.host = host;
    }

    boolean isAvailable() { return NativeBridge.isAvailable(); }
    boolean isStarted() { return started; }
    boolean isMirroring() { return mirroring; }
    String getDeviceName() { return deviceName; }
    int getPort() { return port; }

    synchronized boolean start(String name, int displayW, int displayH) {
        if (!NativeBridge.isAvailable()) return false;
        if (displayW > 0) lastDisplayW = displayW;
        if (displayH > 0) lastDisplayH = displayH;
        if (started && name != null && name.equals(deviceName)) return true;
        if (started) stop();
        if (name != null && !name.trim().isEmpty()) deviceName = name.trim();

        try {
            configureAudioDefaults();
            byte[] mac = resolveMacAddress();
            File keyFile = new File(context.getFilesDir(), "airplay_key.bin");
            handle = NativeBridge.nativeInit(callback, mac, deviceName, keyFile.getAbsolutePath(), false, false);
            if (handle == 0L) {
                Log.w(TAG, "nativeInit returned 0");
                return false;
            }
            int w = 1920;
            int h = 1080;
            NativeBridge.nativeSetDisplaySize(handle, w, h, 60);
            NativeBridge.nativeSetPlist(handle, "maxFPS", 60);
            NativeBridge.nativeSetPlist(handle, "overscanned", 0);
            /* Use H.264 (AVC) on RK3528: c2.rk.hevc.decoder crashes on non-16-aligned portrait HEVC */
            NativeBridge.nativeSetH265Enabled(handle, false);
            NativeBridge.nativeSetCodecs(handle, true, true);
            NativeBridge.nativeSetHlsEnabled(handle, true);
            NativeBridge.nativeSetFeature(handle, NativeBridge.FT_MIRROR, true);
            NativeBridge.nativeSetFeature(handle, NativeBridge.FT_AUDIO, true);

            int boundPort = -1;
            for (int candidate : new int[]{7100, 7200, 7300, 7400, 7000}) {
                boundPort = NativeBridge.nativeStart(handle, candidate);
                if (boundPort > 0) break;
            }
            if (boundPort <= 0) {
                Log.w(TAG, "nativeStart failed on all candidate ports");
                NativeBridge.nativeDestroy(handle);
                handle = 0L;
                return false;
            }
            port = boundPort;
            started = true;
            registerMdns(boundPort);
            Log.i(TAG, "AirPlay receiver started: name=" + deviceName + " port=" + boundPort);
            return true;
        } catch (Throwable e) {
            Log.w(TAG, "AirPlay start failed", e);
            stop();
            return false;
        }
    }

    /**
     * Immediately release the MediaCodec/Surface and drop the active iPhone AirPlay mirroring session,
     * then asynchronously restart the native receiver so AirPlay remains ready for future casts.
     */
    synchronized boolean disconnectActiveSession() {
        boolean hadSession = mirroring || audioRunning;
        synchronized (codecLock) {
            if (codec != null) hadSession = true;
        }
        if (!hadSession) return false;
        disconnecting = true;
        mirroring = false;
        synchronized (codecLock) {
            releaseCodecLocked();
            boundSurface = null;
        }
        long h = handle;
        if (h != 0L && audioRunning) {
            try { NativeBridge.nativeServerAudioStop(h); } catch (RuntimeException ignored) { }
            audioRunning = false;
        }
        final boolean shouldRestart = started;
        final String savedName = deviceName;
        final int w = lastDisplayW;
        final int hgt = lastDisplayH;
        new Thread(() -> {
            try {
                synchronized (AirPlayReceiver.this) {
                    if (shouldRestart && started) {
                        stop();
                        start(savedName, w, hgt);
                    }
                }
            } finally {
                disconnecting = false;
            }
        }, "AMP-airplay-reset").start();
        Log.i(TAG, "Disconnected active AirPlay session (surface released immediately)");
        return true;
    }

    synchronized void stop() {
        unregisterMdns();
        releaseCodec();
        if (handle != 0L) {
            try {
                if (audioRunning) {
                    NativeBridge.nativeServerAudioStop(handle);
                    audioRunning = false;
                }
                NativeBridge.nativeStop(handle);
                NativeBridge.nativeDestroy(handle);
            } catch (RuntimeException ignored) { }
            handle = 0L;
        }
        boolean wasMirroring = mirroring;
        mirroring = false;
        started = false;
        port = 0;
        if (wasMirroring) host.onAirPlayMirrorStop();
        Log.i(TAG, "AirPlay receiver stopped");
    }

    void attachSurface(Surface surface) {
        synchronized (codecLock) {
            if (surface == boundSurface) return;
            boundSurface = surface;
            if (codec != null) {
                releaseCodecLocked();
            }
        }
    }

    @Override public void close() { stop(); }

    private void configureAudioDefaults() {
        try {
            AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                String sr = am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE);
                String fpb = am.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER);
                int sampleRate = sr != null ? Integer.parseInt(sr) : 48000;
                int frames = fpb != null ? Integer.parseInt(fpb) : 256;
                NativeBridge.nativeSetDefaultStreamValues(sampleRate, frames);
            }
        } catch (RuntimeException ignored) { }
    }

    private void registerMdns(int listenPort) {
        nsd = (NsdManager) context.getSystemService(Context.NSD_SERVICE);
        if (nsd == null || handle == 0L) return;
        try {
            String serverName = NativeBridge.nativeGetServerName(handle);
            if (serverName == null || serverName.isEmpty()) serverName = deviceName;
            Map<String, String> apTxt = NativeBridge.nativeGetAirplayTxtRecords(handle);
            NsdServiceInfo apInfo = new NsdServiceInfo();
            apInfo.setServiceName(serverName);
            apInfo.setServiceType("_airplay._tcp.");
            apInfo.setPort(listenPort);
            if (apTxt != null) {
                for (Map.Entry<String, String> e : apTxt.entrySet()) {
                    if (e.getKey() != null && e.getValue() != null) {
                        apInfo.setAttribute(e.getKey(), e.getValue());
                    }
                }
            }
            airplayReg = new NsdManager.RegistrationListener() {
                @Override public void onRegistrationFailed(NsdServiceInfo s, int err) { Log.w(TAG, "_airplay._tcp reg failed: " + err); }
                @Override public void onUnregistrationFailed(NsdServiceInfo s, int err) {}
                @Override public void onServiceRegistered(NsdServiceInfo s) { Log.i(TAG, "Registered " + s.getServiceName() + "._airplay._tcp:" + listenPort); }
                @Override public void onServiceUnregistered(NsdServiceInfo s) {}
            };
            nsd.registerService(apInfo, NsdManager.PROTOCOL_DNS_SD, airplayReg);

            String raopName = NativeBridge.nativeGetRaopServiceName(handle);
            Map<String, String> raopTxt = NativeBridge.nativeGetRaopTxtRecords(handle);
            if (raopName != null && !raopName.isEmpty()) {
                NsdServiceInfo raopInfo = new NsdServiceInfo();
                raopInfo.setServiceName(raopName);
                raopInfo.setServiceType("_raop._tcp.");
                raopInfo.setPort(listenPort);
                if (raopTxt != null) {
                    for (Map.Entry<String, String> e : raopTxt.entrySet()) {
                        if (e.getKey() != null && e.getValue() != null) {
                            raopInfo.setAttribute(e.getKey(), e.getValue());
                        }
                    }
                }
                raopReg = new NsdManager.RegistrationListener() {
                    @Override public void onRegistrationFailed(NsdServiceInfo s, int err) { Log.w(TAG, "_raop._tcp reg failed: " + err); }
                    @Override public void onUnregistrationFailed(NsdServiceInfo s, int err) {}
                    @Override public void onServiceRegistered(NsdServiceInfo s) { Log.i(TAG, "Registered " + s.getServiceName() + "._raop._tcp:" + listenPort); }
                    @Override public void onServiceUnregistered(NsdServiceInfo s) {}
                };
                nsd.registerService(raopInfo, NsdManager.PROTOCOL_DNS_SD, raopReg);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "mDNS registration failed", e);
        }
    }

    private void unregisterMdns() {
        if (nsd == null) return;
        if (airplayReg != null) {
            try { nsd.unregisterService(airplayReg); } catch (RuntimeException ignored) { }
            airplayReg = null;
        }
        if (raopReg != null) {
            try { nsd.unregisterService(raopReg); } catch (RuntimeException ignored) { }
            raopReg = null;
        }
    }

    private void releaseCodec() {
        synchronized (codecLock) {
            releaseCodecLocked();
        }
    }

    private void releaseCodecLocked() {
        if (codec != null) {
            try { codec.stop(); } catch (RuntimeException ignored) { }
            try { codec.release(); } catch (RuntimeException ignored) { }
            codec = null;
        }
    }

    private boolean ensureCodecLocked(boolean isH265) {
        if (codec != null && codecH265 == isH265) return true;
        releaseCodecLocked();
        Surface s = boundSurface != null && boundSurface.isValid() ? boundSurface : host.acquireMirrorSurface();
        if (s == null || !s.isValid()) return false;
        boundSurface = s;
        String mime = isH265 ? "video/hevc" : "video/avc";
        try {
            int initW = videoW > 0 ? ((videoW + 15) & ~15) : 1920;
            int initH = videoH > 0 ? ((videoH + 15) & ~15) : 1080;
            MediaCodec mc = MediaCodec.createDecoderByType(mime);
            MediaFormat fmt = MediaFormat.createVideoFormat(mime, initW, initH);
            fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2 * 1024 * 1024);
            try { fmt.setInteger("low-latency", 1); } catch (RuntimeException ignored) { }
            mc.configure(fmt, s, null, 0);
            mc.start();
            codec = mc;
            codecH265 = isH265;
            Log.i(TAG, "Opened AirPlay HW decoder " + mime + " init=" + initW + "x" + initH);
            return true;
        } catch (Exception e) {
            Log.w(TAG, "Could not open AirPlay MediaCodec " + mime, e);
            return false;
        }
    }

    private void drainOutputsLocked() {
        for (int i = 0; i < 8; i++) {
            int outIdx = codec.dequeueOutputBuffer(bufInfo, 0);
            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat of = codec.getOutputFormat();
                int ow = of.containsKey(MediaFormat.KEY_WIDTH) ? of.getInteger(MediaFormat.KEY_WIDTH) : videoW;
                int oh = of.containsKey(MediaFormat.KEY_HEIGHT) ? of.getInteger(MediaFormat.KEY_HEIGHT) : videoH;
                if (ow > 0 && oh > 0) {
                    videoW = ow;
                    videoH = oh;
                    host.onAirPlayVideoSize(ow, oh);
                }
                continue;
            }
            if (outIdx < 0) break;
            codec.releaseOutputBuffer(outIdx, true);
        }
    }

    private void feedVideo(byte[] data, long ntpTimeNs, boolean isH265) {
        if (data == null || data.length == 0) return;
        synchronized (codecLock) {
            if (!ensureCodecLocked(isH265)) return;
            try {
                // Always drain pending outputs BEFORE requesting an input buffer so the queue never stalls.
                drainOutputsLocked();
                int inIdx = -1;
                for (int attempt = 0; attempt < 4; attempt++) {
                    inIdx = codec.dequeueInputBuffer(15000);
                    if (inIdx >= 0) break;
                    drainOutputsLocked();
                }
                if (inIdx >= 0) {
                    ByteBuffer inBuf = codec.getInputBuffer(inIdx);
                    if (inBuf != null && inBuf.capacity() >= data.length) {
                        inBuf.clear();
                        inBuf.put(data);
                        long ptsUs = ntpTimeNs > 0 ? (ntpTimeNs / 1000L) : (System.nanoTime() / 1000L);
                        codec.queueInputBuffer(inIdx, 0, data.length, ptsUs, 0);
                    } else {
                        Log.w(TAG, "AirPlay frame too large for input buffer: " + data.length
                                + " > " + (inBuf != null ? inBuf.capacity() : 0));
                        codec.queueInputBuffer(inIdx, 0, 0, 0, 0);
                    }
                } else {
                    Log.w(TAG, "AirPlay decoder input timeout, dropped " + data.length + "B packet");
                }
                drainOutputsLocked();
            } catch (RuntimeException e) {
                Log.w(TAG, "AirPlay decode error, resetting codec: " + e.getMessage());
                releaseCodecLocked();
            }
        }
    }

    private static byte[] resolveMacAddress() {
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (nif.isLoopback() || !nif.isUp()) continue;
                byte[] hw = nif.getHardwareAddress();
                if (hw != null && hw.length == 6) return hw;
            }
        } catch (Exception ignored) { }
        return new byte[]{(byte) 0x90, (byte) 0x0e, (byte) 0xb3, (byte) 0xbe, (byte) 0xf8, (byte) 0xfb};
    }

    private final RaopCallbackHandler callback = new RaopCallbackHandler() {
        @Override public void onVideoData(byte[] data, long ntpTimeNs, boolean isH265) {
            if (disconnecting) return;
            if (!mirroring) {
                mirroring = true;
                host.onAirPlayMirrorStart("Apple AirPlay");
            }
            feedVideo(data, ntpTimeNs, isH265);
        }

        @Override public void onAudioFormat(int ct, int spf, boolean usingScreen) {
            if (disconnecting) return;
            long h = handle;
            if (h == 0L) return;
            try {
                NativeBridge.nativeServerAudioConfigure(h, 40, 95, 0, false, false, true, true, false);
                NativeBridge.nativeServerAudioFormat(h, ct, spf);
                if (!audioRunning) {
                    audioRunning = NativeBridge.nativeServerAudioStart(h);
                }
                Log.i(TAG, "AirPlay audio started: ct=" + ct + " spf=" + spf + " running=" + audioRunning);
            } catch (RuntimeException e) {
                Log.w(TAG, "AirPlay audio start failed", e);
            }
        }

        @Override public void onVideoSize(float srcW, float srcH, float w, float h) {
            if (disconnecting) return;
            int rw = Math.round(w > 0 ? w : srcW);
            int rh = Math.round(h > 0 ? h : srcH);
            if (rw > 0 && rh > 0) {
                videoW = rw;
                videoH = rh;
                host.onAirPlayVideoSize(rw, rh);
            }
        }

        @Override public void onClientVolume(float db) {
            clientVolumeDb = db;
            long h = handle;
            if (h == 0L) return;
            float gain = db <= -140f ? 0f : (float) Math.pow(10.0, db / 20.0);
            try { NativeBridge.nativeServerAudioSetClientGain(h, Math.max(0f, Math.min(1f, gain))); }
            catch (RuntimeException ignored) { }
        }

        @Override public float onClientVolumeQuery() { return clientVolumeDb; }

        @Override public void onAudioTeardown() {
            long h = handle;
            if (h != 0L && audioRunning) {
                try { NativeBridge.nativeServerAudioStop(h); } catch (RuntimeException ignored) { }
                audioRunning = false;
            }
        }

        @Override public void onConnectionInit() { Log.i(TAG, "AirPlay client connected"); }

        @Override public void onConnectionDestroy() {
            if (disconnecting) return;
            Log.i(TAG, "AirPlay client disconnected");
            onAudioTeardown();
            releaseCodec();
            if (mirroring) {
                mirroring = false;
                host.onAirPlayMirrorStop();
            }
        }

        @Override public void onConnectionReset(int reason) {
            Log.i(TAG, "AirPlay connection reset: " + reason);
            releaseCodec();
        }

        @Override public void onDisplayPin(String pin) { Log.i(TAG, "AirPlay PIN: " + pin); }
        @Override public void onMetadata(byte[] data) {}
        @Override public void onCoverArt(byte[] data) {}
        @Override public void onProgress(long start, long curr, long end) {}
        @Override public void onDacpId(String dacpId, String activeRemote) {}

        @Override public void onMirrorRunning(boolean running) {
            if (disconnecting) return;
            Log.i(TAG, "AirPlay mirror running=" + running);
            if (running && !mirroring) {
                mirroring = true;
                host.onAirPlayMirrorStart("Apple AirPlay");
            } else if (!running && mirroring) {
                mirroring = false;
                releaseCodec();
                host.onAirPlayMirrorStop();
            }
        }

        @Override public void onVideoPlay(String location, float startPositionSeconds) {
            if (location != null && !location.isEmpty()) {
                Log.i(TAG, "AirPlay URL play: " + location);
                host.onAirPlayUrlPlay(location);
            }
        }

        @Override public void onVideoScrub(float positionSeconds) {}
        @Override public void onVideoRate(float rate) {}
        @Override public void onVideoStop() { host.onAirPlayMirrorStop(); }
        @Override public void onVideoSessionPoll() {}
        @Override public void onLog(String msg) { if (msg != null) Log.d(TAG, msg); }
    };
}
