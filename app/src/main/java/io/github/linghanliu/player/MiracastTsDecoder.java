package io.github.linghanliu.player;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.util.Log;
import android.view.Surface;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Zero-copy MPEG-TS H.264 demuxer + Android Hardware MediaCodec decoder for built-in Miracast Sink.
 * Extracts Annex-B H.264 Access Units from 188-byte TS packets directly on the RTP receive thread
 * and renders them straight to 智播系统's SurfaceView with minimal latency.
 */
final class MiracastTsDecoder implements AutoCloseable {
    private static final String TAG = "AmpMiracastDec";
    private static final int MAX_PES_BYTES = 2 * 1024 * 1024;

    interface SurfaceProvider {
        Surface acquireSurface();
        void onVideoSize(int width, int height);
        default void onPacketLoss() { }
    }

    private final SurfaceProvider provider;
    private final Object codecLock = new Object();
    private final ByteArrayOutputStream videoPes = new ByteArrayOutputStream(131072);
    private final ByteArrayOutputStream audioPes = new ByteArrayOutputStream(16384);
    private final ArrayBlockingQueue<byte[]> audioQueue = new ArrayBlockingQueue<>(64);
    private final MediaCodec.BufferInfo bufInfo = new MediaCodec.BufferInfo();
    private MediaCodec codec;
    private Surface boundSurface;
    private int videoPid = -1;
    private int audioPid = -1;
    private int lastVideoCc = -1;
    private boolean pesCorrupted = false;
    private long ccErrors = 0L;
    private long currentPtsUs = 0L;
    private int videoW = 1920, videoH = 1080;
    private long framesDecoded = 0L;
    private long framesDropped = 0L;
    private long lastStatsMs = 0L;
    private long lastStatsFrames = 0L;
    private long statsVideoBytes = 0L;
    private int statsMaxAuBytes = 0;
    private boolean codecNeedsKey = true;
    private boolean needsFlush = false;
    private byte[] cachedSpsPps = null;
    private volatile boolean closed;
    private Thread audioThread;
    private MediaCodec audioCodec;
    private AudioTrack audioTrack;
    private int audioSampleRate = 0;
    private int audioChannels = 0;
    private long audioFramesDecoded = 0L;

    private static final int[] ADTS_SAMPLE_RATES = {
        96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050,
        16000, 12000, 11025, 8000, 7350
    };

    MiracastTsDecoder(SurfaceProvider provider) {
        this.provider = provider;
    }

    /** Called in stream order when RTP detects a sequence gap (immune to TS CC mod-16 wrap). */
    void onDiscontinuity() {
        if (closed) return;
        videoPes.reset();
        pesCorrupted = true;
        codecNeedsKey = true;
        needsFlush = true;
        lastVideoCc = -1;
        framesDropped++;
    }

    void feedTs(byte[] data, int offset, int length) {
        if (closed || data == null || length < 188) return;
        int end = offset + length;
        int pos = offset;
        while (pos + 188 <= end) {
            if (data[pos] != 0x47) {
                pos++;
                continue;
            }
            parseTsPacket(data, pos);
            pos += 188;
        }
    }

    private void parseTsPacket(byte[] d, int off) {
        boolean pusi = (d[off + 1] & 0x40) != 0;
        int pid = ((d[off + 1] & 0x1F) << 8) | (d[off + 2] & 0xFF);
        if (pid == 0 || pid == 1 || pid == 0x1FFF) return;
        int afc = (d[off + 3] >> 4) & 0x03;
        if ((afc & 0x01) == 0) return;

        int pOff = off + 4;
        if ((afc & 0x02) != 0) {
            int afLen = d[pOff] & 0xFF;
            pOff += 1 + afLen;
        }
        int pktEnd = off + 188;
        if (pOff >= pktEnd) return;
        int pLen = pktEnd - pOff;

        if ((videoPid < 0 || audioPid < 0) && pusi && pLen >= 9) {
            if (d[pOff] == 0x00 && d[pOff + 1] == 0x00 && d[pOff + 2] == 0x01) {
                int streamId = d[pOff + 3] & 0xFF;
                if (videoPid < 0 && streamId >= 0xE0 && streamId <= 0xEF) {
                    videoPid = pid;
                    Log.i(TAG, "Detected Miracast H.264 video PID=0x" + Integer.toHexString(pid)
                        + " streamId=0x" + Integer.toHexString(streamId));
                } else if (audioPid < 0 && streamId >= 0xC0 && streamId <= 0xDF) {
                    audioPid = pid;
                    Log.i(TAG, "Detected Miracast AAC audio PID=0x" + Integer.toHexString(pid)
                        + " streamId=0x" + Integer.toHexString(streamId));
                    startAudioThreadIfNeeded();
                }
            }
        }
        if (pid == audioPid && audioPid >= 0) {
            handleAudioTsPacket(d, pOff, pLen, pktEnd, pusi);
            return;
        }
        if (pid != videoPid) return;

        int cc = d[off + 3] & 0x0F;
        if (lastVideoCc >= 0) {
            int expectedCc = (lastVideoCc + 1) & 0x0F;
            if (cc != expectedCc && cc != lastVideoCc) {
                pesCorrupted = true;
                ccErrors++;
                provider.onPacketLoss();
            }
        }
        lastVideoCc = cc;

        if (pusi) {
            if (videoPes.size() > 0) {
                if (pesCorrupted) {
                    // Discard truncated/corrupted frame so MPP reference buffer is never smeared (prevents ghosting)
                    codecNeedsKey = true;
                    needsFlush = true;
                    framesDropped++;
                } else {
                    decodeAccessUnit(videoPes.toByteArray(), currentPtsUs);
                }
                videoPes.reset();
            }
            pesCorrupted = false;
            if (pLen >= 9 && d[pOff] == 0x00 && d[pOff + 1] == 0x00 && d[pOff + 2] == 0x01) {
                int flags = d[pOff + 7] & 0xFF;
                int hdrLen = d[pOff + 8] & 0xFF;
                if ((flags & 0x80) != 0 && pLen >= 14) {
                    long pts = (((long) (d[pOff + 9] & 0x0E)) << 29)
                        | (((long) (d[pOff + 10] & 0xFF)) << 22)
                        | (((long) (d[pOff + 11] & 0xFE)) << 14)
                        | (((long) (d[pOff + 12] & 0xFF)) << 7)
                        | (((long) (d[pOff + 13] & 0xFE)) >>> 1);
                    currentPtsUs = (pts * 1000L) / 90L;
                } else {
                    currentPtsUs = System.nanoTime() / 1000L;
                }
                int esStart = pOff + 9 + hdrLen;
                if (esStart < pktEnd) {
                    videoPes.write(d, esStart, pktEnd - esStart);
                }
            }
        } else if (videoPes.size() + pLen <= MAX_PES_BYTES) {
            videoPes.write(d, pOff, pLen);
        } else {
            videoPes.reset();
        }
    }

    /** Re-bind or detach the output Surface (e.g. when toggling Projection Blending on/off). */
    void attachSurface(Surface surface) {
        synchronized (codecLock) {
            if (surface == boundSurface && (surface == null || surface.isValid())) return;
            boundSurface = surface;
            if (codec != null) {
                releaseCodecLocked();
                codecNeedsKey = true;
                needsFlush = false;
                Log.i(TAG, "Miracast decoder rebound Surface (next=" + (surface != null && surface.isValid() ? "valid" : "null") + ")");
            }
        }
    }

    private boolean ensureCodecLocked() {
        if (closed) return false;
        if (codec != null) return true;
        Surface s = (boundSurface != null && boundSurface.isValid()) ? boundSurface : provider.acquireSurface();
        if (s == null || !s.isValid()) return false;
        boundSurface = s;
        try {
            MediaCodec mc = MediaCodec.createDecoderByType("video/avc");
            MediaFormat fmt = MediaFormat.createVideoFormat("video/avc", 1920, 1080);
            fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_PES_BYTES);
            try { fmt.setInteger("low-latency", 1); } catch (RuntimeException ignored) { }
            mc.configure(fmt, s, null, 0);
            mc.start();
            codec = mc;
            codecNeedsKey = true;
            lastStatsMs = android.os.SystemClock.elapsedRealtime();
            lastStatsFrames = 0L;
            framesDecoded = 0L;
            framesDropped = 0L;
            Log.i(TAG, "Opened Miracast HW decoder video/avc on SurfaceView");
            return true;
        } catch (Exception e) {
            Log.w(TAG, "Could not open Miracast MediaCodec: " + e.getMessage());
            return false;
        }
    }

    private static int scanNalFlags(byte[] au) {
        // bit 0: has IDR (5), bit 1: has SPS/PPS (7/8), bit 2: has non-IDR slice (1)
        int flags = 0;
        if (au == null || au.length < 5) return 0;
        for (int i = 0; i < au.length - 4; i++) {
            if (au[i] == 0 && au[i + 1] == 0) {
                int idx = -1;
                if (au[i + 2] == 1) idx = i + 3;
                else if (au[i + 2] == 0 && i + 4 < au.length && au[i + 3] == 1) idx = i + 4;
                if (idx >= 0 && idx < au.length) {
                    int nalType = au[idx] & 0x1F;
                    if (nalType == 5) flags |= 1;
                    else if (nalType == 7 || nalType == 8) flags |= 2;
                    else if (nalType == 1) flags |= 4;
                }
            }
        }
        return flags;
    }

    private void drainOutputsLocked() {
        for (int i = 0; i < 16; i++) {
            int outIdx = codec.dequeueOutputBuffer(bufInfo, 0);
            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat of = codec.getOutputFormat();
                int ow = of.containsKey(MediaFormat.KEY_WIDTH) ? of.getInteger(MediaFormat.KEY_WIDTH) : videoW;
                int oh = of.containsKey(MediaFormat.KEY_HEIGHT) ? of.getInteger(MediaFormat.KEY_HEIGHT) : videoH;
                if (of.containsKey("crop-left") && of.containsKey("crop-right")) {
                    ow = of.getInteger("crop-right") - of.getInteger("crop-left") + 1;
                }
                if (of.containsKey("crop-top") && of.containsKey("crop-bottom")) {
                    oh = of.getInteger("crop-bottom") - of.getInteger("crop-top") + 1;
                }
                if (ow > 0 && oh > 0) {
                    videoW = ow;
                    videoH = oh;
                    Log.i(TAG, "Miracast video output size: " + ow + "x" + oh);
                    provider.onVideoSize(ow, oh);
                }
                continue;
            }
            if (outIdx < 0) break;
            codec.releaseOutputBuffer(outIdx, true);
            framesDecoded++;
            if (framesDecoded == 1) {
                Log.i(TAG, "First Miracast hardware video frame rendered!");
            }
        }
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastStatsMs >= 5000L) {
            long df = framesDecoded - lastStatsFrames;
            long dt = Math.max(1L, now - lastStatsMs);
            double mbps = (statsVideoBytes * 8.0) / (dt * 1000.0);
            Log.i(TAG, String.format(java.util.Locale.US,
                "Miracast stats: %.1f fps, %.2f Mbps, maxAu=%dKB, total=%d, dropped=%d",
                (df * 1000.0) / dt, mbps, statsMaxAuBytes / 1024, framesDecoded, framesDropped));
            lastStatsMs = now;
            lastStatsFrames = framesDecoded;
            statsVideoBytes = 0L;
            statsMaxAuBytes = 0;
        }
    }

    private void queueAuLocked(byte[] au, long ptsUs) {
        for (int attempt = 0; attempt < 4; attempt++) {
            drainOutputsLocked();
            int inIdx = codec.dequeueInputBuffer(15_000);
            if (inIdx >= 0) {
                ByteBuffer inBuf = codec.getInputBuffer(inIdx);
                if (inBuf != null && inBuf.capacity() >= au.length) {
                    inBuf.clear();
                    inBuf.put(au);
                    codec.queueInputBuffer(inIdx, 0, au.length, ptsUs, 0);
                } else {
                    framesDropped++;
                    Log.w(TAG, "Miracast AU exceeds input buffer capacity: au=" + au.length
                        + " cap=" + (inBuf != null ? inBuf.capacity() : 0));
                    codec.queueInputBuffer(inIdx, 0, 0, 0, 0);
                }
                return;
            }
        }
        framesDropped++;
    }

    private static byte[] extractSpsPps(byte[] au) {
        if (au == null || au.length < 5) return null;
        ByteArrayOutputStream out = null;
        int i = 0;
        while (i < au.length - 4) {
            int scLen = 0;
            if (au[i] == 0 && au[i + 1] == 0) {
                if (au[i + 2] == 1) scLen = 3;
                else if (au[i + 2] == 0 && au[i + 3] == 1) scLen = 4;
            }
            if (scLen == 0) {
                i++;
                continue;
            }
            int nalStart = i + scLen;
            int nalEnd = au.length;
            for (int j = nalStart; j < au.length - 3; j++) {
                if (au[j] == 0 && au[j + 1] == 0 && (au[j + 2] == 1 || (au[j + 2] == 0 && au[j + 3] == 1))) {
                    nalEnd = j;
                    break;
                }
            }
            if (nalStart < nalEnd) {
                int nalType = au[nalStart] & 0x1F;
                if (nalType == 7 || nalType == 8) {
                    if (out == null) out = new ByteArrayOutputStream(128);
                    out.write(0); out.write(0); out.write(0); out.write(1);
                    out.write(au, nalStart, nalEnd - nalStart);
                }
            }
            i = nalEnd;
        }
        return out != null && out.size() > 0 ? out.toByteArray() : null;
    }

    private void decodeAccessUnit(byte[] au, long ptsUs) {
        if (closed || au == null || au.length < 4) return;
        statsVideoBytes += au.length;
        if (au.length > statsMaxAuBytes) statsMaxAuBytes = au.length;
        int nalFlags = scanNalFlags(au);
        boolean hasIdr = (nalFlags & 1) != 0;
        boolean hasSpsPps = (nalFlags & 2) != 0;
        boolean hasNonIdrSlice = (nalFlags & 4) != 0;
        if (hasSpsPps) {
            byte[] csd = extractSpsPps(au);
            if (csd != null) cachedSpsPps = csd;
        }
        synchronized (codecLock) {
            if (!ensureCodecLocked()) return;
            try {
                if (codecNeedsKey) {
                    if (hasIdr) {
                        if (needsFlush) {
                            codec.flush();
                            needsFlush = false;
                        }
                        byte[] toFeed = au;
                        if (!hasSpsPps && cachedSpsPps != null) {
                            toFeed = new byte[cachedSpsPps.length + au.length];
                            System.arraycopy(cachedSpsPps, 0, toFeed, 0, cachedSpsPps.length);
                            System.arraycopy(au, 0, toFeed, cachedSpsPps.length, au.length);
                        }
                        queueAuLocked(toFeed, ptsUs);
                        codecNeedsKey = false;
                    } else if (hasSpsPps && !hasNonIdrSlice) {
                        // Standalone SPS/PPS cached above; wait for a true IDR (NAL 5) before resuming
                        return;
                    } else {
                        // Discard P-frame before first/fresh IDR so reference buffer is never smeared
                        framesDropped++;
                        return;
                    }
                } else {
                    queueAuLocked(au, ptsUs);
                }
                drainOutputsLocked();
            } catch (RuntimeException e) {
                Log.w(TAG, "Miracast decode error, resetting codec: " + e.getMessage());
                releaseCodecLocked();
            }
        }
    }

    private void releaseCodecLocked() {
        if (codec != null) {
            try { codec.stop(); } catch (RuntimeException ignored) { }
            try { codec.release(); } catch (RuntimeException ignored) { }
            codec = null;
        }
    }

    private void handleAudioTsPacket(byte[] d, int pOff, int pLen, int pktEnd, boolean pusi) {
        if (pusi) {
            if (audioPes.size() > 0) {
                byte[] es = audioPes.toByteArray();
                audioPes.reset();
                if (!audioQueue.offer(es)) {
                    audioQueue.poll();
                    audioQueue.offer(es);
                }
            }
            if (pLen >= 9 && d[pOff] == 0x00 && d[pOff + 1] == 0x00 && d[pOff + 2] == 0x01) {
                int hdrLen = d[pOff + 8] & 0xFF;
                int esStart = pOff + 9 + hdrLen;
                if (esStart < pktEnd) {
                    audioPes.write(d, esStart, pktEnd - esStart);
                }
            }
        } else if (audioPes.size() + pLen <= 65536) {
            audioPes.write(d, pOff, pLen);
        } else {
            audioPes.reset();
        }
    }

    private void startAudioThreadIfNeeded() {
        if (audioThread != null || closed) return;
        Thread t = new Thread(this::runAudioLoop, "AMP-wfd-aud");
        t.setDaemon(true);
        audioThread = t;
        t.start();
    }

    private void runAudioLoop() {
        MediaCodec.BufferInfo aInfo = new MediaCodec.BufferInfo();
        byte[] pcmScratch = new byte[16384];
        try {
            while (!closed) {
                byte[] es = audioQueue.poll(100, TimeUnit.MILLISECONDS);
                if (es == null || es.length < 7) continue;
                decodeAdtsPayload(es, aInfo, pcmScratch);
            }
        } catch (InterruptedException ignored) {
        } catch (Throwable t) {
            Log.w(TAG, "Miracast audio thread stopped: " + t.getMessage());
        } finally {
            releaseAudioResources();
        }
    }

    private void decodeAdtsPayload(byte[] es, MediaCodec.BufferInfo aInfo, byte[] pcmScratch) {
        int pos = 0;
        int len = es.length;
        while (pos + 7 <= len && !closed) {
            if ((es[pos] & 0xFF) != 0xFF || (es[pos + 1] & 0xF0) != 0xF0) {
                pos++;
                continue;
            }
            boolean noCrc = (es[pos + 1] & 0x01) != 0;
            int hdrLen = noCrc ? 7 : 9;
            int frameLen = ((es[pos + 3] & 0x03) << 11)
                | ((es[pos + 4] & 0xFF) << 3)
                | ((es[pos + 5] & 0xE0) >>> 5);
            if (frameLen < hdrLen || pos + frameLen > len) {
                break;
            }
            int profile = (es[pos + 2] >>> 6) & 0x03;
            int freqIdx = (es[pos + 2] >>> 2) & 0x0F;
            int chanCfg = ((es[pos + 2] & 0x01) << 2) | ((es[pos + 3] >>> 6) & 0x03);
            int rawLen = frameLen - hdrLen;
            if (rawLen > 0 && freqIdx < ADTS_SAMPLE_RATES.length && chanCfg >= 1 && chanCfg <= 6) {
                int sampleRate = ADTS_SAMPLE_RATES[freqIdx];
                int channels = (chanCfg == 1) ? 1 : 2;
                if (ensureAudioCodec(profile + 1, freqIdx, chanCfg, sampleRate, channels)) {
                    try {
                        int inIdx = audioCodec.dequeueInputBuffer(10_000);
                        if (inIdx >= 0) {
                            ByteBuffer inBuf = audioCodec.getInputBuffer(inIdx);
                            if (inBuf != null && inBuf.capacity() >= rawLen) {
                                inBuf.clear();
                                inBuf.put(es, pos + hdrLen, rawLen);
                                audioCodec.queueInputBuffer(inIdx, 0, rawLen, 0, 0);
                            } else {
                                audioCodec.queueInputBuffer(inIdx, 0, 0, 0, 0);
                            }
                        }
                        drainAudioOutputs(aInfo, pcmScratch);
                    } catch (RuntimeException e) {
                        Log.w(TAG, "Miracast AAC decode error, resetting audio: " + e.getMessage());
                        releaseAudioResources();
                    }
                }
            }
            pos += frameLen;
        }
    }

    private boolean ensureAudioCodec(int aot, int freqIdx, int chanCfg, int sampleRate, int channels) {
        if (closed) return false;
        if (audioCodec != null && audioTrack != null
                && audioSampleRate == sampleRate && audioChannels == channels) {
            return true;
        }
        releaseAudioResources();
        try {
            MediaCodec ac = MediaCodec.createDecoderByType("audio/mp4a-latm");
            MediaFormat af = MediaFormat.createAudioFormat("audio/mp4a-latm", sampleRate, channels);
            af.setInteger(MediaFormat.KEY_IS_ADTS, 0);
            byte csd0 = (byte) ((aot << 3) | (freqIdx >>> 1));
            byte csd1 = (byte) (((freqIdx & 0x01) << 7) | (chanCfg << 3));
            af.setByteBuffer("csd-0", ByteBuffer.wrap(new byte[] { csd0, csd1 }));
            ac.configure(af, null, null, 0);
            ac.start();

            int chMask = (channels == 1) ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
            int minBuf = AudioTrack.getMinBufferSize(sampleRate, chMask, AudioFormat.ENCODING_PCM_16BIT);
            int bufSize = Math.max(minBuf * 2, 16384);
            AudioTrack track = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build())
                .setAudioFormat(new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(chMask)
                    .build())
                .setBufferSizeInBytes(bufSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build();
            track.play();

            audioCodec = ac;
            audioTrack = track;
            audioSampleRate = sampleRate;
            audioChannels = channels;
            Log.i(TAG, "Opened Miracast native AAC audio decoder: " + sampleRate + "Hz, "
                + channels + "ch (aot=" + aot + ", buf=" + bufSize + "B)");
            return true;
        } catch (Exception e) {
            Log.w(TAG, "Could not open Miracast AAC audio decoder: " + e.getMessage());
            releaseAudioResources();
            return false;
        }
    }

    private void drainAudioOutputs(MediaCodec.BufferInfo aInfo, byte[] pcmScratch) {
        for (int i = 0; i < 8; i++) {
            int outIdx = audioCodec.dequeueOutputBuffer(aInfo, 0);
            if (outIdx < 0) break;
            if (aInfo.size > 0 && audioTrack != null) {
                ByteBuffer outBuf = audioCodec.getOutputBuffer(outIdx);
                if (outBuf != null) {
                    outBuf.position(aInfo.offset);
                    outBuf.limit(aInfo.offset + aInfo.size);
                    int remaining = aInfo.size;
                    while (remaining > 0 && !closed) {
                        int chunk = Math.min(remaining, pcmScratch.length);
                        outBuf.get(pcmScratch, 0, chunk);
                        audioTrack.write(pcmScratch, 0, chunk);
                        remaining -= chunk;
                    }
                    audioFramesDecoded++;
                    if (audioFramesDecoded == 1) {
                        Log.i(TAG, "First Miracast native AAC audio PCM frame played!");
                    }
                }
            }
            audioCodec.releaseOutputBuffer(outIdx, false);
        }
    }

    private void releaseAudioResources() {
        if (audioCodec != null) {
            try { audioCodec.stop(); } catch (RuntimeException ignored) { }
            try { audioCodec.release(); } catch (RuntimeException ignored) { }
            audioCodec = null;
        }
        if (audioTrack != null) {
            try { audioTrack.pause(); } catch (RuntimeException ignored) { }
            try { audioTrack.flush(); } catch (RuntimeException ignored) { }
            try { audioTrack.release(); } catch (RuntimeException ignored) { }
            audioTrack = null;
        }
        audioSampleRate = 0;
        audioChannels = 0;
    }

    @Override public void close() {
        closed = true;
        audioQueue.clear();
        Thread at = audioThread;
        if (at != null) {
            at.interrupt();
            audioThread = null;
        }
        synchronized (codecLock) {
            releaseCodecLocked();
        }
        videoPes.reset();
        audioPes.reset();
    }
}
