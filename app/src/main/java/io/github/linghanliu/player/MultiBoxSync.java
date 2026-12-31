package io.github.linghanliu.player;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * LAN UDP Master-Slave nanosecond clock synchronization and direct render-clock anchor provider.
 * Uses 4-timestamp System.nanoTime() NTP filtering so SyncMediaCodecPlayer submits every frame
 * directly to SurfaceFlinger at the shared hardware VSync presentation timestamp.
 */
final class MultiBoxSync implements AutoCloseable, SyncMediaCodecPlayer.ClockProvider {
    static final int SYNC_PORT = 45678;
    private static final long HEARTBEAT_MS = 200L;
    private static final long PING_MS = 500L;
    private static final long PEER_TTL_MS = 5000L;
    private static final long PRE_ROLL_NS = 800_000_000L;
    private static final long GO_LEAD_NS = 180_000_000L;       // 180ms future VSync epoch once all boxes are Frame-0 READY
    private static final long BARRIER_TIMEOUT_MS = 1200L;      // Max wait for slow/offline slave before releasing GO
    private static final long SLAVE_READY_RETRY_MS = 60L;      // Retry READY UDP packet until GO anchor arrives

    interface Host {
        PlaybackController.Snapshot snapshot();
        int currentPlaylistIndex();
        boolean syncPlayIndex(int index);
        void syncPause();
        void syncResume();
        void syncStop();
        void syncSeek(long positionMs);
        void syncBlank(boolean blank);
        void onSyncRoleChanged(boolean syncActive);
    }

    static final class Config {
        final String role; // "standalone", "master", "slave"
        final int groupId; // 1..99
        final String masterHost;
        Config(String role, int groupId, String masterHost) {
            this.role = ("master".equals(role) || "slave".equals(role)) ? role : "standalone";
            this.groupId = Math.max(1, Math.min(99, groupId));
            this.masterHost = masterHost == null ? "" : masterHost.trim();
        }
    }

    static final class PeerInfo {
        final String id, ip, phase;
        final int index;
        final long driftMs, ageMs;
        PeerInfo(String id, String ip, String phase, int index, long driftMs, long ageMs) {
            this.id = id; this.ip = ip; this.phase = phase; this.index = index;
            this.driftMs = driftMs; this.ageMs = ageMs;
        }
    }

    static final class Status {
        final String role, masterHost, masterIp;
        final int groupId;
        final boolean clockSynced;
        final long rttMs, driftMs;
        final float speed;
        final List<PeerInfo> peers;
        Status(String role, int groupId, String masterHost, String masterIp,
               boolean clockSynced, long rttMs, long driftMs, float speed, List<PeerInfo> peers) {
            this.role = role; this.groupId = groupId; this.masterHost = masterHost;
            this.masterIp = masterIp; this.clockSynced = clockSynced; this.rttMs = rttMs;
            this.driftMs = driftMs; this.speed = speed; this.peers = peers;
        }
    }

    private static final class ClockSample {
        final long rttNs, offsetNs;
        ClockSample(long rttNs, long offsetNs) { this.rttNs = rttNs; this.offsetNs = offsetNs; }
    }

    private static final class SlaveRecord {
        final String id;
        String ip, phase;
        int index;
        long driftMs, lastSeenMs;
        SlaveRecord(String id) { this.id = id; }
    }

    private final File configFile;
    private final Host host;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final String nodeId = UUID.randomUUID().toString().substring(0, 8);
    private final Gson gson = new Gson();
    private final Object lock = new Object();
    private final ExecutorService txIo = Executors.newSingleThreadExecutor();
    private final List<ClockSample> samples = new ArrayList<>();
    private final Map<String, SlaveRecord> slaves = new LinkedHashMap<>();

    private volatile Config config;
    private volatile boolean closed;
    private DatagramSocket socket;
    private Thread rxThread;
    private long txSeq;
    private String masterIp = "";
    private long masterLastSeenMs;
    private volatile boolean clockSynced;
    private volatile long clockOffsetNs; // masterNanoTime ~= localNanoTime + clockOffsetNs
    private volatile long bestRttNs;
    private volatile long lastDriftMs;
    private volatile long masterStartAnchorNs = Long.MIN_VALUE; // in Master's System.nanoTime() domain
    private volatile long activeBarrierSeq = 0L;
    private volatile int activeBarrierIdx = -1;
    private boolean masterLocalReady = false;
    private final java.util.Set<String> barrierReadySlaves = new java.util.HashSet<>();
    private long slaveReadySeq = -1L;
    private long lastSlaveAppliedBarrierSeq = -1L;
    private long lastIndexSwitchAtMs;
    private int pendingTargetIndex = -1;
    private long lastCompletedAnchorNs = Long.MIN_VALUE;

    private final Runnable barrierTimeoutTask = () -> {
        synchronized (lock) {
            if (closed || !"master".equals(config.role)) return;
            if (masterStartAnchorNs != Long.MIN_VALUE) return;
            android.util.Log.i("MultiBoxSync", "Barrier seq=" + activeBarrierSeq
                    + " timeout (" + barrierReadySlaves.size() + "/" + activeSlaveCountLocked() + " slaves ready); releasing GO");
            releaseMasterBarrierLocked();
        }
    };

    private final Runnable slaveReadyRetryTask = new Runnable() {
        @Override public void run() {
            if (closed || !"slave".equals(config.role)) return;
            long seq;
            int idx;
            boolean needRetry;
            synchronized (lock) {
                seq = slaveReadySeq;
                idx = activeBarrierIdx;
                needRetry = seq > 0 && seq == activeBarrierSeq && masterStartAnchorNs == Long.MIN_VALUE;
            }
            if (!needRetry) return;
            sendSlaveReady(seq, idx);
            main.postDelayed(this, SLAVE_READY_RETRY_MS);
        }
    };

    private final Runnable masterTick = new Runnable() {
        @Override public void run() {
            if (closed || !"master".equals(config.role)) return;
            sendMasterHeartbeat();
            main.postDelayed(this, HEARTBEAT_MS);
        }
    };

    private final Runnable slavePingTick = new Runnable() {
        @Override public void run() {
            if (closed || !"slave".equals(config.role)) return;
            sendSlavePing();
            main.postDelayed(this, PING_MS);
        }
    };

    MultiBoxSync(Context context, Host host) {
        this.configFile = new File(context.getApplicationContext().getFilesDir(), "amp-sync-config.json");
        this.host = host;
        this.config = loadConfig();
        applyRoleLocked();
    }

    boolean isSyncActive() {
        return !"standalone".equals(config.role);
    }

    boolean isSlave() {
        return "slave".equals(config.role);
    }

    @Override public boolean isMasterRole() {
        return "master".equals(config.role);
    }

    @Override public long currentBarrierSeq() {
        return activeBarrierSeq;
    }

    /**
     * Master 2-phase Frame-0 barrier: holds Master & Slaves at Frame 0 (anc = MIN_VALUE) until
     * all active boxes decode Frame 0 and report READY, then broadcasts a shared future GO epoch.
     */
    void beginMasterBarrier(int playlistIndex) {
        if (!"master".equals(config.role)) return;
        synchronized (lock) {
            main.removeCallbacks(barrierTimeoutTask);
            activeBarrierSeq++;
            activeBarrierIdx = playlistIndex;
            masterLocalReady = false;
            barrierReadySlaves.clear();
            masterStartAnchorNs = Long.MIN_VALUE;
        }
        android.util.Log.i("MultiBoxSync", "Master PREPARE barrier seq=" + activeBarrierSeq + " idx=" + playlistIndex);
        sendMasterHeartbeat();
        main.postDelayed(this::sendMasterHeartbeat, 20L);
        main.postDelayed(barrierTimeoutTask, BARRIER_TIMEOUT_MS);
    }

    /** Called by Master when resuming or seeking an already-open item. */
    void anchorMasterAtPosition(long positionMs, boolean preRoll) {
        if (!"master".equals(config.role)) return;
        synchronized (lock) {
            main.removeCallbacks(barrierTimeoutTask);
            long nowNs = System.nanoTime();
            masterStartAnchorNs = preRoll
                    ? nowNs + PRE_ROLL_NS - positionMs * 1_000_000L
                    : nowNs - positionMs * 1_000_000L;
        }
        notifyMasterStateChanged();
    }

    @Override public void notifyFrame0Ready(long barrierSeq) {
        String role = config.role;
        if ("master".equals(role)) {
            synchronized (lock) {
                if (barrierSeq != activeBarrierSeq || masterStartAnchorNs != Long.MIN_VALUE) return;
                masterLocalReady = true;
                tryReleaseMasterBarrierLocked();
            }
        } else if ("slave".equals(role)) {
            int idx;
            synchronized (lock) {
                if (barrierSeq <= 0 || barrierSeq != activeBarrierSeq || masterStartAnchorNs != Long.MIN_VALUE) return;
                slaveReadySeq = barrierSeq;
                idx = activeBarrierIdx;
            }
            sendSlaveReady(barrierSeq, idx);
            main.removeCallbacks(slaveReadyRetryTask);
            main.postDelayed(slaveReadyRetryTask, SLAVE_READY_RETRY_MS);
        }
    }

    private int activeSlaveCountLocked() {
        long now = SystemClock.elapsedRealtime();
        int count = 0;
        for (Iterator<SlaveRecord> it = slaves.values().iterator(); it.hasNext(); ) {
            SlaveRecord r = it.next();
            if (now - r.lastSeenMs > PEER_TTL_MS) { it.remove(); continue; }
            count++;
        }
        return count;
    }

    private void tryReleaseMasterBarrierLocked() {
        if (!masterLocalReady || masterStartAnchorNs != Long.MIN_VALUE) return;
        long now = SystemClock.elapsedRealtime();
        for (Iterator<SlaveRecord> it = slaves.values().iterator(); it.hasNext(); ) {
            SlaveRecord r = it.next();
            if (now - r.lastSeenMs > PEER_TTL_MS) { it.remove(); continue; }
            if (!barrierReadySlaves.contains(r.id)) return;
        }
        android.util.Log.i("MultiBoxSync", "Barrier seq=" + activeBarrierSeq
                + " ALL READY (" + barrierReadySlaves.size() + " slaves); releasing GO in " + (GO_LEAD_NS / 1_000_000L) + "ms");
        releaseMasterBarrierLocked();
    }

    private void releaseMasterBarrierLocked() {
        main.removeCallbacks(barrierTimeoutTask);
        masterStartAnchorNs = System.nanoTime() + GO_LEAD_NS;
        main.post(this::sendMasterHeartbeat);
        main.postDelayed(this::sendMasterHeartbeat, 15L);
        main.postDelayed(this::sendMasterHeartbeat, 35L);
    }

    @Override public long localStartAnchorNs() {
        String role = config.role;
        long anchor = masterStartAnchorNs;
        if (anchor == Long.MIN_VALUE) return Long.MIN_VALUE;
        if ("master".equals(role)) return anchor;
        if ("slave".equals(role) && clockSynced) return anchor - clockOffsetNs;
        return Long.MIN_VALUE;
    }

    @Override public void reportRenderDriftMs(long driftMs) {
        lastDriftMs = driftMs;
    }

    Status status() {
        synchronized (lock) {
            long now = SystemClock.elapsedRealtime();
            List<PeerInfo> peerList = new ArrayList<>();
            if ("master".equals(config.role)) {
                for (Iterator<SlaveRecord> it = slaves.values().iterator(); it.hasNext(); ) {
                    SlaveRecord r = it.next();
                    long age = now - r.lastSeenMs;
                    if (age > PEER_TTL_MS) { it.remove(); continue; }
                    peerList.add(new PeerInfo(r.id, r.ip, r.phase, r.index, r.driftMs, age));
                }
            }
            boolean masterFresh = "slave".equals(config.role) && !masterIp.isEmpty() && (now - masterLastSeenMs) <= PEER_TTL_MS;
            return new Status(
                config.role,
                config.groupId,
                config.masterHost,
                masterFresh ? masterIp : "",
                masterFresh && clockSynced,
                masterFresh && clockSynced ? Math.round(bestRttNs / 1_000_000.0) : 0L,
                masterFresh ? lastDriftMs : 0L,
                1.0f,
                Collections.unmodifiableList(peerList)
            );
        }
    }

    Status updateConfig(String role, int groupId, String masterHost) throws IOException {
        Config next = new Config(role, groupId, masterHost);
        saveConfig(next);
        synchronized (lock) {
            config = next;
            applyRoleLocked();
        }
        return status();
    }

    void notifyMasterStateChanged() {
        if (closed || !"master".equals(config.role)) return;
        main.post(this::sendMasterHeartbeat);
    }

    private void applyRoleLocked() {
        main.removeCallbacks(masterTick);
        main.removeCallbacks(slavePingTick);
        main.removeCallbacks(barrierTimeoutTask);
        main.removeCallbacks(slaveReadyRetryTask);
        samples.clear();
        slaves.clear();
        barrierReadySlaves.clear();
        masterLocalReady = false;
        activeBarrierSeq = 0L;
        activeBarrierIdx = -1;
        slaveReadySeq = -1L;
        lastSlaveAppliedBarrierSeq = -1L;
        masterIp = "";
        clockSynced = false;
        clockOffsetNs = 0L;
        bestRttNs = 0L;
        lastDriftMs = 0L;
        masterStartAnchorNs = Long.MIN_VALUE;
        pendingTargetIndex = -1;
        stopSocketLocked();
        boolean active = !closed && !"standalone".equals(config.role);
        host.onSyncRoleChanged(active);
        if (!active) return;
        startSocketLocked();
        if ("master".equals(config.role)) {
            PlaybackController.Snapshot snap = host.snapshot();
            if (snap != null && snap.phase == PlaybackController.Phase.PLAYING) {
                masterStartAnchorNs = System.nanoTime() - snap.positionMs * 1_000_000L;
            }
            main.post(masterTick);
        } else if ("slave".equals(config.role)) {
            if (!config.masterHost.isEmpty()) masterIp = config.masterHost;
            main.post(slavePingTick);
        }
    }

    private void startSocketLocked() {
        try {
            DatagramSocket s = new DatagramSocket(SYNC_PORT);
            s.setBroadcast(true);
            s.setReuseAddress(true);
            socket = s;
            Thread t = new Thread(() -> receiveLoop(s), "AMP-sync-udp");
            t.setDaemon(true);
            rxThread = t;
            t.start();
        } catch (IOException e) {
            android.util.Log.w("MultiBoxSync", "Could not bind UDP sync port " + SYNC_PORT, e);
        }
    }

    private void stopSocketLocked() {
        DatagramSocket s = socket;
        socket = null;
        if (s != null) {
            try { s.close(); } catch (RuntimeException ignored) { }
        }
        rxThread = null;
    }

    private void receiveLoop(DatagramSocket s) {
        byte[] buf = new byte[1024];
        while (!closed && socket == s && !s.isClosed()) {
            try {
                DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                s.receive(pkt);
                long rxNs = System.nanoTime();
                long rxMs = SystemClock.elapsedRealtime();
                String payload = new String(pkt.getData(), pkt.getOffset(), pkt.getLength(), StandardCharsets.UTF_8);
                String fromIp = pkt.getAddress().getHostAddress();
                handlePacket(payload, fromIp, pkt.getPort(), rxNs, rxMs);
            } catch (IOException e) {
                if (s.isClosed() || closed) break;
            } catch (RuntimeException ignored) { }
        }
    }

    private void handlePacket(String raw, String fromIp, int fromPort, long rxNs, long rxMs) {
        JsonObject msg;
        try {
            msg = JsonParser.parseString(raw).getAsJsonObject();
        } catch (RuntimeException bad) { return; }
        String type = str(msg, "t");
        int group = msg.has("g") ? msg.get("g").getAsInt() : -1;
        Config cfg = config;
        if (group != cfg.groupId) return;

        if ("master".equals(cfg.role) && "ping".equals(type)) {
            String sid = str(msg, "sid");
            if (sid.isEmpty() || sid.equals(nodeId)) return;
            long t1 = msg.has("t1") ? msg.get("t1").getAsLong() : 0L;
            synchronized (lock) {
                SlaveRecord rec = slaves.get(sid);
                if (rec == null) { rec = new SlaveRecord(sid); slaves.put(sid, rec); }
                rec.ip = fromIp;
                rec.lastSeenMs = rxMs;
                rec.driftMs = msg.has("drift") ? msg.get("drift").getAsLong() : 0L;
                rec.index = msg.has("idx") ? msg.get("idx").getAsInt() : -1;
                rec.phase = str(msg, "ph");
            }
            JsonObject pong = new JsonObject();
            pong.addProperty("t", "pong");
            pong.addProperty("g", cfg.groupId);
            pong.addProperty("mid", nodeId);
            pong.addProperty("t1", t1);
            pong.addProperty("t2", rxNs);
            pong.addProperty("t3", System.nanoTime());
            sendUnicast(pong, fromIp, fromPort);
            return;
        }

        if ("master".equals(cfg.role) && "ready".equals(type)) {
            String sid = str(msg, "sid");
            long bseq = msg.has("bseq") ? msg.get("bseq").getAsLong() : -1L;
            if (sid.isEmpty() || sid.equals(nodeId)) return;
            synchronized (lock) {
                SlaveRecord rec = slaves.get(sid);
                if (rec == null) { rec = new SlaveRecord(sid); slaves.put(sid, rec); }
                rec.ip = fromIp;
                rec.lastSeenMs = rxMs;
                if (bseq == activeBarrierSeq && masterStartAnchorNs == Long.MIN_VALUE) {
                    barrierReadySlaves.add(sid);
                    tryReleaseMasterBarrierLocked();
                }
            }
            return;
        }

        if ("slave".equals(cfg.role) && "pong".equals(type)) {
            String mid = str(msg, "mid");
            if (mid.isEmpty() || mid.equals(nodeId)) return;
            if (!cfg.masterHost.isEmpty() && !cfg.masterHost.equals(fromIp)) return;
            long t1 = msg.has("t1") ? msg.get("t1").getAsLong() : 0L;
            long t2 = msg.has("t2") ? msg.get("t2").getAsLong() : 0L;
            long t3 = msg.has("t3") ? msg.get("t3").getAsLong() : 0L;
            long rttNs = Math.max(0L, (rxNs - t1) - (t3 - t2));
            long offsetNs = ((t2 - t1) + (t3 - rxNs)) / 2L;
            synchronized (lock) {
                masterIp = fromIp;
                masterLastSeenMs = rxMs;
                samples.add(new ClockSample(rttNs, offsetNs));
                while (samples.size() > 16) samples.remove(0);
                ClockSample best = samples.get(0);
                for (ClockSample cs : samples) if (cs.rttNs < best.rttNs) best = cs;
                clockOffsetNs = best.offsetNs;
                bestRttNs = best.rttNs;
                clockSynced = true;
            }
            return;
        }

        if ("slave".equals(cfg.role) && "hb".equals(type)) {
            String mid = str(msg, "mid");
            if (mid.isEmpty() || mid.equals(nodeId)) return;
            if (!cfg.masterHost.isEmpty() && !cfg.masterHost.equals(fromIp)) return;
            final int idx = msg.has("idx") ? msg.get("idx").getAsInt() : -1;
            final String phase = str(msg, "ph");
            final long pos = msg.has("pos") ? msg.get("pos").getAsLong() : 0L;
            final long anc = msg.has("anc") ? msg.get("anc").getAsLong() : Long.MIN_VALUE;
            final long bseq = msg.has("bseq") ? msg.get("bseq").getAsLong() : 0L;
            final boolean blank = msg.has("blk") && msg.get("blk").getAsBoolean();
            boolean needImmediatePing;
            synchronized (lock) {
                boolean masterReappeared = masterLastSeenMs > 0 && (rxMs - masterLastSeenMs) > 2500L;
                if (masterReappeared || !fromIp.equals(masterIp)) {
                    samples.clear();
                    clockSynced = false;
                }
                needImmediatePing = !clockSynced || masterReappeared || !fromIp.equals(masterIp);
                masterIp = fromIp;
                masterLastSeenMs = rxMs;
                if (bseq > 0) {
                    activeBarrierSeq = bseq;
                    activeBarrierIdx = idx;
                }
                masterStartAnchorNs = anc;
                if (anc != Long.MIN_VALUE) {
                    main.removeCallbacks(slaveReadyRetryTask);
                }
            }
            if (needImmediatePing) sendSlavePing();
            main.post(() -> applyMasterHeartbeat(idx, phase, pos, blank, bseq));
        }
    }

    private void applyMasterHeartbeat(int masterIdx, String masterPhase, long masterPos, boolean masterBlank, long barrierSeq) {
        if (closed || !"slave".equals(config.role)) return;
        PlaybackController.Snapshot snap = host.snapshot();
        if (snap == null) return;

        if (snap.blank != masterBlank) host.syncBlank(masterBlank);

        if ("stopped".equals(masterPhase) || "idle".equals(masterPhase) || masterIdx < 0) {
            pendingTargetIndex = -1;
            if (snap.phase == PlaybackController.Phase.PLAYING || snap.phase == PlaybackController.Phase.PAUSED
                    || snap.phase == PlaybackController.Phase.PREPARING || snap.phase == PlaybackController.Phase.STARTING) {
                host.syncStop();
            }
            return;
        }

        long now = SystemClock.elapsedRealtime();
        int localIdx = host.currentPlaylistIndex();
        boolean newBarrier = barrierSeq > 0 && barrierSeq != lastSlaveAppliedBarrierSeq;
        if (localIdx != masterIdx || newBarrier) {
            if (newBarrier || pendingTargetIndex != masterIdx || now - lastIndexSwitchAtMs > 2500L) {
                if (host.syncPlayIndex(masterIdx)) {
                    lastSlaveAppliedBarrierSeq = barrierSeq;
                    pendingTargetIndex = masterIdx;
                    lastIndexSwitchAtMs = now;
                }
            }
            return;
        }
        pendingTargetIndex = -1;

        if ("paused".equals(masterPhase)) {
            if (snap.phase == PlaybackController.Phase.PLAYING) host.syncPause();
            return;
        }
        if ("playing".equals(masterPhase)) {
            if (snap.phase == PlaybackController.Phase.PAUSED || snap.phase == PlaybackController.Phase.PREPARED) {
                host.syncResume();
            } else if (snap.phase == PlaybackController.Phase.COMPLETED
                    || snap.phase == PlaybackController.Phase.STOPPED
                    || snap.phase == PlaybackController.Phase.IDLE
                    || snap.phase == PlaybackController.Phase.ERROR) {
                long anc = masterStartAnchorNs;
                boolean isError = snap.phase == PlaybackController.Phase.ERROR;
                boolean masterStillAtEnd = !isError && snap.durationMs > 0 && masterPos >= snap.durationMs - 800L;
                boolean newAnchor = anc != Long.MIN_VALUE && Math.abs(anc - lastCompletedAnchorNs) > 500_000_000L;
                long retryDelayMs = isError ? 2500L : 1500L;
                if (!masterStillAtEnd && ((isError && now - lastIndexSwitchAtMs > retryDelayMs)
                        || (!isError && (newAnchor || now - lastIndexSwitchAtMs > retryDelayMs)))) {
                    if (host.syncPlayIndex(masterIdx)) {
                        lastCompletedAnchorNs = anc;
                        lastIndexSwitchAtMs = now;
                    }
                }
            }
        }
    }

    private void sendMasterHeartbeat() {
        PlaybackController.Snapshot snap = host.snapshot();
        if (snap == null) return;
        JsonObject hb = new JsonObject();
        hb.addProperty("t", "hb");
        hb.addProperty("g", config.groupId);
        hb.addProperty("mid", nodeId);
        hb.addProperty("seq", ++txSeq);
        hb.addProperty("bseq", activeBarrierSeq);
        hb.addProperty("idx", host.currentPlaylistIndex());
        hb.addProperty("ph", snap.phase.name().toLowerCase(java.util.Locale.ROOT));
        hb.addProperty("pos", snap.positionMs);
        hb.addProperty("dur", snap.durationMs);
        hb.addProperty("mk", snap.mediaKind != null ? snap.mediaKind : "");
        hb.addProperty("anc", masterStartAnchorNs);
        hb.addProperty("blk", snap.blank);
        sendBroadcast(hb);
    }

    private void sendSlaveReady(long bseq, int idx) {
        String target;
        synchronized (lock) {
            target = !config.masterHost.isEmpty() ? config.masterHost : masterIp;
        }
        if (target == null || target.isEmpty()) return;
        JsonObject ready = new JsonObject();
        ready.addProperty("t", "ready");
        ready.addProperty("g", config.groupId);
        ready.addProperty("sid", nodeId);
        ready.addProperty("bseq", bseq);
        ready.addProperty("idx", idx);
        sendUnicast(ready, target, SYNC_PORT);
    }

    private void sendSlavePing() {
        String target;
        synchronized (lock) {
            target = !config.masterHost.isEmpty() ? config.masterHost : masterIp;
        }
        if (target == null || target.isEmpty()) return;
        PlaybackController.Snapshot snap = host.snapshot();
        JsonObject ping = new JsonObject();
        ping.addProperty("t", "ping");
        ping.addProperty("g", config.groupId);
        ping.addProperty("sid", nodeId);
        ping.addProperty("t1", System.nanoTime());
        ping.addProperty("drift", lastDriftMs);
        ping.addProperty("idx", host.currentPlaylistIndex());
        ping.addProperty("ph", snap != null ? snap.phase.name().toLowerCase(java.util.Locale.ROOT) : "idle");
        sendUnicast(ping, target, SYNC_PORT);
    }

    private void sendBroadcast(JsonObject json) {
        final DatagramSocket s = socket;
        if (s == null || s.isClosed() || closed) return;
        final byte[] data = gson.toJson(json).getBytes(StandardCharsets.UTF_8);
        try {
            txIo.execute(() -> {
                try {
                    boolean sent = false;
                    Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
                    if (ifaces != null) {
                        while (ifaces.hasMoreElements()) {
                            NetworkInterface nif = ifaces.nextElement();
                            if (!nif.isUp() || nif.isLoopback()) continue;
                            for (InterfaceAddress ia : nif.getInterfaceAddresses()) {
                                InetAddress bcast = ia.getBroadcast();
                                if (bcast != null) {
                                    s.send(new DatagramPacket(data, data.length, bcast, SYNC_PORT));
                                    sent = true;
                                }
                            }
                        }
                    }
                    if (!sent) {
                        s.send(new DatagramPacket(data, data.length, InetAddress.getByName("255.255.255.255"), SYNC_PORT));
                    }
                } catch (IOException | RuntimeException ignored) { }
            });
        } catch (RejectedExecutionException ignored) { }
    }

    private void sendUnicast(JsonObject json, String ip, int port) {
        final DatagramSocket s = socket;
        if (s == null || s.isClosed() || closed) return;
        final byte[] data = gson.toJson(json).getBytes(StandardCharsets.UTF_8);
        try {
            txIo.execute(() -> {
                try {
                    s.send(new DatagramPacket(data, data.length, InetAddress.getByName(ip), port));
                } catch (IOException | RuntimeException ignored) { }
            });
        } catch (RejectedExecutionException ignored) { }
    }

    private static String str(JsonObject o, String k) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : "";
    }

    private Config loadConfig() {
        try {
            if (!configFile.isFile()) return new Config("standalone", 1, "");
            String raw = new String(Files.readAllBytes(configFile.toPath()), StandardCharsets.UTF_8);
            JsonObject o = JsonParser.parseString(raw).getAsJsonObject();
            return new Config(str(o, "role"), o.has("groupId") ? o.get("groupId").getAsInt() : 1, str(o, "masterHost"));
        } catch (IOException | RuntimeException ignored) {
            return new Config("standalone", 1, "");
        }
    }

    private void saveConfig(Config cfg) throws IOException {
        JsonObject o = new JsonObject();
        o.addProperty("role", cfg.role);
        o.addProperty("groupId", cfg.groupId);
        o.addProperty("masterHost", cfg.masterHost);
        File tmp = new File(configFile.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(gson.toJson(o).getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        }
        Files.move(tmp.toPath(), configFile.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    @Override public void close() {
        closed = true;
        synchronized (lock) {
            main.removeCallbacks(masterTick);
            main.removeCallbacks(slavePingTick);
            main.removeCallbacks(barrierTimeoutTask);
            main.removeCallbacks(slaveReadyRetryTask);
            stopSocketLocked();
        }
        txIo.shutdownNow();
    }
}
