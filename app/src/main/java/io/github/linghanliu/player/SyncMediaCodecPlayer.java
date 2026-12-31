package io.github.linghanliu.player;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.Build;
import android.os.SystemClock;
import android.view.Surface;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Locale;

/**
 * Hardware MediaCodec video player driven directly by an external nanosecond render clock.
 * Every decoded frame is submitted via MediaCodec.releaseOutputBuffer(index, renderTimestampNs)
 * against a shared Master-Slave anchor (masterStartNs), achieving sub-frame multi-box sync
 * without relying on audio clock or playback speed hacks.
 */
final class SyncMediaCodecPlayer {
    private static final long DROP_LATE_NS = 40_000_000L;       // Drop frame if > 40ms late
    private static final long HARD_SEEK_NS = 500_000_000L;      // Keyframe seek if > 500ms off
    private static final long RELEASE_LEAD_NS = 28_000_000L;    // Submit to SurfaceFlinger ~28ms early
    private static final long SEEK_COOLDOWN_NS = 1_200_000_000L;
    private static final long BARRIER_FALLBACK_MS = 3500L;      // Safety fallback if Master vanishes during PREPARE

    interface ClockProvider {
        /** Returns local System.nanoTime() corresponding to PTS = 0 of the current video, or Long.MIN_VALUE if not anchored yet. */
        long localStartAnchorNs();
        /** Reports latest render drift (expectedPtsMs - actualPtsMs) back to sync telemetry. */
        void reportRenderDriftMs(long driftMs);
        /** True on Master (outputs audio); false on Slave (silent). */
        boolean isMasterRole();
        /** Monotonic barrier sequence for the active prepare/switch operation. */
        long currentBarrierSeq();
        /** Called the instant Frame 0 is decoded and ready to present at the shared GO epoch. */
        void notifyFrame0Ready(long barrierSeq);
    }

    interface Callback {
        void onPrepared(int width, int height, long durationMs, String decoderName);
        default void onRotation(int degrees) { }
        void onFirstFrame();
        void onCompleted();
        void onError(String message);
    }

    private final File file;
    private final Surface surface;
    private volatile boolean looping;
    private final ClockProvider clock;
    private final Callback callback;
    private final long barrierSeq;
    private final boolean enableAudio;
    private volatile float audioVolume = 1.0f;

    private volatile boolean released;
    private volatile boolean paused;
    private volatile long pendingSeekUs = -1L;
    private volatile long audioSeekUs = -1L;
    private volatile long audioSeekSeq = 0L;
    private volatile long currentPosMs;
    private volatile long durationMs;
    private volatile long exactCycleUs;
    private volatile float measuredFps;
    private volatile String decoderName = "MediaCodec";
    private volatile int videoWidth, videoHeight;
    private volatile boolean started;
    private volatile boolean usedRga;
    private final Object stateLock = new Object();
    private Thread worker;
    private Thread audioWorker;
    private volatile AudioTrack activeAudioTrack;
    private final boolean disableCodecAutoRotate;

    SyncMediaCodecPlayer(File file, Surface surface, boolean looping, ClockProvider clock, Callback callback) {
        this(file, surface, looping, false, clock, callback);
    }

    SyncMediaCodecPlayer(File file, Surface surface, boolean looping, boolean disableCodecAutoRotate,
                         ClockProvider clock, Callback callback) {
        this.file = file;
        this.surface = surface;
        this.looping = looping;
        this.disableCodecAutoRotate = disableCodecAutoRotate;
        this.clock = clock;
        this.callback = callback;
        this.barrierSeq = clock != null ? clock.currentBarrierSeq() : 0L;
        this.enableAudio = clock != null && clock.isMasterRole();
    }

    void setVolume(float vol) {
        audioVolume = Math.max(0f, Math.min(1f, vol));
        AudioTrack at = activeAudioTrack;
        if (at != null) {
            try { at.setVolume(audioVolume); } catch (RuntimeException ignored) { }
        }
    }

    void startAsync() {
        worker = new Thread(this::runLoop, "AMP-sync-mc");
        worker.setPriority(Thread.MAX_PRIORITY - 1);
        worker.start();
        if (enableAudio) {
            audioWorker = new Thread(this::runAudioLoop, "AMP-sync-audio");
            audioWorker.start();
        }
    }

    void setLooping(boolean next) {
        looping = next;
    }

    void setPaused(boolean next) {
        synchronized (stateLock) {
            paused = next;
            stateLock.notifyAll();
        }
    }

    void seekTo(long posMs) {
        synchronized (stateLock) {
            long us = Math.max(0L, posMs) * 1000L;
            pendingSeekUs = us;
            audioSeekUs = us;
            audioSeekSeq++;
            stateLock.notifyAll();
        }
    }

    long getCurrentPositionMs() { return currentPosMs; }
    long getDurationMs() { return durationMs; }
    float getOutputFps() { return measuredFps; }
    String getDecoderName() { return decoderName; }
    boolean isStarted() { return started; }
    boolean usedRgaBridge() { return usedRga; }

    void release() {
        released = true;
        synchronized (stateLock) { stateLock.notifyAll(); }
        Thread at = audioWorker;
        if (at != null && at != Thread.currentThread()) {
            at.interrupt();
            try { at.join(400L); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        }
        Thread t = worker;
        if (t != null && t != Thread.currentThread()) {
            t.interrupt();
            try {
                // Wait for MediaCodec.release() to disconnect from Surface before the next player binds it.
                t.join(800L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void runLoop() {
        MediaExtractor extractor = null;
        MediaCodec codec = null;
        RkRga10BitBridge rgaBridge = null;
        try {
            extractor = new MediaExtractor();
            extractor.setDataSource(file.getAbsolutePath());
            int trackIndex = -1;
            MediaFormat format = null;
            String mime = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat f = extractor.getTrackFormat(i);
                String m = f.getString(MediaFormat.KEY_MIME);
                if (m != null && m.startsWith("video/")) {
                    trackIndex = i;
                    format = f;
                    mime = m;
                    break;
                }
            }
            if (trackIndex < 0 || format == null || mime == null) {
                callback.onError("No video track found for sync MediaCodec");
                return;
            }
            extractor.selectTrack(trackIndex);
            videoWidth = format.containsKey(MediaFormat.KEY_WIDTH) ? format.getInteger(MediaFormat.KEY_WIDTH) : 0;
            videoHeight = format.containsKey(MediaFormat.KEY_HEIGHT) ? format.getInteger(MediaFormat.KEY_HEIGHT) : 0;
            long fmtDurationUs = format.containsKey(MediaFormat.KEY_DURATION) ? format.getLong(MediaFormat.KEY_DURATION) : 0L;
            durationMs = fmtDurationUs / 1000L;
            long frameIntervalUs = 33_333L;
            if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                try {
                    float fps = format.getFloat(MediaFormat.KEY_FRAME_RATE);
                    if (fps > 1f && fps <= 120f) frameIntervalUs = Math.round(1_000_000.0 / fps);
                } catch (ClassCastException ignored) {
                    int fps = format.getInteger(MediaFormat.KEY_FRAME_RATE);
                    if (fps > 1 && fps <= 120) frameIntervalUs = Math.round(1_000_000.0 / fps);
                }
            }
            exactCycleUs = fmtDurationUs;

            boolean isHevc10Bit = false;
            if ("video/hevc".equalsIgnoreCase(mime)) {
                int profile = format.containsKey(MediaFormat.KEY_PROFILE) ? format.getInteger(MediaFormat.KEY_PROFILE) : 0;
                // HEVC RExt 4:4:4 (profile=4) is unsupported by RK3528 hardware; fall back cleanly to IJK SW.
                if (profile == 4) {
                    callback.onError("HEVC 4:4:4 unsupported by HW MediaCodec");
                    return;
                }
                int transfer = format.containsKey(MediaFormat.KEY_COLOR_TRANSFER) ? format.getInteger(MediaFormat.KEY_COLOR_TRANSFER) : 0;
                isHevc10Bit = profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
                        || profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10
                        || profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus
                        || transfer == MediaFormat.COLOR_TRANSFER_HLG
                        || transfer == MediaFormat.COLOR_TRANSFER_ST2084;
            }
            int rotDeg = format.containsKey(MediaFormat.KEY_ROTATION) ? format.getInteger(MediaFormat.KEY_ROTATION) : 0;
            if (rotDeg != 0) {
                callback.onRotation(rotDeg);
                if (disableCodecAutoRotate) {
                    format.setInteger(MediaFormat.KEY_ROTATION, 0);
                }
            }
            Surface decodeTarget = surface;
            if (isHevc10Bit && RkRga10BitBridge.isAvailable()) {
                rgaBridge = new RkRga10BitBridge(surface);
                usedRga = true;
                decodeTarget = rgaBridge.getInputSurface();
            }

            String hwName = selectHardwareDecoder(mime);
            codec = hwName != null ? MediaCodec.createByCodecName(hwName) : MediaCodec.createDecoderByType(mime);
            decoderName = codec.getName();
            codec.configure(format, decodeTarget, null, 0);
            codec.start();
            started = true;
            callback.onPrepared(videoWidth, videoHeight, durationMs, "MediaCodec");

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false;
            boolean firstFrameSent = false;
            boolean frame0ReadyNotified = false;
            long lastSeekNs = 0L;
            long fpsWindowStartNs = System.nanoTime();
            int fpsFrames = 0;
            long loopBaseOffsetUs = 0L;
            long loopWrapCount = 0L;
            long maxSamplePtsUs = 0L;
            long prevRawPtsUs = -1L;

            while (!released) {
                // Handle pause cleanly
                if (paused) {
                    synchronized (stateLock) {
                        while (paused && !released && pendingSeekUs < 0) {
                            try { stateLock.wait(50L); } catch (InterruptedException e) { break; }
                        }
                    }
                    if (released) break;
                }

                // Handle explicit seek
                long reqSeekUs;
                synchronized (stateLock) {
                    reqSeekUs = pendingSeekUs;
                    pendingSeekUs = -1L;
                }
                if (reqSeekUs >= 0) {
                    extractor.seekTo(reqSeekUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                    codec.flush();
                    inputDone = false;
                    loopBaseOffsetUs = 0L;
                    lastSeekNs = System.nanoTime();
                    currentPosMs = reqSeekUs / 1000L;
                }

                // Feed compressed input buffer
                if (!inputDone) {
                    int inIdx = codec.dequeueInputBuffer(5000L);
                    if (inIdx >= 0) {
                        ByteBuffer inBuf = codec.getInputBuffer(inIdx);
                        int sampleSize = inBuf != null ? extractor.readSampleData(inBuf, 0) : -1;
                        if (sampleSize < 0) {
                            if (looping && (exactCycleUs > 0 || maxSamplePtsUs > 0)) {
                                long wrapStartNs = System.nanoTime();
                                long cycle = Math.max(exactCycleUs, maxSamplePtsUs + frameIntervalUs);
                                exactCycleUs = cycle;
                                extractor.seekTo(0L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                                loopBaseOffsetUs += cycle;
                                loopWrapCount++;
                                prevRawPtsUs = -1L;
                                int wrappedSize = inBuf != null ? extractor.readSampleData(inBuf, 0) : -1;
                                if (wrappedSize > 0) {
                                    long rawPts = Math.max(0L, extractor.getSampleTime());
                                    int flags = extractor.getSampleFlags();
                                    codec.queueInputBuffer(inIdx, 0, wrappedSize, rawPts + loopBaseOffsetUs, flags);
                                    extractor.advance();
                                    double wrapMs = (System.nanoTime() - wrapStartNs) / 1_000_000.0;
                                    android.util.Log.i("SyncMediaCodec", String.format(Locale.US,
                                            "SEAMLESS LOOP wrap #%d (zero-flush, extractorSeek=%.2fms, cycle=%.1fms)",
                                            loopWrapCount, wrapMs, cycle / 1000.0));
                                } else {
                                    codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                    inputDone = true;
                                }
                            } else {
                                codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                inputDone = true;
                            }
                        } else {
                            long rawPts = Math.max(0L, extractor.getSampleTime());
                            if (rawPts > maxSamplePtsUs) maxSamplePtsUs = rawPts;
                            if (prevRawPtsUs >= 0 && rawPts > prevRawPtsUs) {
                                long delta = rawPts - prevRawPtsUs;
                                if (delta >= 8_000L && delta <= 100_000L) frameIntervalUs = delta;
                            }
                            prevRawPtsUs = rawPts;
                            long ptsUs = rawPts + loopBaseOffsetUs;
                            int flags = extractor.getSampleFlags();
                            codec.queueInputBuffer(inIdx, 0, sampleSize, ptsUs, flags);
                            extractor.advance();
                        }
                    }
                }

                // Drain decoded output buffer and schedule against exact render clock
                int outIdx = codec.dequeueOutputBuffer(info, 5000L);
                if (outIdx >= 0) {
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        codec.releaseOutputBuffer(outIdx, false);
                        if (!released) callback.onCompleted();
                        break;
                    }
                    long framePtsUs = info.presentationTimeUs;
                    long cycleUs = exactCycleUs > 0 ? exactCycleUs : durationMs * 1000L;
                    long posMs = cycleUs > 0 && looping ? (framePtsUs % cycleUs) / 1000L : framePtsUs / 1000L;
                    currentPosMs = Math.max(0L, posMs);

                    if (!frame0ReadyNotified) {
                        frame0ReadyNotified = true;
                        clock.notifyFrame0Ready(barrierSeq);
                    }

                    // 2-Phase Frame-0 Barrier: hold Frame 0 cleanly until Master broadcasts shared GO epoch.
                    long anchorNs = clock.localStartAnchorNs();
                    if (anchorNs == Long.MIN_VALUE) {
                        long waitStartMs = SystemClock.uptimeMillis();
                        while (anchorNs == Long.MIN_VALUE && !released && !paused && pendingSeekUs < 0
                                && (SystemClock.uptimeMillis() - waitStartMs) < BARRIER_FALLBACK_MS) {
                            SystemClock.sleep(2L);
                            anchorNs = clock.localStartAnchorNs();
                        }
                        if (released) {
                            codec.releaseOutputBuffer(outIdx, false);
                            break;
                        }
                    }

                    if (anchorNs == Long.MIN_VALUE) {
                        // Safety fallback if Master vanished: render immediately so screen does not stay black
                        codec.releaseOutputBuffer(outIdx, true);
                        fpsFrames++;
                        if (!firstFrameSent) {
                            firstFrameSent = true;
                            callback.onFirstFrame();
                        }
                        SystemClock.sleep(16L);
                    } else {
                        long targetRenderNs = anchorNs + framePtsUs * 1000L;
                        long nowNs = System.nanoTime();
                        long aheadNs = targetRenderNs - nowNs; // >0 early, <0 late

                        // If severely off (>500ms behind OR ahead, e.g. Master restarted or sought backward),
                        // keyframe-seek directly to expectedUs (preserving normal <=1.5s Frame-0 pre-roll).
                        boolean isInitialPreRoll = framePtsUs < 100_000L && aheadNs > 0L && aheadNs <= 1_500_000_000L;
                        if (!isInitialPreRoll && Math.abs(aheadNs) > HARD_SEEK_NS && nowNs - lastSeekNs > SEEK_COOLDOWN_NS) {
                            codec.releaseOutputBuffer(outIdx, false);
                            long expectedUs = Math.max(0L, (nowNs - anchorNs) / 1000L);
                            if (aheadNs < 0L) expectedUs += 120_000L; // small forward lead when catching up
                            if (cycleUs > 0 && looping) {
                                loopBaseOffsetUs = (expectedUs / cycleUs) * cycleUs;
                                extractor.seekTo(expectedUs % cycleUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                            } else if (durationMs > 0 && expectedUs >= durationMs * 1000L - 150_000L) {
                                // Master anchor is already past this clip's duration; hold cleanly instead of looping EOF.
                                clock.reportRenderDriftMs((-aheadNs) / 1_000_000L);
                                SystemClock.sleep(100L);
                                continue;
                            } else {
                                loopBaseOffsetUs = 0L;
                                extractor.seekTo(expectedUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                            }
                            codec.flush();
                            inputDone = false;
                            lastSeekNs = nowNs;
                            clock.reportRenderDriftMs((-aheadNs) / 1_000_000L);
                            continue;
                        }

                        // Wait until within hardware SurfaceFlinger presentation window (~28ms lead).
                        // If Master restarts or seeks while we are waiting (aheadNs suddenly jumps > HARD_SEEK_NS),
                        // abort the wait immediately so we re-seek instead of freezing until old loopBaseOffsetUs!
                        boolean anchorJumped = false;
                        while (aheadNs > RELEASE_LEAD_NS && !released && !paused && pendingSeekUs < 0) {
                            boolean preRoll = framePtsUs < 100_000L && aheadNs <= 1_500_000_000L;
                            if (!preRoll && aheadNs > HARD_SEEK_NS) {
                                anchorJumped = true;
                                break;
                            }
                            long sleepMs = (aheadNs - RELEASE_LEAD_NS) / 1_000_000L;
                            if (sleepMs > 2L) {
                                try { Thread.sleep(Math.min(sleepMs, 20L)); }
                                catch (InterruptedException e) { break; }
                            } else {
                                SystemClock.sleep(1L);
                            }
                            anchorNs = clock.localStartAnchorNs();
                            if (anchorNs == Long.MIN_VALUE) break;
                            targetRenderNs = anchorNs + framePtsUs * 1000L;
                            nowNs = System.nanoTime();
                            aheadNs = targetRenderNs - nowNs;
                        }

                        if (released) {
                            codec.releaseOutputBuffer(outIdx, false);
                            break;
                        }

                        if (anchorJumped) {
                            codec.releaseOutputBuffer(outIdx, false);
                            long expectedUs = Math.max(0L, (nowNs - anchorNs) / 1000L);
                            if (cycleUs > 0 && looping) {
                                loopBaseOffsetUs = (expectedUs / cycleUs) * cycleUs;
                                extractor.seekTo(expectedUs % cycleUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                            } else {
                                loopBaseOffsetUs = 0L;
                                extractor.seekTo(expectedUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                            }
                            codec.flush();
                            inputDone = false;
                            lastSeekNs = nowNs;
                            clock.reportRenderDriftMs((-aheadNs) / 1_000_000L);
                            continue;
                        }

                        // Submit with exact nanosecond presentation timestamp to SurfaceFlinger!
                        // Ideal submission time is (targetRenderNs - RELEASE_LEAD_NS).
                        // Signed error vs ideal schedule shows real-time ms jitter; > +28ms means frame missed VSync.
                        long submitErrMs = Math.round((System.nanoTime() - (targetRenderNs - RELEASE_LEAD_NS)) / 1_000_000.0);
                        clock.reportRenderDriftMs(submitErrMs);

                        if (-aheadNs > DROP_LATE_NS && firstFrameSent) {
                            // Drop late frame so decoder catches up cleanly without black flash
                            codec.releaseOutputBuffer(outIdx, false);
                        } else {
                            // Submit with exact nanosecond presentation timestamp to SurfaceFlinger!
                            codec.releaseOutputBuffer(outIdx, targetRenderNs);
                            fpsFrames++;
                            if (!firstFrameSent) {
                                firstFrameSent = true;
                                callback.onFirstFrame();
                            }
                        }
                    }

                    long nowFpsNs = System.nanoTime();
                    long elapsedFpsNs = nowFpsNs - fpsWindowStartNs;
                    if (elapsedFpsNs >= 500_000_000L) {
                        measuredFps = (float) (fpsFrames * 1_000_000_000.0 / elapsedFpsNs);
                        fpsFrames = 0;
                        fpsWindowStartNs = nowFpsNs;
                    }
                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat outFmt = codec.getOutputFormat();
                    if (outFmt.containsKey(MediaFormat.KEY_WIDTH)) videoWidth = outFmt.getInteger(MediaFormat.KEY_WIDTH);
                    if (outFmt.containsKey(MediaFormat.KEY_HEIGHT)) videoHeight = outFmt.getInteger(MediaFormat.KEY_HEIGHT);
                }
            }
        } catch (IOException | RuntimeException e) {
            if (!released) {
                android.util.Log.w("SyncMediaCodec", "Sync playback failed: " + e.getMessage(), e);
                callback.onError("Sync MediaCodec error: " + e.getMessage());
            }
        } finally {
            if (codec != null) {
                try { codec.stop(); } catch (RuntimeException ignored) { }
                try { codec.release(); } catch (RuntimeException ignored) { }
            }
            if (rgaBridge != null) {
                try { rgaBridge.close(); } catch (RuntimeException ignored) { }
            }
            if (extractor != null) {
                try { extractor.release(); } catch (RuntimeException ignored) { }
            }
        }
    }

    /** Master-only synced audio decoder/output (Slaves stay silent to avoid echo & clock drag). */
    private void runAudioLoop() {
        MediaExtractor extractor = null;
        MediaCodec codec = null;
        AudioTrack track = null;
        try {
            extractor = new MediaExtractor();
            extractor.setDataSource(file.getAbsolutePath());
            int audioIdx = -1;
            MediaFormat format = null;
            String mime = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat f = extractor.getTrackFormat(i);
                String m = f.getString(MediaFormat.KEY_MIME);
                if (m != null && m.startsWith("audio/")) {
                    audioIdx = i;
                    format = f;
                    mime = m;
                    break;
                }
            }
            if (audioIdx < 0 || format == null || mime == null) return;
            extractor.selectTrack(audioIdx);
            int sampleRate = format.containsKey(MediaFormat.KEY_SAMPLE_RATE) ? format.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 48000;
            int channels = format.containsKey(MediaFormat.KEY_CHANNEL_COUNT) ? format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 2;
            int chMask = channels == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
            int minBuf = Math.max(8192, AudioTrack.getMinBufferSize(sampleRate, chMask, AudioFormat.ENCODING_PCM_16BIT) * 2);

            codec = MediaCodec.createDecoderByType(mime);
            codec.configure(format, null, null, 0);
            codec.start();

            track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(chMask)
                            .build())
                    .setBufferSizeInBytes(minBuf)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();
            track.setVolume(audioVolume);
            activeAudioTrack = track;

            // Wait for shared GO epoch before starting audio output
            while (!released) {
                long anc = clock.localStartAnchorNs();
                if (anc != Long.MIN_VALUE) {
                    long waitMs = (anc - System.nanoTime()) / 1_000_000L;
                    if (waitMs <= 8L) break;
                    SystemClock.sleep(Math.min(waitMs, 20L));
                } else {
                    SystemClock.sleep(5L);
                }
            }
            if (released) return;
            track.play();

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false;
            long loopBaseUs = 0L;
            long seenAudioSeekSeq = audioSeekSeq;
            byte[] pcm = new byte[16384];
            while (!released) {
                if (audioSeekSeq != seenAudioSeekSeq) {
                    long targetUs;
                    synchronized (stateLock) {
                        seenAudioSeekSeq = audioSeekSeq;
                        targetUs = audioSeekUs;
                    }
                    if (targetUs >= 0) {
                        extractor.seekTo(targetUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                        codec.flush();
                        try { track.flush(); } catch (RuntimeException ignored) { }
                        loopBaseUs = 0L;
                        inputDone = false;
                    }
                }
                if (paused) {
                    try { track.pause(); } catch (RuntimeException ignored) { }
                    synchronized (stateLock) {
                        while (paused && !released) {
                            try { stateLock.wait(50L); } catch (InterruptedException e) { break; }
                        }
                    }
                    if (released) break;
                    try { track.play(); } catch (RuntimeException ignored) { }
                }
                if (!inputDone) {
                    int inIdx = codec.dequeueInputBuffer(5000L);
                    if (inIdx >= 0) {
                        ByteBuffer inBuf = codec.getInputBuffer(inIdx);
                        int sz = inBuf != null ? extractor.readSampleData(inBuf, 0) : -1;
                        if (sz < 0) {
                            if (looping && exactCycleUs > 0) {
                                extractor.seekTo(0L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                                loopBaseUs += exactCycleUs;
                                int wsz = inBuf != null ? extractor.readSampleData(inBuf, 0) : -1;
                                if (wsz > 0) {
                                    codec.queueInputBuffer(inIdx, 0, wsz, Math.max(0L, extractor.getSampleTime()) + loopBaseUs, extractor.getSampleFlags());
                                    extractor.advance();
                                } else {
                                    codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                    inputDone = true;
                                }
                            } else {
                                codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                inputDone = true;
                            }
                        } else {
                            codec.queueInputBuffer(inIdx, 0, sz, Math.max(0L, extractor.getSampleTime()) + loopBaseUs, extractor.getSampleFlags());
                            extractor.advance();
                        }
                    }
                }
                int outIdx = codec.dequeueOutputBuffer(info, 5000L);
                if (outIdx >= 0) {
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        codec.releaseOutputBuffer(outIdx, false);
                        break;
                    }
                    long anc = clock.localStartAnchorNs();
                    if (anc != Long.MIN_VALUE) {
                        long targetNs = anc + info.presentationTimeUs * 1000L;
                        long aheadMs = (targetNs - System.nanoTime()) / 1_000_000L;
                        if (aheadMs > 25L && aheadMs < 1500L) {
                            SystemClock.sleep(Math.min(aheadMs - 10L, 40L));
                        } else if (aheadMs < -120L) {
                            // Drop stale audio packet to stay aligned with video
                            codec.releaseOutputBuffer(outIdx, false);
                            continue;
                        }
                    }
                    ByteBuffer outBuf = codec.getOutputBuffer(outIdx);
                    if (outBuf != null && info.size > 0) {
                        if (pcm.length < info.size) pcm = new byte[info.size];
                        outBuf.position(info.offset);
                        outBuf.get(pcm, 0, info.size);
                        track.write(pcm, 0, info.size);
                    }
                    codec.releaseOutputBuffer(outIdx, false);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            activeAudioTrack = null;
            if (track != null) {
                try { track.stop(); } catch (RuntimeException ignored) { }
                try { track.release(); } catch (RuntimeException ignored) { }
            }
            if (codec != null) {
                try { codec.stop(); } catch (RuntimeException ignored) { }
                try { codec.release(); } catch (RuntimeException ignored) { }
            }
            if (extractor != null) {
                try { extractor.release(); } catch (RuntimeException ignored) { }
            }
        }
    }

    private static String selectHardwareDecoder(String mime) {
        try {
            for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
                if (info.isEncoder()) continue;
                String name = info.getName().toLowerCase(Locale.ROOT);
                boolean hw = Build.VERSION.SDK_INT >= 29 ? info.isHardwareAccelerated()
                        : !(name.startsWith("omx.google.") || name.startsWith("c2.android.") || name.startsWith("c2.google."));
                if (!hw) continue;
                for (String type : info.getSupportedTypes()) {
                    if (mime.equalsIgnoreCase(type)) return info.getName();
                }
            }
        } catch (RuntimeException ignored) { }
        return null;
    }
}
