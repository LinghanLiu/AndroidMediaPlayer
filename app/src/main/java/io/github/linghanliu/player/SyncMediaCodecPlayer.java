package io.github.linghanliu.player;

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

    interface ClockProvider {
        /** Returns local System.nanoTime() corresponding to PTS = 0 of the current video, or Long.MIN_VALUE if not anchored yet. */
        long localStartAnchorNs();
        /** Reports latest render drift (expectedPtsMs - actualPtsMs) back to sync telemetry. */
        void reportRenderDriftMs(long driftMs);
    }

    interface Callback {
        void onPrepared(int width, int height, long durationMs, String decoderName);
        void onFirstFrame();
        void onCompleted();
        void onError(String message);
    }

    private final File file;
    private final Surface surface;
    private volatile boolean looping;
    private final ClockProvider clock;
    private final Callback callback;

    private volatile boolean released;
    private volatile boolean paused;
    private volatile long pendingSeekUs = -1L;
    private volatile long currentPosMs;
    private volatile long durationMs;
    private volatile float measuredFps;
    private volatile String decoderName = "MediaCodec";
    private volatile int videoWidth, videoHeight;
    private volatile boolean started;
    private final Object stateLock = new Object();
    private Thread worker;

    SyncMediaCodecPlayer(File file, Surface surface, boolean looping, ClockProvider clock, Callback callback) {
        this.file = file;
        this.surface = surface;
        this.looping = looping;
        this.clock = clock;
        this.callback = callback;
    }

    void startAsync() {
        worker = new Thread(this::runLoop, "AMP-sync-mc");
        worker.setPriority(Thread.MAX_PRIORITY - 1);
        worker.start();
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
            pendingSeekUs = Math.max(0L, posMs) * 1000L;
            stateLock.notifyAll();
        }
    }

    long getCurrentPositionMs() { return currentPosMs; }
    long getDurationMs() { return durationMs; }
    float getOutputFps() { return measuredFps; }
    String getDecoderName() { return decoderName; }
    boolean isStarted() { return started; }

    void release() {
        released = true;
        synchronized (stateLock) { stateLock.notifyAll(); }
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
            durationMs = format.containsKey(MediaFormat.KEY_DURATION) ? format.getLong(MediaFormat.KEY_DURATION) / 1000L : 0L;

            String hwName = selectHardwareDecoder(mime);
            codec = hwName != null ? MediaCodec.createByCodecName(hwName) : MediaCodec.createDecoderByType(mime);
            decoderName = codec.getName();
            codec.configure(format, surface, null, 0);
            codec.start();
            started = true;
            callback.onPrepared(videoWidth, videoHeight, durationMs, "MediaCodec");

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false;
            boolean firstFrameSent = false;
            long lastSeekNs = 0L;
            long fpsWindowStartNs = System.nanoTime();
            int fpsFrames = 0;
            long loopBaseOffsetUs = 0L;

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
                            if (looping && durationMs > 0) {
                                extractor.seekTo(0L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                                loopBaseOffsetUs += durationMs * 1000L;
                                codec.queueInputBuffer(inIdx, 0, 0, 0, 0);
                            } else {
                                codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                inputDone = true;
                            }
                        } else {
                            long ptsUs = extractor.getSampleTime() + loopBaseOffsetUs;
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
                    long posMs = durationMs > 0 && looping ? (framePtsUs / 1000L) % durationMs : framePtsUs / 1000L;
                    currentPosMs = Math.max(0L, posMs);

                    long anchorNs = clock.localStartAnchorNs();
                    if (anchorNs == Long.MIN_VALUE) {
                        // Fallback if anchor temporarily unavailable: render immediately and notify first frame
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
                            if (durationMs > 0 && looping) {
                                long cycleUs = durationMs * 1000L;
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
                            if (durationMs > 0 && looping) {
                                long cycleUs = durationMs * 1000L;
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
