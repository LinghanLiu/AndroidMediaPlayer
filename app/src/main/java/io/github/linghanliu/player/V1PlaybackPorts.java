package io.github.linghanliu.player;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import androidmediaplayer.playlist.MediaPlaylistStore;
import androidmediaplayer.playlist.PlaylistPolicy;
import amp.http.Routes;
import amp.http.StorePlayerPorts;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Locale;

/** One serial playback owner for validated media IDs, strategy, native callbacks and receipts. */
final class V1PlaybackPorts implements StorePlayerPorts.Player, AutoCloseable {
    private static final int MAX_RECEIPTS=256;
    private static final long COMMAND_TIMEOUT_MS=75_000L;
    private final Handler owner=new Handler(Looper.getMainLooper());
    private final Context appContext;
    private final MediaPlaylistStore store;
    private final PlaybackController playback;
    private final V1SurfacePreview preview;
    private final AndroidStillImageValidator imageValidator;
    private final WebPlaybackDisplayGate displayGate;
    private final MultiBoxSync sync;
    private final NdiDiscoveryManager ndi;
    private final ScreenCastManager cast;
    private final LanDiscoveryManager discovery;
    private final EmergencyApManager emergencyAp;
    private final java.io.File projectionFile;
    private final java.io.File scalableLutFile;
    private final java.io.File projectionMaskFile;
    private final java.io.File wallLayoutFile;
    private final java.io.File sliceGroupsFile;
    private final ProjectionConfig projectionConfig;
    private final ClusterProjectionChannel clusterProjection;
    private final android.os.Handler projectionSaveHandler;
    private final Runnable projectionSaveTask;
    private final Object clusterMetaLock = new Object();
    private JsonObject wallLayoutConfig;
    private JsonObject sliceGroupsState;
    private volatile ScalableMeshParser.LutData scalableLut;
    private volatile android.graphics.Bitmap projectionMaskBitmap;
    private volatile java.util.function.Consumer<ProjectionConfig> projectionListener;
    private volatile java.util.function.Consumer<ScalableMeshParser.LutData> scalableLutListener;
    private volatile java.util.function.Consumer<android.graphics.Bitmap> projectionMaskListener;
    private volatile java.util.function.Consumer<Boolean> sourcePreSlicedListener;
    private volatile java.util.function.Supplier<Float> glFpsSupplier;
    private final Object lock=new Object();
    private final LinkedHashMap<Long,Receipt> outcomes=new LinkedHashMap<>();
    private final Map<Long,NativeCommand> nativeCommands=new HashMap<>();
    private final ArrayList<String> history=new ArrayList<>();
    private final PlaybackController.Listener listener=this::onNativeEvent;
    private boolean closed;
    private long nextCommand, stateSeq, lastPlaybackId, committedPlayId;
    private final DeferredPlaybackEof eof=new DeferredPlaybackEof();
    private String committedEntry, targetEntry, failureStatus;
    private boolean pendingVisit, policyRefreshPending, adHoc, activeOnDemand, autoStartAttempted;
    private int consumeHistoryFrom=-1;
    private volatile Map<String,Integer> playlistIndexCache=java.util.Collections.emptyMap();
    private volatile long cachedPlaylistVersion=-1L;
    private volatile String cachedRepeatMode="list_loop";

    V1PlaybackPorts(Context context, MediaPlaylistStore store, PlaybackController playback,V1SurfacePreview preview,
                    AndroidStillImageValidator imageValidator,WebPlaybackDisplayGate displayGate) {
        this.appContext=context.getApplicationContext();
        this.displayGate=displayGate;
        this.store=store; this.playback=playback; this.preview=preview; this.imageValidator=imageValidator;
        this.sync=new MultiBoxSync(context, new MultiBoxSync.Host() {
            @Override public PlaybackController.Snapshot snapshot() { return playback.getState(); }
            @Override public int currentPlaylistIndex() { return resolveCurrentPlaylistIndex(); }
            @Override public boolean syncPlayIndex(int index) { return jumpToPlaylistIndex(index); }
            @Override public void syncPause() { playback.pause(); }
            @Override public void syncResume() { playback.resume(); }
            @Override public void syncStop() { synchronized(lock) { if(!closed) stopActive(0,"Synced stop from master."); } }
            @Override public void syncSeek(long positionMs) { playback.seek(positionMs); }
            @Override public void syncBlank(boolean blank) { playback.setBlank(blank); }
            @Override public void onSyncRoleChanged(boolean syncActive) {
                playback.setSyncRenderClock(syncActive, syncActive ? sync : null);
            }
        });
        this.ndi=new NdiDiscoveryManager(context);
        this.cast=new ScreenCastManager(context, new AirPlayReceiver.Host() {
            @Override public void onAirPlayMirrorStart(String clientInfo) {
                cast.setExternalCastActive(true);
                owner.post(() -> {
                    synchronized (lock) {
                        if (closed) return;
                        cancelWork("Superseded by AirPlay mirroring.");
                        eof.committed(); eof.start();
                        adHoc = true; activeOnDemand = false; pendingVisit = false;
                        targetEntry = null; committedEntry = null; committedPlayId = 0; failureStatus = null;
                        lastPlaybackId = playback.beginExternalMirror(clientInfo);
                    }
                });
            }
            @Override public void onAirPlayMirrorStop() {
                cast.setExternalCastActive(false);
                owner.post(() -> playback.endExternalMirror());
            }
            @Override public void onAirPlayVideoSize(int width, int height) {
                playback.updateExternalMirrorSize(width, height);
            }
            @Override public void onAirPlayUrlPlay(String url) {
                cast.setExternalCastActive(true);
                owner.post(() -> {
                    synchronized (lock) {
                        if (closed) return;
                        cancelWork("Superseded by AirPlay video.");
                        eof.committed(); eof.start();
                        adHoc = true; targetEntry = null; committedEntry = null;
                        lastPlaybackId = playback.playRemoteUrl(url, "AirPlay 视频");
                    }
                });
            }
            @Override public android.view.Surface acquireMirrorSurface() {
                return playback.currentSurface();
            }
        }, new MiracastSinkManager.Host() {
            @Override public void onMiracastMirrorStart(String label) {
                owner.post(() -> {
                    synchronized (lock) {
                        if (closed) return;
                        cancelWork("Superseded by Miracast mirroring.");
                        eof.committed(); eof.start();
                        adHoc = true; activeOnDemand = false; pendingVisit = false;
                        targetEntry = null; committedEntry = null; committedPlayId = 0; failureStatus = null;
                        lastPlaybackId = playback.beginExternalMirror(label);
                    }
                });
            }
            @Override public void onMiracastVideoSize(int width, int height) {
                playback.updateExternalMirrorSize(width, height);
            }
            @Override public android.view.Surface acquireMirrorSurface() {
                return playback.currentSurface();
            }
            @Override public void onMiracastStopped() {
                owner.post(() -> playback.endExternalMirror());
            }
        }, new DlnaCastReceiver.Host() {
            @Override public void onDlnaPlayUrl(String url, String title) {
                onDlnaPlayUrl(url, title, null);
            }
            @Override public void onDlnaPlayUrl(String url, String title, String thumbnailUrl) {
                cast.setExternalCastActive(true);
                owner.post(() -> {
                    synchronized (lock) {
                        if (closed) return;
                        cancelWork("Superseded by DLNA cast.");
                        eof.committed(); eof.start();
                        adHoc = true; targetEntry = null; committedEntry = null;
                        lastPlaybackId = playback.playRemoteUrl(url, title, thumbnailUrl);
                    }
                });
            }
            @Override public void onDlnaPause() { playback.pause(); }
            @Override public void onDlnaResume() { playback.resume(); }
            @Override public void onDlnaStop() {
                cast.setExternalCastActive(false);
                synchronized (lock) { if (!closed) stopActive(0, "Stopped by DLNA."); }
            }
            @Override public void onDlnaSeek(long positionMs) { playback.seek(positionMs); }
            @Override public void onDlnaVolume(int percent) { playback.setVolume(percent / 100f); }
            @Override public long dlnaPositionMs() { return playback.getState().positionMs; }
            @Override public long dlnaDurationMs() { return playback.getState().durationMs; }
            @Override public String dlnaTransportState() {
                if (!adHoc) return "STOPPED";
                PlaybackController.Phase ph = playback.getState().phase;
                if (ph == PlaybackController.Phase.PLAYING) return "PLAYING";
                if (ph == PlaybackController.Phase.PAUSED) return "PAUSED_PLAYBACK";
                if (ph == PlaybackController.Phase.PREPARING || ph == PlaybackController.Phase.PREPARED || ph == PlaybackController.Phase.STARTING) return "TRANSITIONING";
                return "STOPPED";
            }
        });
        int[] initDisp = currentDisplaySize();
        this.cast.startConfigured(initDisp[0], initDisp[1]);
        this.playback.setSurfaceChangeListener(this.cast::attachMirrorSurface);
        this.discovery = new LanDiscoveryManager(context, new LanDiscoveryManager.Host() {
            @Override public String deviceName() { return cast.deviceName(); }
            @Override public String playbackPhase() {
                PlaybackController.Snapshot s = playback.getState();
                return s != null && s.phase != null ? s.phase.name() : "STOPPED";
            }
            @Override public int webPort() { return V1LanConfig.PORT; }
            @Override public MultiBoxSync.Status syncStatus() { return currentSyncStatus(); }
        });
        this.discovery.start();
        this.emergencyAp = new EmergencyApManager(context);
        this.emergencyAp.start();
        this.projectionFile = new java.io.File(this.appContext.getFilesDir(), "projection_config.json");
        android.os.HandlerThread saveThread = new android.os.HandlerThread("AMP-proj-save");
        saveThread.start();
        this.projectionSaveHandler = new android.os.Handler(saveThread.getLooper());
        this.projectionSaveTask = this::saveProjectionDeferred;
        this.scalableLutFile = new java.io.File(this.appContext.getFilesDir(), "scalable_lut.bin");
        this.projectionMaskFile = new java.io.File(this.appContext.getFilesDir(), "projection_mask.png");
        this.wallLayoutFile = new java.io.File(this.appContext.getFilesDir(), "wall_layout.json");
        this.sliceGroupsFile = new java.io.File(this.appContext.getFilesDir(), "slice_groups.json");
        this.wallLayoutConfig = loadJsonFile(this.wallLayoutFile);
        this.sliceGroupsState = loadSliceGroupsState(this.sliceGroupsFile);
        this.projectionConfig = ProjectionConfig.load(this.projectionFile);
        this.scalableLut = ScalableMeshParser.loadBinary(this.scalableLutFile);
        if (this.scalableLut == null && this.projectionConfig.scalableLoaded) {
            this.projectionConfig.scalableLoaded = false;
            this.projectionConfig.scalableName = "";
            this.projectionConfig.scalableWidth = 0;
            this.projectionConfig.scalableHeight = 0;
            if ("scalable".equals(this.projectionConfig.mode)) this.projectionConfig.mode = "grid";
        }
        if (this.projectionMaskFile.isFile()) {
            this.projectionMaskBitmap = android.graphics.BitmapFactory.decodeFile(this.projectionMaskFile.getAbsolutePath());
        }
        if (this.projectionMaskBitmap == null && this.projectionConfig.maskLoaded) {
            this.projectionConfig.maskLoaded = false;
            this.projectionConfig.maskName = "";
        }
        this.clusterProjection = new ClusterProjectionChannel(new ClusterProjectionChannel.Handler() {
            @Override public JsonObject onGet() throws Exception { return projectionStatus(null); }
            @Override public JsonObject onPut(JsonObject patch) throws Exception { return projectionUpdate(null, patch); }
            @Override public JsonObject onReset() throws Exception { return projectionReset(null); }
            @Override public JsonObject onUploadScalable(String filename, byte[] data) throws Exception {
                return projectionUploadScalable(null, filename, data.length, new java.io.ByteArrayInputStream(data));
            }
            @Override public JsonObject onClearScalable() throws Exception { return projectionClearScalable(null); }
            @Override public JsonObject onUploadMask(String filename, byte[] data) throws Exception {
                return projectionUploadMask(null, filename, data.length, new java.io.ByteArrayInputStream(data));
            }
            @Override public JsonObject onClearMask() throws Exception { return projectionClearMask(null); }
            @Override public JsonObject onSetSync(JsonObject spec) throws Exception {
                String role = spec.has("role") ? spec.get("role").getAsString() : "slave";
                int gid = spec.has("groupId") ? spec.get("groupId").getAsInt() : 1;
                String mh = spec.has("masterHost") ? spec.get("masterHost").getAsString() : "";
                return updateSync(role, gid, mh);
            }
            @Override public JsonObject onMediaList() throws Exception {
                return handleClusterMediaList();
            }
            @Override public JsonObject onImportMediaStream(JsonObject meta, java.io.InputStream body, long length) throws Exception {
                return handleClusterImportMediaStream(meta, body, length);
            }
            @Override public JsonObject onSyncPlaylist(JsonObject spec) throws Exception {
                return handleClusterSyncPlaylist(spec);
            }
            @Override public JsonObject onGcUnusedMedia(JsonObject spec) throws Exception {
                return handleClusterGcUnusedMedia(spec);
            }
            @Override public JsonObject onHealth() throws Exception {
                return handleClusterHealth();
            }
        });
        this.clusterProjection.start();
        playback.setSyncRenderClock(sync.isSyncActive(), sync.isSyncActive() ? sync : null);
        playback.addListener(listener);
        configurationChanged(); // Read the persisted display mode also before a first Web play.
    }

    private void cacheSnapshotMeta(MediaPlaylistStore.PlaybackSnapshot s) {
        if (s == null) return;
        cachePlaylistIndices(s.playlist);
        if (s.playlist != null) cachedPlaylistVersion = s.playlist.playlistVersion;
        if (s.settings != null) cachedRepeatMode = MediaPlaylistStore.modeName(s.settings.repeatMode);
    }

    private void cachePlaylistIndices(MediaPlaylistStore.Snapshot playlist) {
        if (playlist == null || playlist.items == null) return;
        HashMap<String,Integer> map = new HashMap<>(playlist.items.size() * 2 + 1);
        for (int i = 0; i < playlist.items.size(); i++) {
            map.put(playlist.items.get(i).entryId, i);
        }
        playlistIndexCache = map;
    }

    private int resolveCurrentPlaylistIndex() {
        String active;
        synchronized(lock) {
            if(closed) return -1;
            active=targetEntry!=null ? targetEntry : committedEntry;
        }
        if(active==null) return -1;
        Integer idx=playlistIndexCache.get(active);
        return idx!=null ? idx : -1;
    }

    private boolean jumpToPlaylistIndex(int index) {
        synchronized(lock) {
            if(closed || index<0 || displayGate.lease()==null) return false;
            try {
                MediaPlaylistStore.PlaybackSnapshot s=store.readPlaybackConfig();
                cachePlaylistIndices(s.playlist);
                if(index>=s.playlist.items.size()) return false;
                String targetId=s.playlist.items.get(index).entryId;
                follow(s,s.policy,PlaylistPolicy.jump(s.policy,targetId),0);
                return true;
            } catch(IOException | RuntimeException e) {
                android.util.Log.w("MultiBoxSync","Could not jump to synced playlist index "+index,e);
                return false;
            }
        }
    }

    @Override public JsonObject syncStatus() {
        return toSyncJson(sync.status());
    }

    @Override public JsonObject updateSync(String role, int groupId, String masterHost) throws Routes.Failure {
        try {
            return toSyncJson(sync.updateConfig(role, groupId, masterHost));
        } catch(IOException e) {
            throw new Routes.Failure(503, "sync_save_failed", "Could not persist sync configuration.");
        }
    }

    @Override public JsonObject castStatus() { return cast.statusJson(); }

    @Override public JsonObject castUpdate(String deviceName, Boolean airplayEnabled, Boolean miracastEnabled, Boolean dlnaEnabled) throws Routes.Failure {
        try {
            int[] d = currentDisplaySize();
            return cast.updateConfig(deviceName, airplayEnabled, miracastEnabled, dlnaEnabled, d[0], d[1]);
        } catch (IOException e) {
            throw new Routes.Failure(503, "cast_save_failed", "Could not save screen cast configuration.");
        }
    }

    @Override public JsonObject castStop() {
        synchronized (lock) {
            if (!closed) stopActive(0, "Stopped cast session.");
        }
        return cast.statusJson();
    }

    @Override public JsonObject ndiStatus() {
        return ndi.statusJson();
    }

    @Override public JsonObject ndiScan() {
        ndi.triggerScan();
        return ndi.statusJson();
    }

    @Override public JsonObject ndiBind(String ndiName, String name, String host, int port) throws Routes.Failure {
        try {
            return ndi.addBinding(ndiName, name, host, port);
        } catch (IllegalArgumentException e) {
            throw new Routes.Failure(400, "invalid_ndi", e.getMessage());
        } catch (IOException e) {
            throw new Routes.Failure(503, "ndi_save_failed", "Could not persist NDI binding.");
        }
    }

    @Override public JsonObject ndiUnbind(String id) throws Routes.Failure {
        try {
            return ndi.removeBinding(id);
        } catch (IOException e) {
            throw new Routes.Failure(503, "ndi_save_failed", "Could not persist NDI binding.");
        }
    }

    void onDisplayOrientationChanged() {
        owner.post(() -> {
            synchronized (lock) {
                if (closed || displayGate.lease() == null) return;
                String activeEntry = targetEntry != null ? targetEntry : committedEntry;
                if (activeEntry == null) return;
                try {
                    MediaPlaylistStore.PlaybackSnapshot s = store.readPlaybackConfig();
                    cacheSnapshotMeta(s);
                    MediaPlaylistStore.Item cur = item(s.playlist, activeEntry);
                    boolean isWelcome = false;
                    for (PlaylistPolicy.Entry e : s.policy.entries) {
                        if (e.id.equals(activeEntry)) { isWelcome = (e.media == PlaylistPolicy.Media.WELCOME_BANNER); break; }
                    }
                    if (cur != null && isWelcome) {
                        follow(s, s.policy, PlaylistPolicy.jump(s.policy, activeEntry), 0);
                    }
                } catch (IOException | RuntimeException e) {
                    android.util.Log.w("V1Playback", "Could not re-render welcome banner on orientation change", e);
                }
            }
        });
    }

    @Override public void welcomeUpdated(String mediaId) {
        if (mediaId == null) return;
        owner.post(() -> {
            synchronized (lock) {
                if (closed || displayGate.lease() == null) return;
                String activeEntry = targetEntry != null ? targetEntry : committedEntry;
                if (activeEntry == null) return;
                try {
                    MediaPlaylistStore.PlaybackSnapshot s = store.readPlaybackConfig();
                    cacheSnapshotMeta(s);
                    MediaPlaylistStore.Item cur = item(s.playlist, activeEntry);
                    if (cur != null && mediaId.equals(cur.mediaId)) {
                        follow(s, s.policy, PlaylistPolicy.jump(s.policy, activeEntry), 0);
                    }
                } catch (IOException | RuntimeException e) {
                    android.util.Log.w("V1Playback", "Could not live-refresh edited welcome banner", e);
                }
            }
        });
    }

    @Override public void ndiPlay(String ndiName, String host, int port) throws Routes.Failure {
        displayGate.requireLease();
        String url = (host != null && !host.isEmpty()) ? (port > 0 ? host + ":" + port : host) : "";
        owner.post(() -> {
            synchronized (lock) {
                if (closed || displayGate.lease() == null) return;
                cast.disconnectActiveMirroring();
                cancelWork("Superseded by live NDI playback.");
                eof.committed();
                eof.start();
                adHoc = true;
                activeOnDemand = false;
                pendingVisit = false;
                targetEntry = null;
                committedEntry = null;
                committedPlayId = 0;
                failureStatus = null;
                lastPlaybackId = playback.playNdi(ndiName, url);
            }
        });
    }

    private static JsonObject toSyncJson(MultiBoxSync.Status st) {
        JsonObject o=new JsonObject();
        o.addProperty("role", st.role);
        o.addProperty("groupId", st.groupId);
        o.addProperty("masterHost", st.masterHost);
        o.addProperty("masterIp", st.masterIp);
        o.addProperty("clockSynced", st.clockSynced);
        o.addProperty("rttMs", st.rttMs);
        o.addProperty("driftMs", st.driftMs);
        o.addProperty("speed", Math.round(st.speed * 1000.0) / 1000.0);
        JsonArray peers=new JsonArray();
        for(MultiBoxSync.PeerInfo p : st.peers) {
            JsonObject po=new JsonObject();
            po.addProperty("id", p.id);
            po.addProperty("ip", p.ip);
            po.addProperty("phase", p.phase);
            po.addProperty("index", p.index);
            po.addProperty("driftMs", p.driftMs);
            po.addProperty("ageMs", p.ageMs);
            peers.add(po);
        }
        o.add("peers", peers);
        return o;
    }

    private int[] currentDisplaySize() {
        try {
            android.hardware.display.DisplayManager dm = appContext.getSystemService(android.hardware.display.DisplayManager.class);
            android.view.Display d = dm != null ? dm.getDisplay(android.view.Display.DEFAULT_DISPLAY) : null;
            if (d != null) {
                android.view.Display.Mode m = d.getMode();
                if (m != null && m.getPhysicalWidth() > 0 && m.getPhysicalHeight() > 0) {
                    int pw = m.getPhysicalWidth();
                    int ph = m.getPhysicalHeight();
                    int rot = d.getRotation();
                    if (rot == android.view.Surface.ROTATION_90 || rot == android.view.Surface.ROTATION_270) {
                        return new int[]{ph, pw};
                    }
                    return new int[]{pw, ph};
                }
            }
        } catch (RuntimeException ignored) { }
        android.util.DisplayMetrics metrics = appContext.getResources().getDisplayMetrics();
        int w = metrics != null && metrics.widthPixels > 0 ? metrics.widthPixels : 1920;
        int h = metrics != null && metrics.heightPixels > 0 ? metrics.heightPixels : 1080;
        return new int[]{w, h};
    }

    @Override public Routes.State state() throws Routes.Failure {
        synchronized(lock) {
            if (closed) throw new Routes.Failure(503, "unavailable", "Playback owner is closed.");
            try {
                long playlistVer = cachedPlaylistVersion;
                String repeatMode = cachedRepeatMode;
                if (playlistVer < 0L) {
                    MediaPlaylistStore.PlaybackSnapshot snapshot=store.readPlaybackConfig();
                    cacheSnapshotMeta(snapshot);
                    playlistVer = cachedPlaylistVersion;
                    repeatMode = cachedRepeatMode;
                }
                if(displayGate.lease()==null)
                    return WebPlaybackDisplayGate.unavailable(++stateSeq,playlistVer,repeatMode);
                PlaybackController.Snapshot p=playback.getState();
                String active=p.playId == lastPlaybackId && lastPlaybackId > 0
                    ? (targetEntry != null ? targetEntry : committedEntry) : null;
                boolean activeVideo = ("video".equals(p.mediaKind) || "ndi".equals(p.mediaKind)) && p.phase == PlaybackController.Phase.PLAYING;
                Double outFps = activeVideo ? Math.round(p.outputFps * 10.0) / 10.0 : null;
                Double decFps = activeVideo ? Math.round(p.decodeFps * 10.0) / 10.0 : null;
                String decoderName = activeVideo && p.videoDecoder != null && !p.videoDecoder.isEmpty() ? p.videoDecoder : null;
                int[] disp = currentDisplaySize();
                return new Routes.State(failureStatus == null ? p.phase.name().toLowerCase(Locale.ROOT) : "error",
                    active, p.positionMs, p.durationMs, Math.round(100f*p.volume),
                    repeatMode, ++stateSeq, playlistVer,
                    p.blank, p.mediaKind, outFps, decFps, decoderName, disp[0], disp[1]);
            } catch(IOException e) {
                throw new Routes.Failure(503, "unavailable", "Playlist storage is unavailable.");
            }
        }
    }

    @Override public long submit(Routes.Command c) throws Routes.Failure {
        synchronized(lock) {
            if (closed) throw new Routes.Failure(503, "unavailable", "Playback owner is closed.");
            Object display=displayGate.requireLease();
            for (Iterator<Map.Entry<Long,Receipt>> i=outcomes.entrySet().iterator(); outcomes.size()>=MAX_RECEIPTS && i.hasNext();) {
                if (!"pending".equals(i.next().getValue().status)) i.remove();
            }
            if (outcomes.size()>=MAX_RECEIPTS)
                throw new Routes.Failure(429, "busy", "Playback command queue is full.");
            long id=++nextCommand;
            outcomes.put(id,new Receipt());
            owner.post(() -> execute(c,id,display));
            owner.postDelayed(() -> {
                synchronized(lock) {
                    if (finish(id, false, "Timed out waiting for the playback result."))
                        nativeCommands.entrySet().removeIf(x -> x.getValue().receipt == id);
                }
            }, COMMAND_TIMEOUT_MS);
            return id;
        }
    }

    @Override public JsonObject commandResult(long id) {
        synchronized(lock) {
            Receipt r=outcomes.get(id);
            if (r==null) return null;
            JsonObject o=new JsonObject();
            o.addProperty("commandId",id);
            o.addProperty("status",r.status);
            if(r.detail!=null) o.addProperty("detail",r.detail);
            return o;
        }
    }

    /** Auto-start the persisted playlist once when the display first becomes ready after boot/launch. */
    void autoStartIfIdle() {
        owner.post(() -> {
            synchronized(lock) {
                if(closed || autoStartAttempted || displayGate.lease()==null) return;
                if(sync.isSlave()) return; // Slave follows Master's UDP heartbeat instead of starting locally.
                if(playback.getState().phase!=PlaybackController.Phase.IDLE) {
                    autoStartAttempted=true;
                    return;
                }
                try {
                    MediaPlaylistStore.PlaybackSnapshot s=store.readPlaybackConfig();
                    cacheSnapshotMeta(s);
                    autoStartAttempted=true;
                    if(!s.playlist.items.isEmpty() && s.settings.autoPlay) {
                        follow(s,s.policy,PlaylistPolicy.jump(s.policy,s.playlist.items.get(0).entryId),0);
                    }
                } catch(IOException | RuntimeException e) {
                    android.util.Log.w("V1Playback","Auto-start on boot failed",e);
                }
            }
        });
    }

    /** Use the same queue for local transport that can supersede an automatic playlist transition. */
    void operatorStop() {
        owner.post(() -> {
            synchronized(lock) {
                if(closed) return;
                stopActive(0,"Superseded by the local Stop control.");
            }
        });
    }

    void operatorPlay() {
        owner.post(() -> {
            synchronized(lock) {
                if(closed || displayGate.lease()==null) return;
                try {
                    MediaPlaylistStore.PlaybackSnapshot s=store.readPlaybackConfig();
                    cachePlaylistIndices(s.playlist);
                    String active=targetEntry!=null?targetEntry:committedEntry;
                    String requested=item(s.playlist,active)!=null ? active
                        : (s.playlist.items.isEmpty()?null:s.playlist.items.get(0).entryId);
                    if(requested!=null) follow(s,s.policy,PlaylistPolicy.jump(s.policy,requested),0);
                } catch(IOException | RuntimeException ignored) { }
            }
        });
    }

    void operatorNext() {
        owner.post(() -> {
            synchronized(lock) {
                if(closed || displayGate.lease()==null) return;
                try {
                    MediaPlaylistStore.PlaybackSnapshot s=store.readPlaybackConfig();
                    cachePlaylistIndices(s.playlist);
                    follow(s,s.policy,PlaylistPolicy.next(s.policy,targetEntry!=null?targetEntry:committedEntry),0);
                } catch(IOException | RuntimeException ignored) { }
            }
        });
    }

    void operatorPrevious() {
        owner.post(() -> {
            synchronized(lock) {
                if(closed || displayGate.lease()==null) return;
                try {
                    MediaPlaylistStore.PlaybackSnapshot s=store.readPlaybackConfig();
                    cachePlaylistIndices(s.playlist);
                    follow(s,s.policy,PlaylistPolicy.previous(s.policy,targetEntry!=null?targetEntry:committedEntry,history),0);
                } catch(IOException | RuntimeException ignored) { }
            }
        });
    }

    MultiBoxSync.Status currentSyncStatus() {
        return sync.status();
    }

    MultiBoxSync.Status cycleSyncRole() throws IOException {
        MultiBoxSync.Status cur = sync.status();
        String nextRole;
        if ("standalone".equals(cur.role)) nextRole = "master";
        else if ("master".equals(cur.role)) nextRole = "slave";
        else nextRole = "standalone";
        return sync.updateConfig(nextRole, cur.groupId, cur.masterHost);
    }

    void operatorOpen(String uri,String imageMime) {
        owner.post(() -> {
            synchronized(lock) {
                if(closed) return;
                cast.disconnectActiveMirroring();
                cancelWork("Superseded by playback from a local file.");
                eof.committed();eof.start();
                adHoc=true; activeOnDemand=false; pendingVisit=false; targetEntry=null; committedEntry=null;committedPlayId=0;
                history.clear(); failureStatus=null;
                PlaybackController.LoopMode loop=PlaybackController.LoopMode.NONE;
                int imageDuration=StillPlaybackClock.DEFAULT_DURATION_MS;
                int fadeMs=androidmediaplayer.playlist.DevicePlayerSettingsStore.DEFAULT_TRANSITION_DURATION_MS;
                try {
                    MediaPlaylistStore.PlaybackSnapshot s=store.readPlaybackConfig();
                    loop=adHocLoop(s);
                    imageDuration=s.settings.imageDurationMs;
                    fadeMs=s.settings.transitionDurationMs;
                    applyDisplay(s);
                } catch(IOException invalidConfig) { android.util.Log.w("V1Playback", "Using default settings for the temporary file"); }
                lastPlaybackId=imageMime==null?playback.play(uri,loop):playback.playStillUri(uri,imageMime,imageDuration,fadeMs);
            }
        });
    }

    /** A playlist or independent settings PUT may change native single-item behavior. */
    @Override public void configurationChanged() {
        owner.post(() -> {
            synchronized(lock) {
                if (closed) return;
                policyRefreshPending=true;
                try {
                    MediaPlaylistStore.PlaybackSnapshot s=store.readPlaybackConfig();
                    applyDisplay(s);
                    // If the currently playing entry was removed from the saved playlist, release it
                    // immediately and switch to the first remaining item (or stop if empty) so the
                    // media file can be deleted cleanly from the library without a stale lease.
                    if (!adHoc && lastPlaybackId > 0 && playback.getState().playId == lastPlaybackId) {
                        PlaybackController.Phase ph = playback.getState().phase;
                        if (ph != PlaybackController.Phase.STOPPED && ph != PlaybackController.Phase.IDLE) {
                            String active = targetEntry != null ? targetEntry : committedEntry;
                            if (active != null && item(s.playlist, active) == null) {
                                if (!s.playlist.items.isEmpty() && displayGate.lease() != null && !sync.isSlave()) {
                                    follow(s, s.policy, PlaylistPolicy.jump(s.policy, s.playlist.items.get(0).entryId), 0);
                                } else {
                                    stopActive(0, "Current entry removed from playlist.");
                                }
                                policyRefreshPending = false;
                                return;
                            }
                        }
                    }
                } catch(IOException failure) { android.util.Log.w("V1Playback","Could not apply display settings"); }
                reconcileActiveLoop();
            }
        });
    }

    private void applyDisplay(MediaPlaylistStore.PlaybackSnapshot s) {
        cacheSnapshotMeta(s);
        playback.setFillWindow(s.settings.displayMode==androidmediaplayer.playlist.DevicePlayerSettingsStore.DisplayMode.WINDOW);
    }

    private void reconcileActiveLoop() {
        if(!policyRefreshPending || lastPlaybackId<=0 || playback.getState().playId!=lastPlaybackId) return;
        try {
            MediaPlaylistStore.PlaybackSnapshot s=store.readPlaybackConfig();
            activeOnDemand=!adHoc && s.settings.repeatMode==PlaylistPolicy.Mode.ON_DEMAND;
            policyRefreshPending=false;
            if("image".equals(playback.getState().mediaKind)) return;
            String active=targetEntry!=null?targetEntry:committedEntry;
            PlaybackController.LoopMode mode=adHoc ? adHocLoop(s) : loopFor(s,active);
            if(mode!=playback.getState().requestedLoop) playback.setLoopMode(mode);
        } catch(IOException e) {
            android.util.Log.w("V1Playback", "Could not reconcile a player configuration update");
        }
    }

    @Override public void requestPreview() { if(displayGate.lease()!=null)preview.request(); }

    @Override public Routes.PreviewFrame previewFrame() {
        if(displayGate.lease()==null)return null;
        V1SurfacePreview.Frame frame=preview.frame();
        return frame==null?null:new Routes.PreviewFrame(frame.jpeg,frame.capturedAtNs,frame.width,frame.height,frame.mediaKind);
    }
    /** Main-thread display loss invalidates unfinished receipts and releases hardware playback. */
    void displayLost() {
        synchronized(lock) {
            if(closed)return;
            for(long id:outcomes.keySet())finish(id,false,"盒子上的播放器界面已关闭。");
            nativeCommands.clear();
            stopActive(0,"Playback display closed.");
        }
    }

    private void execute(Routes.Command c,long id,Object display) {
        synchronized(lock) {
            if (closed) { finish(id,false,"Playback owner is closed."); return; }
            if(!displayGate.isCurrent(display)) { finish(id,false,"盒子上的播放器界面已关闭。"); return; }
            Receipt pending=outcomes.get(id);
            if(pending==null || !"pending".equals(pending.status))return;
            try {
                boolean needsPlaylist=c.playlistRevision!=null || "play".equals(c.action)
                    || "next".equals(c.action) || "previous".equals(c.action);
                MediaPlaylistStore.PlaybackSnapshot s=needsPlaylist?store.readPlaybackConfig():null;
                if (c.playlistRevision!=null && c.playlistRevision.longValue()!=s.playlist.playlistVersion) {
                    finish(id,false,"Playlist changed. Reload it before issuing this command."); return;
                }
                switch(c.action) {
                    case "play": {
                        PlaylistPolicy.Config conf=s.policy;
                        String requested=c.entryId;
                        if (requested==null) {
                            String active=targetEntry!=null?targetEntry:committedEntry;
                            requested=item(s.playlist,active)!=null ? active : s.playlist.items.isEmpty()?null:s.playlist.items.get(0).entryId;
                        }
                        if (requested==null) { finish(id,false,"The playlist is empty."); break; }
                        follow(s,conf,PlaylistPolicy.jump(conf,requested),id);
                        break;
                    }
                    case "next": {
                        PlaylistPolicy.Config conf=s.policy;
                        follow(s,conf,PlaylistPolicy.next(conf,targetEntry!=null?targetEntry:committedEntry),id);
                        break;
                    }
                    case "previous": {
                        PlaylistPolicy.Config conf=s.policy;
                        follow(s,conf,PlaylistPolicy.previous(conf,targetEntry!=null?targetEntry:committedEntry,history),id);
                        break;
                    }
                    case "pause":
                        track(playback.pause(),id,PlaybackController.EventType.PAUSED); break;
                    case "resume":
                        sync.anchorMasterAtPosition(playback.getState().positionMs, false);
                        track(playback.resume(),id,PlaybackController.EventType.PLAYING); break;
                    case "stop":
                        stopActive(id,"Superseded by Stop."); break;
                    case "seek":
                        sync.anchorMasterAtPosition(c.positionMs, false);
                        track(playback.seek(c.positionMs),id,PlaybackController.EventType.SEEKED); break;
                    case "volume":
                        track(playback.setVolume(c.volume/100f),id,PlaybackController.EventType.VOLUME_CHANGED); break;
                    case "blank":
                    case "unblank":
                        track(playback.setBlank("blank".equals(c.action)),id,PlaybackController.EventType.BLANK_CHANGED);
                        break;
                    case "mode":
                        finish(id,false,"Use /api/v1/player-settings to change repeat mode.");
                        break;
                    default: finish(id,false,"Unknown playback command."); break;
                }
            } catch(MediaPlaylistStore.VersionConflictException e) {
                finish(id,false,"Playlist changed. Reload it before issuing this command.");

            } catch(IOException | IllegalArgumentException e) {
                finish(id,false,"Cannot resolve an available playlist entry or its media.");
            } catch(RuntimeException e) {
                finish(id,false,"The playback command could not be executed.");
            }
        }
    }

    /** Must hold lock on the owner. All explicit and natural Stop paths use the same actual release. */
    private void stopActive(long receipt,String detail) {
        cast.disconnectActiveMirroring();
        autoStartAttempted=true;
        eof.stop();
        cancelWork(detail);
        pendingVisit=false;
        targetEntry=null;
        failureStatus=null;
        activeOnDemand=false;
        long nativeStop=playback.stop();
        if(receipt!=0) track(nativeStop,receipt,PlaybackController.EventType.STOPPED);
    }

    private void follow(MediaPlaylistStore.PlaybackSnapshot s, PlaylistPolicy.Config conf,
                        PlaylistPolicy.Transition transition,long receipt) throws IOException {
        if(transition.action==PlaylistPolicy.Action.STOP) {
            stopActive(receipt,"Superseded by on-demand completion.");
            return;
        }
        if (transition.action==PlaylistPolicy.Action.NONE) {
            if(receipt!=0) finish(receipt,false,"No matching current or target item in this playlist.");
            return;
        }
        if(transition.action==PlaylistPolicy.Action.HOLD) {
            if(receipt!=0) finish(receipt,true,null);
            return;
        }
        cast.disconnectActiveMirroring();
        MediaPlaylistStore.Item item=item(s.playlist,transition.targetId);
        if(item==null) throw new IOException("Unresolved playlist entry");
        MediaPlaylistStore.Item previous=item(s.playlist,committedEntry);
        boolean different=previous==null || !previous.mediaId.equals(item.mediaId);
        boolean animate=different && transition.action==PlaylistPolicy.Action.START;
        PlaylistPolicy.Media kind=null;
        for(PlaylistPolicy.Entry e:conf.entries) if(e.id.equals(item.entryId)) { kind=e.media;break; }
        boolean image=kind==PlaylistPolicy.Media.STILL_IMAGE;
        if(kind==PlaylistPolicy.Media.WELCOME_BANNER) {
            PlaybackController.Snapshot displayed=playback.getState();
            boolean animateStill=transition.action==PlaylistPolicy.Action.START &&
                StillChangePolicy.allow(different,displayed.playId,committedPlayId,
                    displayed.imageOutputReady && !displayed.blank);
            final int[] disp=currentDisplaySize();
            eof.start();
            cancelWork("Superseded by a new playback item.");
            adHoc=false;activeOnDemand=s.settings.repeatMode==PlaylistPolicy.Mode.ON_DEMAND;targetEntry=item.entryId;pendingVisit=true;consumeHistoryFrom=transition.consumeHistoryFrom;
            failureStatus=null;
            applyDisplay(s);
            notifySourcePreSliced(false);
            sync.beginMasterBarrier(entryIndexOf(s.playlist, item.entryId));
            lastPlaybackId=playback.playWelcome(s.settings.welcomeDurationMs,() -> {
                MediaPlaylistStore.MediaHold held=store.holdMedia(item.mediaId);
                try {
                    android.graphics.Bitmap bmp=WelcomeBannerRenderer.renderBitmap(store, held.file, disp[0], disp[1]);
                    return new PlaybackController.StillInput(bmp, held);
                } catch(IOException | RuntimeException invalid) {
                    held.close();throw invalid;
                }
            },animateStill,s.settings.transitionDurationMs);
            if(receipt!=0) track(lastPlaybackId,receipt,PlaybackController.EventType.PLAYING);
            return;
        }
        if(image) {
            PlaybackController.Snapshot displayed=playback.getState();
            boolean animateStill=transition.action==PlaylistPolicy.Action.START &&
                StillChangePolicy.allow(different,displayed.playId,committedPlayId,
                    displayed.imageOutputReady && !displayed.blank);
            android.util.Log.i("V1StillTransition","request-still outgoing="+displayed.mediaKind+
                " phase="+displayed.phase+" animate="+animateStill);
            eof.start();
            cancelWork("Superseded by a new playback item.");
            adHoc=false;activeOnDemand=s.settings.repeatMode==PlaylistPolicy.Mode.ON_DEMAND;targetEntry=item.entryId;pendingVisit=true;consumeHistoryFrom=transition.consumeHistoryFrom;
            failureStatus=null;
            applyDisplay(s);
            notifySourcePreSliced(isMediaIdPreSliced(item.mediaId));
            sync.beginMasterBarrier(entryIndexOf(s.playlist, item.entryId));
            lastPlaybackId=playback.playStill(s.settings.imageDurationMs,() -> {
                MediaPlaylistStore.MediaHold held=store.holdImage(item.mediaId,imageValidator);
                try {
                    return new PlaybackController.StillInput(held.file,AndroidStillImageValidator.mime(held.stillFormat()),held,false);
                } catch(IOException | RuntimeException invalid) {
                    held.close();throw invalid;
                }
            },animateStill,s.settings.transitionDurationMs);
            if(receipt!=0) track(lastPlaybackId,receipt,PlaybackController.EventType.PLAYING);
            return;
        }
        if(kind==PlaylistPolicy.Media.NDI_STREAM) {
            MediaPlaylistStore.MediaHold lease=store.holdMedia(item.mediaId);
            boolean submitted=false;
            try {
                String raw=new String(java.nio.file.Files.readAllBytes(lease.file.toPath()), java.nio.charset.StandardCharsets.UTF_8);
                JsonObject spec=com.google.gson.JsonParser.parseString(raw).getAsJsonObject();
                String ndiName=spec.has("ndiName") && spec.get("ndiName").isJsonPrimitive() ? spec.get("ndiName").getAsString() : "";
                String host=spec.has("host") && spec.get("host").isJsonPrimitive() ? spec.get("host").getAsString() : "";
                int port=spec.has("port") && spec.get("port").isJsonPrimitive() ? spec.get("port").getAsInt() : 0;
                String url=(host!=null && !host.isEmpty()) ? (port>0 ? host+":"+port : host) : "";
                cancelWork("Superseded by a new playback item.");
                adHoc=false; activeOnDemand=s.settings.repeatMode==PlaylistPolicy.Mode.ON_DEMAND; targetEntry=item.entryId; pendingVisit=true; consumeHistoryFrom=transition.consumeHistoryFrom;
                failureStatus=null;
                applyDisplay(s);
                notifySourcePreSliced(false);
                eof.start();
                sync.beginMasterBarrier(entryIndexOf(s.playlist, item.entryId));
                lastPlaybackId=playback.playNdiOwned(ndiName, url, lease, s.settings.ndiDurationMs);
                submitted=true;
                if(receipt!=0) track(lastPlaybackId,receipt,PlaybackController.EventType.PLAYING);
            } finally {
                if(!submitted) lease.close();
            }
            return;
        }
        MediaPlaylistStore.MediaHold lease=store.holdMedia(item.mediaId);
        boolean submitted=false;
        try {
            cancelWork("Superseded by a new playback item.");
            adHoc=false; activeOnDemand=s.settings.repeatMode==PlaylistPolicy.Mode.ON_DEMAND; targetEntry=item.entryId; pendingVisit=true; consumeHistoryFrom=transition.consumeHistoryFrom;
            failureStatus=null;
            applyDisplay(s);
            notifySourcePreSliced(isMediaIdPreSliced(item.mediaId));
            eof.start();
            sync.beginMasterBarrier(entryIndexOf(s.playlist, item.entryId));
            lastPlaybackId=playback.playOwned(lease.file.getAbsolutePath(),loopFor(s,item.entryId),lease,animate && kind==PlaylistPolicy.Media.VIDEO,s.settings.transitionDurationMs);
            submitted=true;
            if(receipt!=0) track(lastPlaybackId,receipt,PlaybackController.EventType.PLAYING);
        } finally {
            if(!submitted) lease.close();
        }
    }

    private static MediaPlaylistStore.Item item(MediaPlaylistStore.Snapshot s,String id) {
        if(id!=null) for(MediaPlaylistStore.Item x:s.items) if(id.equals(x.entryId)) return x;
        return null;
    }

    private static int entryIndexOf(MediaPlaylistStore.Snapshot s, String id) {
        if (s == null || id == null) return -1;
        for (int i = 0; i < s.items.size(); i++) {
            if (id.equals(s.items.get(i).entryId)) return i;
        }
        return -1;
    }

    private static PlaybackController.LoopMode loopFor(MediaPlaylistStore.PlaybackSnapshot s,String id) {
        if(item(s.playlist,id)==null) return PlaybackController.LoopMode.NONE;
        boolean selfLoop = s.settings.repeatMode==PlaylistPolicy.Mode.SINGLE
            || (s.settings.repeatMode==PlaylistPolicy.Mode.LIST
                && s.playlist.items.size()==1)
            || (s.settings.repeatMode==PlaylistPolicy.Mode.RETURN_FIRST
                && s.playlist.items.get(0).entryId.equals(id))
            || (s.settings.repeatMode==PlaylistPolicy.Mode.CUSTOM
                && id.equals(s.settings.customNext.get(id)));
        return selfLoop ? PlaybackController.LoopMode.CONTINUOUS : PlaybackController.LoopMode.NONE;
    }
    private static PlaybackController.LoopMode adHocLoop(MediaPlaylistStore.PlaybackSnapshot s) {
        return s.settings.repeatMode==PlaylistPolicy.Mode.SINGLE
            ? PlaybackController.LoopMode.CONTINUOUS : PlaybackController.LoopMode.NONE;
    }

    private void onNativeEvent(PlaybackController.Event event) {
        synchronized(lock) {
            if (closed || displayGate.lease()==null) return;
            if (event.type==PlaybackController.EventType.PLAYING || event.type==PlaybackController.EventType.PAUSED
                    || event.type==PlaybackController.EventType.STOPPED || event.type==PlaybackController.EventType.SEEKED
                    || event.type==PlaybackController.EventType.BLANK_CHANGED) {
                sync.notifyMasterStateChanged();
            }

            NativeCommand n=nativeCommands.get(event.commandId);
            if(n!=null && (event.type==n.completion || event.type==PlaybackController.EventType.ERROR)) {
                nativeCommands.remove(event.commandId);
                String detail=event.detail;
                if(event.type==PlaybackController.EventType.PLAYING
                        && event.snapshot.requestedLoop==PlaybackController.LoopMode.CONTINUOUS
                        && event.snapshot.effectiveLoop==PlaybackController.LoopMode.STANDARD)
                    detail="Standard loop active; continuous playback is not verified for this file.";
                finish(n.receipt,event.type!=PlaybackController.EventType.ERROR,detail);
            }
            // The old video still owns its real generation during image staging.
            if(!adHoc && pendingVisit && event.type==PlaybackController.EventType.COMPLETED &&
                    event.commandId==event.snapshot.playId && event.snapshot.playId!=lastPlaybackId) {
                eof.defer(event.snapshot.playId);
            }
            if(pendingVisit && event.type==PlaybackController.EventType.ERROR &&
                    event.commandId==lastPlaybackId && event.snapshot.playId!=lastPlaybackId) {
                pendingVisit=false;targetEntry=committedEntry;lastPlaybackId=event.snapshot.playId;
                final long restored=lastPlaybackId;
                if(eof.recover(restored,event.snapshot.phase==PlaybackController.Phase.COMPLETED))
                    owner.post(() -> naturalEnd(restored));
            }
            if (lastPlaybackId<=0 || event.snapshot.playId!=lastPlaybackId) return;
            if(event.type==PlaybackController.EventType.PREPARING) {
                eof.committed(); // The replacement now owns the controller; stale EOF is not replayable.
                reconcileActiveLoop();
            }
            if(event.type==PlaybackController.EventType.PLAYING && pendingVisit) {
                NativeCommand original=nativeCommands.remove(lastPlaybackId);
                if(original!=null) finish(original.receipt,true,event.detail);
                if(consumeHistoryFrom>=0 && consumeHistoryFrom<=history.size()) {
                    history.subList(consumeHistoryFrom,history.size()).clear();
                } else if(committedEntry!=null && !committedEntry.equals(targetEntry)) {
                    history.add(committedEntry);
                    if(history.size()>512) history.remove(0);
                }
                committedEntry=targetEntry;committedPlayId=event.snapshot.playId;
                pendingVisit=false;
            } else if(event.type==PlaybackController.EventType.ERROR && event.snapshot.phase==PlaybackController.Phase.ERROR) {
                if(pendingVisit) {
                    NativeCommand opening=nativeCommands.remove(lastPlaybackId);
                    if(opening!=null) finish(opening.receipt,false,event.detail);
                    pendingVisit=false;
                }
            } else if(event.type==PlaybackController.EventType.COMPLETED && event.commandId==lastPlaybackId) {
                if (sync.isSlave()) return; // Slave follows Master's playlist index instead of local auto-advance.
                final long ended=lastPlaybackId;
                owner.post(() -> naturalEnd(ended));
            }
        }
        if (event.type == PlaybackController.EventType.PLAYING
                || event.type == PlaybackController.EventType.PAUSED
                || event.type == PlaybackController.EventType.STOPPED
                || event.type == PlaybackController.EventType.PREPARED
                || event.type == PlaybackController.EventType.COMPLETED
                || event.type == PlaybackController.EventType.SEEKED
                || event.type == PlaybackController.EventType.ERROR) {
            cast.notifyDlnaStateChanged();
        }
    }

    private void naturalEnd(long ended) {
        synchronized(lock) {
            PlaybackController.Snapshot current=playback.getState();
            if(closed || adHoc || current.playId!=ended || current.phase!=PlaybackController.Phase.COMPLETED) return;
            // The genuine EOF may already have been queued when a manual stage overtook the owner task.
            if(pendingVisit && ended!=lastPlaybackId) {eof.defer(ended);return;}
            if(ended!=lastPlaybackId || pendingVisit || !eof.claim(ended)) return;
            try {
                MediaPlaylistStore.PlaybackSnapshot s=store.readPlaybackConfig();
                PlaylistPolicy.Config conf=s.policy;
                PlaylistPolicy.Transition next=PlaylistPolicy.naturalEnd(conf,committedEntry);
                // A committed entry may have been removed while its real source was leased.
                // The valid playback ID above establishes that this EOF is still current.
                if(s.settings.repeatMode==PlaylistPolicy.Mode.ON_DEMAND && next.action==PlaylistPolicy.Action.NONE) {
                    stopActive(0,"Superseded by on-demand completion.");
                    return;
                }
                follow(s,conf,next,0);

            } catch(IOException | IllegalArgumentException e) {
                if(activeOnDemand) {
                    stopActive(0,"Superseded by on-demand completion.");
                    return;
                }
                failureStatus="Automatic transition could not resolve the next media item.";
                android.util.Log.w("V1Playback", failureStatus);
            }
        }
    }

    private void track(long nativeId,long receipt,PlaybackController.EventType completion) {
        nativeCommands.put(nativeId,new NativeCommand(receipt,completion));
    }

    private void cancelWork(String detail) {
        for(Iterator<Map.Entry<Long,NativeCommand>> i=nativeCommands.entrySet().iterator();i.hasNext();) {
            NativeCommand command=i.next().getValue();
            switch(command.completion) {
                case PLAYING: case PAUSED: case SEEKED: case STOPPED:
                    finish(command.receipt,false,detail); i.remove(); break;
                default: break;
            }
        }
    }

    private boolean finish(long id,boolean good,String detail) {
        Receipt r=outcomes.get(id);
        if(r==null || !"pending".equals(r.status)) return false;
        r.status=good?"completed":"failed"; r.detail=detail;
        return true;
    }

    @Override public JsonObject clusterDevices() {
        return discovery.devicesJson();
    }

    @Override public JsonObject clusterScan() {
        discovery.probeNow();
        try { Thread.sleep(250L); } catch (InterruptedException ignored) { }
        return discovery.devicesJson();
    }

    private JsonObject handleClusterMediaList() throws IOException {
        JsonArray arr = new JsonArray();
        for (MediaPlaylistStore.MediaRecord r : store.media()) {
            JsonObject o = new JsonObject();
            o.addProperty("mediaId", r.mediaId);
            o.addProperty("name", r.displayName);
            o.addProperty("sha256", r.sha256);
            o.addProperty("sizeBytes", r.sizeBytes);
            o.addProperty("mediaKind", r.media.name());
            arr.add(o);
        }
        JsonObject out = new JsonObject();
        out.add("items", arr);
        return out;
    }

    private JsonObject handleClusterImportMediaStream(JsonObject meta, java.io.InputStream body, long length) throws IOException {
        String name = (meta != null && meta.has("name")) ? meta.get("name").getAsString() : "synced-media.mp4";
        String sha = (meta != null && meta.has("sha256")) ? meta.get("sha256").getAsString() : "";
        String kindStr = (meta != null && meta.has("mediaKind")) ? meta.get("mediaKind").getAsString() : "VIDEO";
        boolean preSliced = meta != null && meta.has("preSliced") && meta.get("preSliced").getAsBoolean();
        if (!sha.isEmpty()) {
            for (MediaPlaylistStore.MediaRecord r : store.media()) {
                if (sha.equalsIgnoreCase(r.sha256)) {
                    if (preSliced) markShaPreSliced(r.sha256);
                    if (!name.isEmpty() && !name.equals(r.displayName)) {
                        try { store.renameMedia(r.mediaId, name); } catch (Exception ignored) { }
                    }
                    JsonObject hit = new JsonObject();
                    hit.addProperty("ok", true);
                    hit.addProperty("skipped", true);
                    hit.addProperty("mediaId", r.mediaId);
                    hit.addProperty("sha256", r.sha256);
                    return hit;
                }
            }
        }
        PlaylistPolicy.Media mediaEnum;
        try { mediaEnum = PlaylistPolicy.Media.valueOf(kindStr.toUpperCase(java.util.Locale.ROOT)); }
        catch (IllegalArgumentException e) { mediaEnum = "image".equalsIgnoreCase(kindStr) ? PlaylistPolicy.Media.STILL_IMAGE : PlaylistPolicy.Media.VIDEO; }
        MediaPlaylistStore.MediaRecord imported;
        if (mediaEnum == PlaylistPolicy.Media.WELCOME_BANNER) {
            byte[] bytes = readAllBounded(body, 2 * 1024 * 1024);
            String cfgJson = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
            imported = store.importWelcome(name, cfgJson);
        } else if (mediaEnum == PlaylistPolicy.Media.NDI_STREAM) {
            byte[] bytes = readAllBounded(body, 256 * 1024);
            JsonObject spec = com.google.gson.JsonParser.parseString(new String(bytes, java.nio.charset.StandardCharsets.UTF_8)).getAsJsonObject();
            String ndiName = spec.has("ndiName") ? spec.get("ndiName").getAsString() : "";
            String ndiHost = spec.has("host") ? spec.get("host").getAsString() : "";
            int ndiPort = spec.has("port") ? spec.get("port").getAsInt() : 0;
            imported = store.importNdi(name, ndiName, ndiHost, ndiPort);
        } else if (mediaEnum == PlaylistPolicy.Media.STILL_IMAGE) {
            imported = store.importImage(body, length, name, imageValidator);
        } else {
            imported = store.importMedia(body, length, name, mediaEnum);
        }
        if (preSliced && imported.sha256 != null && !imported.sha256.isEmpty()) {
            markShaPreSliced(imported.sha256);
        }
        JsonObject out = new JsonObject();
        out.addProperty("ok", true);
        out.addProperty("skipped", false);
        out.addProperty("mediaId", imported.mediaId);
        out.addProperty("sha256", imported.sha256);
        return out;
    }

    private JsonObject handleClusterGcUnusedMedia(JsonObject spec) throws IOException {
        java.util.Set<String> keepShas = new java.util.HashSet<>();
        if (spec != null && spec.has("keepShas") && spec.get("keepShas").isJsonArray()) {
            JsonArray arr = spec.getAsJsonArray("keepShas");
            for (int i = 0; i < arr.size(); i++) {
                String s = arr.get(i).getAsString();
                if (s != null && !s.isEmpty()) keepShas.add(s.toLowerCase(java.util.Locale.ROOT));
            }
        }
        int deleted = 0;
        long freedBytes = 0L;
        for (MediaPlaylistStore.MediaRecord r : store.media()) {
            String sha = r.sha256 != null ? r.sha256.toLowerCase(java.util.Locale.ROOT) : "";
            if (!sha.isEmpty() && keepShas.contains(sha)) continue;
            try {
                store.deleteMedia(r.mediaId);
                deleted++;
                freedBytes += Math.max(0L, r.sizeBytes);
            } catch (IOException ignored) { }
        }
        JsonObject out = new JsonObject();
        out.addProperty("ok", true);
        out.addProperty("deletedFiles", deleted);
        out.addProperty("freedBytes", freedBytes);
        return out;
    }

    private JsonObject handleClusterHealth() {
        JsonObject out = new JsonObject();
        out.addProperty("ok", true);
        int[] disp = currentDisplaySize();
        out.addProperty("displayWidth", disp[0]);
        out.addProperty("displayHeight", disp[1]);
        float fps = 0f;
        java.util.function.Supplier<Float> sup = glFpsSupplier;
        if (sup != null) {
            try { Float v = sup.get(); if (v != null && v > 0f) fps = v; } catch (RuntimeException ignored) { }
        }
        if (fps <= 0f) {
            PlaybackController.Snapshot st = playback.getState();
            if (st != null && st.outputFps > 0f) fps = st.outputFps;
        }
        out.addProperty("fps", Math.round(fps * 10f) / 10f);
        try {
            android.os.StatFs sf = new android.os.StatFs(appContext.getFilesDir().getAbsolutePath());
            out.addProperty("freeStorageBytes", sf.getAvailableBytes());
            out.addProperty("totalStorageBytes", sf.getTotalBytes());
        } catch (RuntimeException ignored) {
            out.addProperty("freeStorageBytes", 0L);
            out.addProperty("totalStorageBytes", 0L);
        }
        synchronized (projectionConfig) {
            out.addProperty("enabled", projectionConfig.enabled);
            out.addProperty("meshDensity", projectionConfig.meshDensity);
            out.addProperty("edgeSmooth", projectionConfig.edgeSmooth);
        }
        return out;
    }

    private JsonObject handleClusterSyncPlaylist(JsonObject spec) throws IOException {
        Map<String, String> shaToId = new HashMap<>();
        Map<String, String> nameToId = new HashMap<>();
        Map<String, String> idToName = new HashMap<>();
        for (MediaPlaylistStore.MediaRecord r : store.media()) {
            if (r.sha256 != null && !r.sha256.isEmpty()) shaToId.put(r.sha256.toLowerCase(java.util.Locale.ROOT), r.mediaId);
            if (r.displayName != null) {
                nameToId.put(r.displayName, r.mediaId);
                idToName.put(r.mediaId, r.displayName);
            }
        }
        java.util.List<MediaPlaylistStore.Item> nextItems = new ArrayList<>();
        if (spec != null && spec.has("items") && spec.get("items").isJsonArray()) {
            JsonArray arr = spec.getAsJsonArray("items");
            for (int i = 0; i < arr.size(); i++) {
                JsonObject it = arr.get(i).getAsJsonObject();
                String entryId = it.has("entryId") ? it.get("entryId").getAsString() : java.util.UUID.randomUUID().toString();
                String sha = it.has("sha256") ? it.get("sha256").getAsString().toLowerCase(java.util.Locale.ROOT) : "";
                String name = it.has("name") ? it.get("name").getAsString() : "";
                String mid = !sha.isEmpty() ? shaToId.get(sha) : null;
                if (mid == null && !name.isEmpty()) mid = nameToId.get(name);
                if (mid != null) {
                    if (!name.isEmpty() && !name.equals(idToName.get(mid))) {
                        try { store.renameMedia(mid, name); idToName.put(mid, name); } catch (Exception ignored) { }
                    }
                    nextItems.add(new MediaPlaylistStore.Item(entryId, mid));
                }
            }
        }
        MediaPlaylistStore.Snapshot curPl = store.readPlaylist();
        store.savePlaylist(curPl.playlistVersion, nextItems);

        if (spec != null && spec.has("settings") && spec.get("settings").isJsonObject()) {
            JsonObject st = spec.getAsJsonObject("settings");
            androidmediaplayer.playlist.DevicePlayerSettingsStore.Snapshot curSet = store.readPlayerSettings();
            PlaylistPolicy.Mode mode = st.has("repeatMode")
                    ? MediaPlaylistStore.parseMode(st.get("repeatMode").getAsString()) : curSet.repeatMode;
            Integer imgDur = st.has("imageDurationMs") ? st.get("imageDurationMs").getAsInt() : null;
            Integer welDur = st.has("welcomeDurationMs") ? st.get("welcomeDurationMs").getAsInt() : null;
            Integer ndiDur = st.has("ndiDurationMs") ? st.get("ndiDurationMs").getAsInt() : null;
            androidmediaplayer.playlist.DevicePlayerSettingsStore.DisplayMode dispMode = st.has("displayMode")
                    ? androidmediaplayer.playlist.DevicePlayerSettingsStore.parseDisplayMode(st.get("displayMode").getAsString()) : null;
            Integer transDur = st.has("transitionDurationMs") ? st.get("transitionDurationMs").getAsInt() : null;
            Boolean autoPlay = st.has("autoPlay") ? st.get("autoPlay").getAsBoolean() : null;
            store.savePlayerSettings(curSet.settingsVersion, mode, java.util.Collections.emptyMap(),
                    imgDur, dispMode, transDur, autoPlay, welDur, ndiDur);
        }
        configurationChanged();
        JsonObject out = new JsonObject();
        out.addProperty("ok", true);
        out.addProperty("itemCount", nextItems.size());
        return out;
    }

    @Override public JsonObject clusterSyncAll(JsonObject req) throws Routes.Failure {
        boolean gcUnused = req != null && req.has("gcUnused") && req.get("gcUnused").getAsBoolean();
        java.util.List<String> targetHosts = new ArrayList<>();
        if (req != null && req.has("hosts") && req.get("hosts").isJsonArray()) {
            JsonArray arr = req.getAsJsonArray("hosts");
            for (int i = 0; i < arr.size(); i++) {
                String h = arr.get(i).getAsString().trim();
                if (!h.isEmpty() && !isLocalPeer(h)) targetHosts.add(h);
            }
        }
        if (targetHosts.isEmpty()) {
            for (LanDiscoveryManager.Peer p : discoveredPeers()) {
                if (p != null && !p.self && p.primaryIp != null && !p.primaryIp.isEmpty()) {
                    targetHosts.add(p.primaryIp);
                }
            }
        }

        MediaPlaylistStore.PlaybackSnapshot snap;
        Map<String, MediaPlaylistStore.MediaRecord> mediaById = new HashMap<>();
        java.util.List<MediaPlaylistStore.MediaRecord> allLocalMedia;
        try {
            snap = store.readPlaybackConfig();
            allLocalMedia = store.media();
            for (MediaPlaylistStore.MediaRecord r : allLocalMedia) mediaById.put(r.mediaId, r);
        } catch (IOException e) {
            throw new Routes.Failure(503, "store_unavailable", "Cannot read local playlist for cluster sync.");
        }

        JsonObject stJson = new JsonObject();
        stJson.addProperty("repeatMode", MediaPlaylistStore.modeName(snap.settings.repeatMode));
        stJson.addProperty("imageDurationMs", snap.settings.imageDurationMs);
        stJson.addProperty("welcomeDurationMs", snap.settings.welcomeDurationMs);
        stJson.addProperty("ndiDurationMs", snap.settings.ndiDurationMs);
        stJson.addProperty("displayMode", androidmediaplayer.playlist.DevicePlayerSettingsStore.displayModeName(snap.settings.displayMode));
        stJson.addProperty("transitionDurationMs", snap.settings.transitionDurationMs);
        stJson.addProperty("autoPlay", snap.settings.autoPlay);

        int succeeded = 0, totalTransferred = 0, totalSkipped = 0, totalDeleted = 0;
        long totalFreedBytes = 0L;
        JsonArray results = new JsonArray();
        for (String host : targetHosts) {
            JsonObject r = new JsonObject();
            r.addProperty("host", host);
            int hostTx = 0, hostSkip = 0, hostDel = 0;
            long hostFreed = 0L;
            try {
                JsonObject remoteList = ClusterProjectionChannel.callPeer(host, "MEDIA_LIST", "", null, 5000);
                java.util.Set<String> remoteShas = new java.util.HashSet<>();
                if (remoteList != null && remoteList.has("items") && remoteList.get("items").isJsonArray()) {
                    JsonArray rArr = remoteList.getAsJsonArray("items");
                    for (int i = 0; i < rArr.size(); i++) {
                        JsonObject ro = rArr.get(i).getAsJsonObject();
                        if (ro.has("sha256")) remoteShas.add(ro.get("sha256").getAsString().toLowerCase(java.util.Locale.ROOT));
                    }
                }
                // Build per-host playlist spec & required media list (honoring pre-sliced super-4K slice groups!)
                JsonObject hostPlSpec = new JsonObject();
                JsonArray hostPlItems = new JsonArray();
                LinkedHashMap<String, MediaPlaylistStore.MediaRecord> hostRequired = new LinkedHashMap<>();
                java.util.Set<String> keepShas = new java.util.HashSet<>();
                for (MediaPlaylistStore.MediaRecord lr : allLocalMedia) {
                    if (lr.sha256 != null && !lr.sha256.isEmpty()) {
                        JsonObject hostSlice = findSliceForHost(lr.sha256, host);
                        if (hostSlice != null && hostSlice.has("sha256")) {
                            keepShas.add(hostSlice.get("sha256").getAsString().toLowerCase(java.util.Locale.ROOT));
                        } else {
                            keepShas.add(lr.sha256.toLowerCase(java.util.Locale.ROOT));
                        }
                    }
                }
                for (MediaPlaylistStore.Item it : snap.playlist.items) {
                    MediaPlaylistStore.MediaRecord rec = mediaById.get(it.mediaId);
                    if (rec == null) continue;
                    JsonObject hostSlice = findSliceForHost(rec.sha256, host);
                    JsonObject o = new JsonObject();
                    o.addProperty("entryId", it.entryId);
                    if (hostSlice != null && hostSlice.has("sha256")) {
                        String sliceSha = hostSlice.get("sha256").getAsString();
                        String sliceName = hostSlice.has("name") ? hostSlice.get("name").getAsString() : rec.displayName;
                        o.addProperty("sha256", sliceSha);
                        o.addProperty("name", sliceName);
                        keepShas.add(sliceSha.toLowerCase(java.util.Locale.ROOT));
                        hostSkip++;
                    } else {
                        o.addProperty("sha256", rec.sha256);
                        o.addProperty("name", rec.displayName);
                        hostRequired.put(rec.mediaId, rec);
                    }
                    hostPlItems.add(o);
                }
                hostPlSpec.add("items", hostPlItems);
                hostPlSpec.add("settings", stJson);

                for (MediaPlaylistStore.MediaRecord rec : hostRequired.values()) {
                    if (rec.sha256 != null && remoteShas.contains(rec.sha256.toLowerCase(java.util.Locale.ROOT))) {
                        hostSkip++;
                        continue;
                    }
                    try (MediaPlaylistStore.MediaHold hold = store.holdMedia(rec.mediaId);
                         java.io.FileInputStream fis = new java.io.FileInputStream(hold.file)) {
                        JsonObject meta = new JsonObject();
                        meta.addProperty("name", rec.displayName);
                        meta.addProperty("sha256", rec.sha256);
                        meta.addProperty("mediaKind", rec.media.name());
                        ClusterProjectionChannel.streamMediaToPeer(host, meta, fis, hold.file.length(), 180_000);
                        hostTx++;
                    }
                }
                ClusterProjectionChannel.callPeer(host, "PLAYLIST_SYNC", hostPlSpec.toString(), null, 8000);
                // Keep slave screenRotation aligned with Master
                JsonObject rotPatch = new JsonObject();
                rotPatch.addProperty("screenRotation", projectionConfig.screenRotation);
                try { ClusterProjectionChannel.callPeer(host, "PUT", rotPatch.toString(), null, 3500); }
                catch (IOException ignored) { }

                if (gcUnused) {
                    JsonObject gcSpec = new JsonObject();
                    JsonArray keepArr = new JsonArray();
                    for (String ks : keepShas) keepArr.add(ks);
                    gcSpec.add("keepShas", keepArr);
                    try {
                        JsonObject gcRes = ClusterProjectionChannel.callPeer(host, "MEDIA_GC", gcSpec.toString(), null, 15_000);
                        if (gcRes != null && gcRes.has("deletedFiles")) hostDel = gcRes.get("deletedFiles").getAsInt();
                        if (gcRes != null && gcRes.has("freedBytes")) hostFreed = gcRes.get("freedBytes").getAsLong();
                    } catch (IOException ignored) { }
                }
                r.addProperty("ok", true);
                r.addProperty("transferred", hostTx);
                r.addProperty("skipped", hostSkip);
                r.addProperty("deletedFiles", hostDel);
                r.addProperty("freedBytes", hostFreed);
                succeeded++;
                totalTransferred += hostTx;
                totalSkipped += hostSkip;
                totalDeleted += hostDel;
                totalFreedBytes += hostFreed;
            } catch (Exception ex) {
                r.addProperty("ok", false);
                r.addProperty("message", ex.getMessage() != null ? ex.getMessage() : "Sync failed");
            }
            results.add(r);
        }

        JsonObject out = new JsonObject();
        out.addProperty("ok", true);
        out.addProperty("hostsAttempted", targetHosts.size());
        out.addProperty("hostsSucceeded", succeeded);
        out.addProperty("transferredFiles", totalTransferred);
        out.addProperty("skippedFiles", totalSkipped);
        out.addProperty("deletedFiles", totalDeleted);
        out.addProperty("freedBytes", totalFreedBytes);
        out.add("results", results);
        return out;
    }

    @Override public JsonObject clusterPushMedia(String host, String filename, String kind, long length, java.io.InputStream body) throws IOException, Routes.Failure {
        return clusterPushMedia(host, filename, kind, null, null, false, length, body);
    }

    @Override public JsonObject clusterPushMedia(String host, String filename, String kind,
                                                 String sliceGroup, String origName, boolean preSliced,
                                                 long length, java.io.InputStream body) throws IOException, Routes.Failure {
        String cleanGroup = (sliceGroup != null) ? sliceGroup.trim() : "";
        String cleanOrig = (origName != null && !origName.trim().isEmpty()) ? origName.trim() : filename;
        if (isLocalPeer(host)) {
            PlaylistPolicy.Media m = "image".equalsIgnoreCase(kind) ? PlaylistPolicy.Media.STILL_IMAGE : PlaylistPolicy.Media.VIDEO;
            String importName = !cleanGroup.isEmpty() ? cleanOrig : filename;
            MediaPlaylistStore.MediaRecord rec = (m == PlaylistPolicy.Media.STILL_IMAGE)
                    ? store.importImage(body, length, importName, imageValidator)
                    : store.importMedia(body, length, importName, m);
            if (preSliced || !cleanGroup.isEmpty()) {
                markShaPreSliced(rec.sha256);
                if (!cleanGroup.isEmpty()) {
                    recordSliceGroupEntry(cleanGroup, "local", rec.sha256, rec.displayName, true);
                }
            }
            JsonObject out = new JsonObject();
            out.addProperty("ok", true);
            out.addProperty("host", "local");
            out.addProperty("mediaId", rec.mediaId);
            out.addProperty("name", rec.displayName);
            out.addProperty("sha256", rec.sha256);
            return out;
        }
        JsonObject meta = new JsonObject();
        meta.addProperty("name", filename);
        meta.addProperty("mediaKind", "image".equalsIgnoreCase(kind) ? "STILL_IMAGE" : "VIDEO");
        if (preSliced || !cleanGroup.isEmpty()) meta.addProperty("preSliced", true);
        JsonObject res = ClusterProjectionChannel.streamMediaToPeer(host, meta, body, length, 180_000);
        res.addProperty("host", host);
        if (!cleanGroup.isEmpty() && res.has("sha256")) {
            recordSliceGroupEntry(cleanGroup, host, res.get("sha256").getAsString(), filename, false);
        }
        return res;
    }

    java.util.List<LanDiscoveryManager.Peer> discoveredPeers() {
        return discovery.listDevices();
    }

    void probeCluster() {
        discovery.probeNow();
    }

    @Override public JsonObject networkStatus() {
        return emergencyAp.statusJson();
    }

    @Override public JsonObject networkUpdateAp(Boolean enabled, Boolean autoEnabled, String ssid, String password) throws Routes.Failure {
        try {
            return emergencyAp.updateAp(enabled, autoEnabled, ssid, password);
        } catch (IOException e) {
            throw new Routes.Failure(500, "ap_config_failed", "Failed to save emergency AP config.");
        }
    }

    @Override public JsonObject networkWifiScan() {
        java.util.List<NetworkSetupManager.WifiEntry> list = NetworkSetupManager.scanWifi(appContext, true);
        JsonObject out = new JsonObject();
        JsonArray arr = new JsonArray();
        for (NetworkSetupManager.WifiEntry w : list) {
            JsonObject o = new JsonObject();
            o.addProperty("ssid", w.ssid);
            o.addProperty("rssi", w.rssi);
            o.addProperty("bars", w.signalBars());
            o.addProperty("security", w.security);
            o.addProperty("connected", w.connected);
            arr.add(o);
        }
        out.add("networks", arr);
        return out;
    }

    @Override public JsonObject networkWifiConnect(String ssid, String security, String password) {
        if (emergencyAp.isApActive()) emergencyAp.stopAp();
        String msg = NetworkSetupManager.connectWifi(appContext, ssid, security, password);
        JsonObject out = emergencyAp.statusJson();
        out.addProperty("message", msg);
        return out;
    }

    EmergencyApManager emergencyApManager() {
        return emergencyAp;
    }

    @Override public JsonObject systemHealth() {
        int[] disp = currentDisplaySize();
        return DeviceSystemManager.healthJson(appContext, disp[0], disp[1]);
    }

    @Override public JsonObject systemExportConfig() throws Routes.Failure {
        try {
            JsonObject bundle = new JsonObject();
            bundle.addProperty("format", "zhibo-config-v1");
            bundle.addProperty("exportedAtMs", System.currentTimeMillis());
            bundle.addProperty("appVersion", BuildConfig.VERSION_NAME);

            androidmediaplayer.playlist.DevicePlayerSettingsStore.Snapshot ps = store.readPlayerSettings();
            JsonObject pObj = new JsonObject();
            pObj.addProperty("repeatMode", MediaPlaylistStore.modeName(ps.repeatMode));
            pObj.addProperty("imageDurationMs", ps.imageDurationMs);
            pObj.addProperty("displayMode", androidmediaplayer.playlist.DevicePlayerSettingsStore.displayModeName(ps.displayMode));
            pObj.addProperty("transitionDurationMs", ps.transitionDurationMs);
            pObj.addProperty("autoPlay", ps.autoPlay);
            bundle.add("playerSettings", pObj);

            MultiBoxSync.Status st = currentSyncStatus();
            JsonObject sObj = new JsonObject();
            sObj.addProperty("role", st.role);
            sObj.addProperty("groupId", st.groupId);
            sObj.addProperty("masterHost", st.masterHost != null ? st.masterHost : "");
            bundle.add("sync", sObj);

            JsonObject cStatus = cast.statusJson();
            JsonObject cObj = new JsonObject();
            cObj.addProperty("deviceName", cStatus.get("deviceName").getAsString());
            cObj.addProperty("airplayEnabled", cStatus.get("airplayEnabled").getAsBoolean());
            cObj.addProperty("miracastEnabled", cStatus.get("miracastEnabled").getAsBoolean());
            cObj.addProperty("dlnaEnabled", cStatus.get("dlnaEnabled").getAsBoolean());
            bundle.add("cast", cObj);

            JsonObject apObj = new JsonObject();
            apObj.addProperty("autoEnabled", emergencyAp.isAutoEnabled());
            apObj.addProperty("ssid", emergencyAp.getSsid());
            apObj.addProperty("password", emergencyAp.getPassword());
            bundle.add("emergencyAp", apObj);
            synchronized (projectionConfig) {
                bundle.add("projection", projectionConfig.toJson());
            }
            return bundle;
        } catch (IOException e) {
            throw new Routes.Failure(500, "export_failed", "Failed to export device configuration.");
        }
    }

    @Override public JsonObject systemImportConfig(JsonObject bundle) throws Routes.Failure {
        if (bundle == null || !bundle.has("format") || !"zhibo-config-v1".equals(bundle.get("format").getAsString())) {
            throw new Routes.Failure(400, "invalid_config_bundle", "不支持的配置文件格式，请使用智播系统导出的 JSON 配置。");
        }
        try {
            if (bundle.has("playerSettings") && bundle.get("playerSettings").isJsonObject()) {
                JsonObject p = bundle.getAsJsonObject("playerSettings");
                androidmediaplayer.playlist.DevicePlayerSettingsStore.Snapshot cur = store.readPlayerSettings();
                String repeatMode = p.has("repeatMode") ? p.get("repeatMode").getAsString() : MediaPlaylistStore.modeName(cur.repeatMode);
                // Avoid carrying over custom entry IDs from another device's playlist
                if ("custom".equalsIgnoreCase(repeatMode)) repeatMode = "list_loop";
                int imgMs = p.has("imageDurationMs") ? p.get("imageDurationMs").getAsInt() : cur.imageDurationMs;
                String disp = p.has("displayMode") ? p.get("displayMode").getAsString()
                        : androidmediaplayer.playlist.DevicePlayerSettingsStore.displayModeName(cur.displayMode);
                int transMs = p.has("transitionDurationMs") ? p.get("transitionDurationMs").getAsInt() : cur.transitionDurationMs;
                boolean autoPlay = p.has("autoPlay") ? p.get("autoPlay").getAsBoolean() : cur.autoPlay;
                store.savePlayerSettings(cur.settingsVersion, MediaPlaylistStore.parseMode(repeatMode),
                        java.util.Collections.emptyMap(), imgMs,
                        androidmediaplayer.playlist.DevicePlayerSettingsStore.parseDisplayMode(disp), transMs, autoPlay);
                configurationChanged();
            }
            if (bundle.has("sync") && bundle.get("sync").isJsonObject()) {
                JsonObject s = bundle.getAsJsonObject("sync");
                String role = s.has("role") ? s.get("role").getAsString() : "standalone";
                int groupId = s.has("groupId") ? s.get("groupId").getAsInt() : 1;
                String masterHost = s.has("masterHost") ? s.get("masterHost").getAsString() : "";
                updateSync(role, groupId, masterHost);
            }
            if (bundle.has("cast") && bundle.get("cast").isJsonObject()) {
                JsonObject c = bundle.getAsJsonObject("cast");
                String name = c.has("deviceName") ? c.get("deviceName").getAsString() : null;
                Boolean ap = c.has("airplayEnabled") ? c.get("airplayEnabled").getAsBoolean() : null;
                Boolean mc = c.has("miracastEnabled") ? c.get("miracastEnabled").getAsBoolean() : null;
                Boolean dl = c.has("dlnaEnabled") ? c.get("dlnaEnabled").getAsBoolean() : null;
                int[] disp = currentDisplaySize();
                cast.updateConfig(name, ap, mc, dl, disp[0], disp[1]);
            }
            if (bundle.has("emergencyAp") && bundle.get("emergencyAp").isJsonObject()) {
                JsonObject a = bundle.getAsJsonObject("emergencyAp");
                Boolean auto = a.has("autoEnabled") ? a.get("autoEnabled").getAsBoolean() : null;
                String ssid = a.has("ssid") ? a.get("ssid").getAsString() : null;
                String pwd = a.has("password") ? a.get("password").getAsString() : null;
                emergencyAp.updateAp(null, auto, ssid, pwd);
            }
            if (bundle.has("projection") && bundle.get("projection").isJsonObject()) {
                projectionUpdate(null, bundle.getAsJsonObject("projection"));
            }
            JsonObject res = new JsonObject();
            res.addProperty("imported", true);
            res.addProperty("message", "配置已成功克隆并应用到本机。");
            return res;
        } catch (IllegalArgumentException | IOException e) {
            throw new Routes.Failure(400, "import_failed", "导入配置失败：" + e.getMessage());
        }
    }

    @Override public JsonObject systemUpgradeApk(long length, java.io.InputStream body) throws IOException, Routes.Failure {
        try {
            return DeviceSystemManager.stageAndInstallApk(appContext, length, body);
        } catch (IOException e) {
            throw new Routes.Failure(400, "upgrade_failed", e.getMessage());
        }
    }

    @Override public long systemEstimateFullBackupBytes() {
        return store.estimateFullBackupBytes();
    }

    @Override public void systemExportFullBackup(java.io.OutputStream out) throws IOException, Routes.Failure {
        JsonObject cfg = systemExportConfig();
        byte[] cfgBytes = cfg.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        store.exportFullZip(out, cfgBytes);
    }

    @Override public JsonObject systemRestoreBackup(long length, java.io.InputStream body) throws IOException, Routes.Failure {
        java.io.PushbackInputStream pb = new java.io.PushbackInputStream(body, 8);
        byte[] head = new byte[4];
        int n = pb.read(head);
        if (n <= 0) throw new Routes.Failure(400, "empty_backup", "备份文件为空。");
        pb.unread(head, 0, n);

        boolean isZip = n >= 4 && head[0] == 0x50 && head[1] == 0x4B && head[2] == 0x03 && head[3] == 0x04;
        if (isZip) {
            synchronized (lock) {
                if (!closed) stopActive(0, "Restoring full backup.");
            }
            try { Thread.sleep(250L); } catch (InterruptedException ignored) { }
            try {
                String embeddedCfg = store.restoreFromFullZip(pb);
                if (embeddedCfg != null && !embeddedCfg.trim().isEmpty()) {
                    try {
                        JsonObject bundle = com.google.gson.JsonParser.parseString(embeddedCfg).getAsJsonObject();
                        if (bundle.has("sync") && bundle.get("sync").isJsonObject()) {
                            JsonObject s = bundle.getAsJsonObject("sync");
                            updateSync(s.has("role") ? s.get("role").getAsString() : "standalone",
                                    s.has("groupId") ? s.get("groupId").getAsInt() : 1,
                                    s.has("masterHost") ? s.get("masterHost").getAsString() : "");
                        }
                        if (bundle.has("cast") && bundle.get("cast").isJsonObject()) {
                            JsonObject c = bundle.getAsJsonObject("cast");
                            int[] disp = currentDisplaySize();
                            cast.updateConfig(
                                    c.has("deviceName") ? c.get("deviceName").getAsString() : null,
                                    c.has("airplayEnabled") ? c.get("airplayEnabled").getAsBoolean() : null,
                                    c.has("miracastEnabled") ? c.get("miracastEnabled").getAsBoolean() : null,
                                    c.has("dlnaEnabled") ? c.get("dlnaEnabled").getAsBoolean() : null,
                                    disp[0], disp[1]);
                        }
                        if (bundle.has("emergencyAp") && bundle.get("emergencyAp").isJsonObject()) {
                            JsonObject a = bundle.getAsJsonObject("emergencyAp");
                            emergencyAp.updateAp(null,
                                    a.has("autoEnabled") ? a.get("autoEnabled").getAsBoolean() : null,
                                    a.has("ssid") ? a.get("ssid").getAsString() : null,
                                    a.has("password") ? a.get("password").getAsString() : null);
                        }
                    } catch (RuntimeException | IOException ignored) { }
                }
                synchronized (lock) {
                    cachedPlaylistVersion = -1L;
                    playlistIndexCache = java.util.Collections.emptyMap();
                    targetEntry = null;
                    committedEntry = null;
                    committedPlayId = 0;
                    history.clear();
                }
                configurationChanged();
                DeviceSystemManager.scheduleReboot(appContext);
                JsonObject res = new JsonObject();
                res.addProperty("restored", true);
                res.addProperty("rebooting", true);
                res.addProperty("mode", "full");
                res.addProperty("message", "全量备份已恢复，设备正在重启以生效（约 30 秒后恢复）…");
                return res;
            } catch (IOException e) {
                throw new Routes.Failure(400, "restore_failed", "全量恢复失败：" + e.getMessage());
            }
        } else {
            java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int r;
            while ((r = pb.read(buf)) != -1) {
                if (baos.size() + r > 512 * 1024) {
                    throw new Routes.Failure(400, "invalid_backup", "基础备份文件过大或格式无效。");
                }
                baos.write(buf, 0, r);
            }
            try {
                JsonObject bundle = com.google.gson.JsonParser.parseString(
                        new String(baos.toByteArray(), java.nio.charset.StandardCharsets.UTF_8)).getAsJsonObject();
                JsonObject res = systemImportConfig(bundle);
                DeviceSystemManager.scheduleReboot(appContext);
                res.addProperty("restored", true);
                res.addProperty("rebooting", true);
                res.addProperty("mode", "basic");
                res.addProperty("message", "基础备份已恢复，设备正在重启以生效（约 30 秒后恢复）…");
                return res;
            } catch (RuntimeException e) {
                throw new Routes.Failure(400, "invalid_backup", "无法识别的备份文件，请选择基础备份 (.json) 或全量备份 (.zip)。");
            }
        }
    }

    @Override public JsonObject systemReset() throws Routes.Failure {
        synchronized (lock) {
            if (!closed) {
                stopActive(0, "Factory reset.");
                cachedPlaylistVersion = -1L;
                playlistIndexCache = java.util.Collections.emptyMap();
                targetEntry = null;
                committedEntry = null;
                committedPlayId = 0;
                history.clear();
            }
        }
        try { Thread.sleep(250L); } catch (InterruptedException ignored) { }
        try {
            store.resetAll();
            updateSync("standalone", 1, "");
            int[] disp = currentDisplaySize();
            cast.updateConfig("智播系统", true, true, true, disp[0], disp[1]);
            emergencyAp.updateAp(false, true, null, null);
            try { projectionClearScalable(null); } catch (Routes.Failure ignored) { }
            try { projectionClearMask(null); } catch (Routes.Failure ignored) { }
            try { projectionReset(null); } catch (Routes.Failure ignored) { }
            configurationChanged();
            DeviceSystemManager.scheduleReboot(appContext);
            JsonObject res = new JsonObject();
            res.addProperty("reset", true);
            res.addProperty("rebooting", true);
            res.addProperty("message", "设备已重置，正在重启（约 30 秒后恢复）…");
            return res;
        } catch (IOException e) {
            throw new Routes.Failure(500, "reset_failed", "重置失败：" + e.getMessage());
        }
    }

    @Override public JsonObject systemReboot() {
        return DeviceSystemManager.scheduleReboot(appContext);
    }

    private static boolean isLocalPeer(String peerHost) {
        return peerHost == null || peerHost.trim().isEmpty() || "local".equalsIgnoreCase(peerHost.trim());
    }

    @Override public JsonObject projectionStatus(String peerHost) throws Routes.Failure {
        if (!isLocalPeer(peerHost)) {
            try {
                return ClusterProjectionChannel.callPeer(peerHost, "GET", "", null, 4000);
            } catch (IOException e) {
                throw new Routes.Failure(502, "peer_unreachable", "无法连接设备 " + peerHost + "：" + e.getMessage());
            }
        }
        synchronized (projectionConfig) {
            return projectionConfig.toJson();
        }
    }

    @Override public JsonObject projectionUpdate(String peerHost, JsonObject patch) throws Routes.Failure {
        if (!isLocalPeer(peerHost)) {
            try {
                return ClusterProjectionChannel.callPeer(peerHost, "PUT", patch != null ? patch.toString() : "{}", null, 4000);
            } catch (IOException e) {
                throw new Routes.Failure(502, "peer_unreachable", "下发参数到 " + peerHost + " 失败：" + e.getMessage());
            }
        }
        ProjectionConfig snapshot;
        synchronized (projectionConfig) {
            projectionConfig.applyPatch(patch);
            snapshot = projectionConfig.copy();
        }
        // Push to GPU immediately (<1ms) and debounce eMMC flash persistence on background thread.
        notifyProjectionListener(snapshot);
        projectionSaveHandler.removeCallbacks(projectionSaveTask);
        projectionSaveHandler.postDelayed(projectionSaveTask, 350L);
        return snapshot.toJson();
    }

    @Override public JsonObject projectionReset(String peerHost) throws Routes.Failure {
        if (!isLocalPeer(peerHost)) {
            try {
                return ClusterProjectionChannel.callPeer(peerHost, "RESET", "", null, 4000);
            } catch (IOException e) {
                throw new Routes.Failure(502, "peer_unreachable", "重置设备 " + peerHost + " 失败：" + e.getMessage());
            }
        }
        ProjectionConfig fresh = new ProjectionConfig();
        ProjectionConfig snapshot;
        synchronized (projectionConfig) {
            boolean keepScalable = projectionConfig.scalableLoaded && scalableLut != null;
            String keepName = projectionConfig.scalableName;
            int keepW = projectionConfig.scalableWidth;
            int keepH = projectionConfig.scalableHeight;
            projectionConfig.applyPatch(fresh.toJson());
            projectionConfig.scalableLoaded = keepScalable;
            projectionConfig.scalableName = keepScalable ? keepName : "";
            projectionConfig.scalableWidth = keepScalable ? keepW : 0;
            projectionConfig.scalableHeight = keepScalable ? keepH : 0;
            try {
                projectionConfig.save(projectionFile);
            } catch (IOException e) {
                throw new Routes.Failure(500, "projection_save_failed", "Failed to reset projection settings.");
            }
            snapshot = projectionConfig.copy();
        }
        notifyProjectionListener(snapshot);
        return snapshot.toJson();
    }

    @Override public JsonObject projectionUploadScalable(String peerHost, String filename, long length, java.io.InputStream body) throws IOException, Routes.Failure {
        if (!isLocalPeer(peerHost)) {
            byte[] raw = ClusterProjectionChannel.readStreamBounded(body, 160L * 1024L * 1024L);
            try {
                return ClusterProjectionChannel.callPeer(peerHost, "SCALABLE_PUT", filename, raw, 60_000);
            } catch (IOException e) {
                throw new Routes.Failure(502, "peer_unreachable", "下发融合文件到 " + peerHost + " 失败：" + e.getMessage());
            }
        }
        int[] disp = currentDisplaySize();
        java.io.BufferedInputStream bis = new java.io.BufferedInputStream(body, 65536);
        bis.mark(65536);
        // Check if this is a 智播系统 exported file carrying editable grid metadata on line 1
        java.io.ByteArrayOutputStream firstLineBuf = new java.io.ByteArrayOutputStream(256);
        int ch;
        while ((ch = bis.read()) != -1 && ch != '\n' && firstLineBuf.size() < 60000) {
            if (ch != '\r') firstLineBuf.write(ch);
        }
        String firstLine = new String(firstLineBuf.toByteArray(), java.nio.charset.StandardCharsets.UTF_8).trim();
        if (firstLine.startsWith(ScalableMeshParser.ZHIBO_HEADER_PREFIX)) {
            String jsonPart = firstLine.substring(ScalableMeshParser.ZHIBO_HEADER_PREFIX.length()).trim();
            try {
                JsonObject restored = com.google.gson.JsonParser.parseString(jsonPart).getAsJsonObject();
                restored.addProperty("mode", "grid");
                restored.addProperty("enabled", true);
                return projectionUpdate(null, restored);
            } catch (RuntimeException ignored) { }
        }
        bis.reset();

        ScalableMeshParser.LutData lut;
        try {
            lut = ScalableMeshParser.parse(bis, disp[0], disp[1]);
        } catch (IOException | RuntimeException e) {
            throw new Routes.Failure(400, "invalid_scalable_file", "融合文件解析失败：" + e.getMessage());
        }
        try {
            ScalableMeshParser.saveBinary(scalableLutFile, lut);
        } catch (IOException e) {
            throw new Routes.Failure(500, "scalable_save_failed", "保存融合数据失败：" + e.getMessage());
        }
        String cleanName = (filename == null || filename.trim().isEmpty()) ? "scalable.ol" : filename.trim();
        if (cleanName.length() > 120) cleanName = cleanName.substring(0, 120);
        ProjectionConfig snapshot;
        synchronized (projectionConfig) {
            this.scalableLut = lut;
            projectionConfig.scalableLoaded = true;
            projectionConfig.scalableName = cleanName;
            projectionConfig.scalableWidth = lut.width;
            projectionConfig.scalableHeight = lut.height;
            projectionConfig.mode = "scalable";
            projectionConfig.enabled = true;
            try {
                projectionConfig.save(projectionFile);
            } catch (IOException e) {
                throw new Routes.Failure(500, "projection_save_failed", "保存融合配置失败：" + e.getMessage());
            }
            snapshot = projectionConfig.copy();
        }
        notifyScalableLutListener(lut);
        notifyProjectionListener(snapshot);
        JsonObject out = snapshot.toJson();
        out.addProperty("validPoints", lut.validPoints);
        return out;
    }

    @Override public JsonObject projectionClearScalable(String peerHost) throws Routes.Failure {
        if (!isLocalPeer(peerHost)) {
            try {
                return ClusterProjectionChannel.callPeer(peerHost, "SCALABLE_DEL", "", null, 4000);
            } catch (IOException e) {
                throw new Routes.Failure(502, "peer_unreachable", "清除设备 " + peerHost + " 融合文件失败：" + e.getMessage());
            }
        }
        if (scalableLutFile.exists()) scalableLutFile.delete();
        ProjectionConfig snapshot;
        synchronized (projectionConfig) {
            this.scalableLut = null;
            projectionConfig.scalableLoaded = false;
            projectionConfig.scalableName = "";
            projectionConfig.scalableWidth = 0;
            projectionConfig.scalableHeight = 0;
            if ("scalable".equals(projectionConfig.mode)) projectionConfig.mode = "grid";
            try {
                projectionConfig.save(projectionFile);
            } catch (IOException e) {
                throw new Routes.Failure(500, "projection_save_failed", "保存融合配置失败：" + e.getMessage());
            }
            snapshot = projectionConfig.copy();
        }
        notifyScalableLutListener(null);
        notifyProjectionListener(snapshot);
        return snapshot.toJson();
    }

    @Override public JsonObject projectionUploadMask(String peerHost, String filename, long length, java.io.InputStream body) throws IOException, Routes.Failure {
        byte[] raw = ClusterProjectionChannel.readStreamBounded(body, 32L * 1024L * 1024L);
        if (!isLocalPeer(peerHost)) {
            try {
                return ClusterProjectionChannel.callPeer(peerHost, "MASK_PUT", filename, raw, 20_000);
            } catch (IOException e) {
                throw new Routes.Failure(502, "peer_unreachable", "下发遮罩图到 " + peerHost + " 失败：" + e.getMessage());
            }
        }
        android.graphics.Bitmap bmp = android.graphics.BitmapFactory.decodeByteArray(raw, 0, raw.length);
        if (bmp == null || bmp.getWidth() < 2 || bmp.getHeight() < 2) {
            throw new Routes.Failure(400, "invalid_mask_image", "无法解析遮罩图片，请上传有效的 PNG/JPG 图片。");
        }
        try (java.io.FileOutputStream fos = new java.io.FileOutputStream(projectionMaskFile)) {
            bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, fos);
        } catch (IOException e) {
            throw new Routes.Failure(500, "mask_save_failed", "保存遮罩图失败：" + e.getMessage());
        }
        String cleanName = (filename == null || filename.trim().isEmpty()) ? "mask.png" : filename.trim();
        if (cleanName.length() > 120) cleanName = cleanName.substring(0, 120);
        ProjectionConfig snapshot;
        synchronized (projectionConfig) {
            this.projectionMaskBitmap = bmp;
            projectionConfig.maskLoaded = true;
            projectionConfig.maskName = cleanName;
            projectionConfig.enabled = true;
            try {
                projectionConfig.save(projectionFile);
            } catch (IOException e) {
                throw new Routes.Failure(500, "projection_save_failed", "保存融合配置失败：" + e.getMessage());
            }
            snapshot = projectionConfig.copy();
        }
        notifyProjectionMaskListener(bmp);
        notifyProjectionListener(snapshot);
        return snapshot.toJson();
    }

    @Override public JsonObject projectionClearMask(String peerHost) throws Routes.Failure {
        if (!isLocalPeer(peerHost)) {
            try {
                return ClusterProjectionChannel.callPeer(peerHost, "MASK_DEL", "", null, 4000);
            } catch (IOException e) {
                throw new Routes.Failure(502, "peer_unreachable", "清除设备 " + peerHost + " 遮罩图失败：" + e.getMessage());
            }
        }
        if (projectionMaskFile.exists()) projectionMaskFile.delete();
        ProjectionConfig snapshot;
        synchronized (projectionConfig) {
            this.projectionMaskBitmap = null;
            projectionConfig.maskLoaded = false;
            projectionConfig.maskName = "";
            try {
                projectionConfig.save(projectionFile);
            } catch (IOException e) {
                throw new Routes.Failure(500, "projection_save_failed", "保存融合配置失败：" + e.getMessage());
            }
            snapshot = projectionConfig.copy();
        }
        notifyProjectionMaskListener(null);
        notifyProjectionListener(snapshot);
        return snapshot.toJson();
    }

    @Override public void projectionExportFile(String peerHost, java.io.OutputStream out) throws IOException, Routes.Failure {
        ProjectionConfig snap;
        ScalableMeshParser.LutData lutSnap = null;
        if (!isLocalPeer(peerHost)) {
            JsonObject remote = projectionStatus(peerHost);
            snap = new ProjectionConfig();
            snap.applyPatch(remote);
        } else {
            synchronized (projectionConfig) {
                snap = projectionConfig.copy();
                lutSnap = this.scalableLut;
            }
        }
        int[] disp = currentDisplaySize();
        ScalableMeshParser.exportScalableText(snap, lutSnap, disp[0], disp[1], out);
    }

    @Override public JsonObject projectionCluster() {
        discovery.probeNow();
        MultiBoxSync.Status syncSt = currentSyncStatus();
        JsonObject root = new JsonObject();
        JsonArray nodes = new JsonArray();

        JsonObject selfHealth = handleClusterHealth();
        JsonObject selfNode = new JsonObject();
        selfNode.addProperty("host", "local");
        selfNode.addProperty("isLocal", true);
        selfNode.addProperty("name", cast.deviceName());
        selfNode.addProperty("syncRole", syncSt != null ? syncSt.role : "standalone");
        selfNode.addProperty("groupId", syncSt != null ? syncSt.groupId : 1);
        selfNode.addProperty("online", true);
        copyHealthFields(selfHealth, selfNode);
        nodes.add(selfNode);

        java.util.List<LanDiscoveryManager.Peer> remotePeers = new ArrayList<>();
        for (LanDiscoveryManager.Peer p : discoveredPeers()) {
            if (p == null || p.self || p.primaryIp == null || p.primaryIp.isEmpty()) continue;
            remotePeers.add(p);
        }
        Map<String, JsonObject> peerHealthMap = new java.util.concurrent.ConcurrentHashMap<>();
        if (!remotePeers.isEmpty()) {
            java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(Math.min(8, remotePeers.size()));
            java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(remotePeers.size());
            for (LanDiscoveryManager.Peer p : remotePeers) {
                pool.execute(() -> {
                    try {
                        JsonObject h = ClusterProjectionChannel.callPeer(p.primaryIp, "HEALTH", "", null, 1200);
                        if (h != null) peerHealthMap.put(p.primaryIp, h);
                    } catch (IOException ignored) {
                    } finally {
                        latch.countDown();
                    }
                });
            }
            try { latch.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) { }
            pool.shutdownNow();
        }
        for (LanDiscoveryManager.Peer p : remotePeers) {
            JsonObject pn = new JsonObject();
            pn.addProperty("host", p.primaryIp);
            pn.addProperty("isLocal", false);
            pn.addProperty("name", (p.name != null && !p.name.isEmpty()) ? p.name : p.primaryIp);
            pn.addProperty("syncRole", p.syncRole != null ? p.syncRole : "standalone");
            pn.addProperty("groupId", p.syncGroup);
            JsonObject h = peerHealthMap.get(p.primaryIp);
            pn.addProperty("online", h != null);
            if (h != null) copyHealthFields(h, pn);
            nodes.add(pn);
        }
        root.add("nodes", nodes);
        synchronized (clusterMetaLock) {
            if (wallLayoutConfig != null) {
                root.add("wallLayout", wallLayoutConfig.deepCopy());
            }
        }
        return root;
    }

    @Override public JsonObject projectionGroupLayout(JsonObject req) throws Routes.Failure {
        int totalCols = req.has("totalCols") ? Math.max(1, Math.min(8, req.get("totalCols").getAsInt())) : 2;
        int totalRows = req.has("totalRows") ? Math.max(1, Math.min(8, req.get("totalRows").getAsInt())) : 1;
        boolean blendEnabled = !req.has("blendEnabled") || req.get("blendEnabled").getAsBoolean();
        String overlapUnit = (req.has("overlapUnit") && req.get("overlapUnit").isJsonPrimitive()
                && "px".equalsIgnoreCase(req.get("overlapUnit").getAsString().trim())) ? "px" : "percent";
        float defaultOvX = req.has("overlapX") ? Math.max(0f, Math.min(0.45f, req.get("overlapX").getAsFloat())) : 0.15f;
        float defaultOvY = req.has("overlapY") ? Math.max(0f, Math.min(0.45f, req.get("overlapY").getAsFloat())) : 0.15f;
        boolean autoSlice = !req.has("sliceMode") || !"independent".equals(req.get("sliceMode").getAsString());
        boolean linkSync = req.has("linkSync") && req.get("linkSync").getAsBoolean();

        int[] disp = currentDisplaySize();
        int rawW = disp[0] > 0 ? disp[0] : 1920;
        int rawH = disp[1] > 0 ? disp[1] : 1080;
        int baseOutW = Math.max(rawW, rawH);
        int baseOutH = Math.min(rawW, rawH);

        // Unified rotation & resolution across Master and all Slaves
        int unifiedRot = req.has("screenRotation")
                ? ProjectionConfig.normalizeRotation(req.get("screenRotation").getAsInt())
                : projectionConfig.screenRotation;
        int effOutW = (unifiedRot == 90 || unifiedRot == 270) ? baseOutH : baseOutW;
        int effOutH = (unifiedRot == 90 || unifiedRot == 270) ? baseOutW : baseOutH;

        JsonArray assignments = req.has("assignments") && req.get("assignments").isJsonArray()
                ? req.getAsJsonArray("assignments") : new JsonArray();

        int[] colW = new int[totalCols];
        int[] rowH = new int[totalRows];
        java.util.Arrays.fill(colW, effOutW);
        java.util.Arrays.fill(rowH, effOutH);

        // Per-seam horizontal & vertical overlaps (each seam independently controlled in px or %)
        int[] seamOvPxX = new int[Math.max(0, totalCols - 1)];
        int[] seamOvPxY = new int[Math.max(0, totalRows - 1)];
        JsonArray reqSeamsX = (req.has("seamOverlapsX") && req.get("seamOverlapsX").isJsonArray())
                ? req.getAsJsonArray("seamOverlapsX") : null;
        JsonArray reqSeamsY = (req.has("seamOverlapsY") && req.get("seamOverlapsY").isJsonArray())
                ? req.getAsJsonArray("seamOverlapsY") : null;

        for (int s = 0; s < seamOvPxX.length; s++) {
            int maxAllowed = Math.round(Math.min(colW[s], colW[s + 1]) * 0.45f);
            if (!blendEnabled) {
                seamOvPxX[s] = 0;
            } else if (reqSeamsX != null && s < reqSeamsX.size() && reqSeamsX.get(s).isJsonPrimitive()) {
                float val = Math.max(0f, reqSeamsX.get(s).getAsFloat());
                int px = "px".equals(overlapUnit)
                        ? Math.round(val)
                        : Math.round(Math.min(colW[s], colW[s + 1]) * (val > 1f ? val / 100f : val));
                seamOvPxX[s] = Math.max(0, Math.min(maxAllowed, px));
            } else {
                seamOvPxX[s] = Math.max(0, Math.min(maxAllowed, Math.round(Math.min(colW[s], colW[s + 1]) * defaultOvX)));
            }
        }
        for (int s = 0; s < seamOvPxY.length; s++) {
            int maxAllowed = Math.round(Math.min(rowH[s], rowH[s + 1]) * 0.45f);
            if (!blendEnabled) {
                seamOvPxY[s] = 0;
            } else if (reqSeamsY != null && s < reqSeamsY.size() && reqSeamsY.get(s).isJsonPrimitive()) {
                float val = Math.max(0f, reqSeamsY.get(s).getAsFloat());
                int px = "px".equals(overlapUnit)
                        ? Math.round(val)
                        : Math.round(Math.min(rowH[s], rowH[s + 1]) * (val > 1f ? val / 100f : val));
                seamOvPxY[s] = Math.max(0, Math.min(maxAllowed, px));
            } else {
                seamOvPxY[s] = Math.max(0, Math.min(maxAllowed, Math.round(Math.min(rowH[s], rowH[s + 1]) * defaultOvY)));
            }
        }

        int[] colX = new int[totalCols];
        for (int c = 1; c < totalCols; c++) {
            colX[c] = colX[c - 1] + colW[c - 1] - seamOvPxX[c - 1];
        }
        int totalW = colX[totalCols - 1] + colW[totalCols - 1];

        int[] rowY = new int[totalRows];
        for (int r = 1; r < totalRows; r++) {
            rowY[r] = rowY[r - 1] + rowH[r - 1] - seamOvPxY[r - 1];
        }
        int totalH = rowY[totalRows - 1] + rowH[totalRows - 1];

        JsonArray results = new JsonArray();
        MultiBoxSync.Status curSync = currentSyncStatus();
        int syncGroupId = curSync != null ? curSync.groupId : 1;
        String localIp = "";
        for (LanDiscoveryManager.Peer p : discoveredPeers()) {
            if (p != null && p.self && p.primaryIp != null && !p.primaryIp.isEmpty()) {
                localIp = p.primaryIp;
                break;
            }
        }
        if (linkSync && assignments.size() > 1) {
            try { updateSync("master", syncGroupId, ""); } catch (Routes.Failure ignored) { }
        }

        for (int i = 0; i < assignments.size(); i++) {
            JsonObject item = assignments.get(i).getAsJsonObject();
            String host = item.has("host") ? item.get("host").getAsString() : "local";
            int col = item.has("col") ? Math.max(0, Math.min(totalCols - 1, item.get("col").getAsInt())) : 0;
            int row = item.has("row") ? Math.max(0, Math.min(totalRows - 1, item.get("row").getAsInt())) : 0;

            JsonObject patch = new JsonObject();
            if (blendEnabled) patch.addProperty("enabled", true);
            patch.addProperty("screenRotation", unifiedRot);
            patch.addProperty("mode", "grid");
            patch.addProperty("canvasOffsetX", colX[col]);
            patch.addProperty("canvasOffsetY", rowY[row]);
            patch.addProperty("canvasTotalW", totalW);
            patch.addProperty("canvasTotalH", totalH);
            if (autoSlice) {
                patch.addProperty("cropLeft", totalW > 0 ? (colX[col] / (float) totalW) : 0f);
                patch.addProperty("cropRight", totalW > 0 ? ((colX[col] + colW[col]) / (float) totalW) : 1f);
                patch.addProperty("cropTop", totalH > 0 ? (rowY[row] / (float) totalH) : 0f);
                patch.addProperty("cropBottom", totalH > 0 ? ((rowY[row] + rowH[row]) / (float) totalH) : 1f);
            } else {
                patch.addProperty("cropLeft", 0f);
                patch.addProperty("cropRight", 1f);
                patch.addProperty("cropTop", 0f);
                patch.addProperty("cropBottom", 1f);
            }
            patch.addProperty("blendLeft", (blendEnabled && col > 0) ? (seamOvPxX[col - 1] / (float) colW[col]) : 0f);
            patch.addProperty("blendRight", (blendEnabled && col < totalCols - 1) ? (seamOvPxX[col] / (float) colW[col]) : 0f);
            patch.addProperty("blendTop", (blendEnabled && row > 0) ? (seamOvPxY[row - 1] / (float) rowH[row]) : 0f);
            patch.addProperty("blendBottom", (blendEnabled && row < totalRows - 1) ? (seamOvPxY[row] / (float) rowH[row]) : 0f);

            JsonObject r = new JsonObject();
            r.addProperty("host", host);
            try {
                projectionUpdate(host, patch);
                if (linkSync && !isLocalPeer(host)) {
                    JsonObject syncSpec = new JsonObject();
                    syncSpec.addProperty("role", "slave");
                    syncSpec.addProperty("groupId", syncGroupId);
                    syncSpec.addProperty("masterHost", localIp);
                    try { ClusterProjectionChannel.callPeer(host, "SYNC_SET", syncSpec.toString(), null, 3500); }
                    catch (IOException ignored) { }
                }
                r.addProperty("ok", true);
            } catch (Routes.Failure f) {
                r.addProperty("ok", false);
                r.addProperty("message", f.getMessage());
            }
            results.add(r);
        }
        JsonObject out = new JsonObject();
        out.addProperty("totalWidth", totalW);
        out.addProperty("totalHeight", totalH);
        out.addProperty("overlapPxX", seamOvPxX.length > 0 ? seamOvPxX[0] : 0);
        out.addProperty("overlapPxY", seamOvPxY.length > 0 ? seamOvPxY[0] : 0);
        JsonArray outSeamsX = new JsonArray();
        for (int px : seamOvPxX) outSeamsX.add(px);
        JsonArray outSeamsY = new JsonArray();
        for (int px : seamOvPxY) outSeamsY.add(px);
        out.add("seamOverlapPxX", outSeamsX);
        out.add("seamOverlapPxY", outSeamsY);
        out.add("results", results);

        // Persist wall topology on Master so reload/other pages immediately know the multi-screen layout
        JsonObject persisted = new JsonObject();
        persisted.addProperty("totalCols", totalCols);
        persisted.addProperty("totalRows", totalRows);
        persisted.addProperty("blendEnabled", blendEnabled);
        persisted.addProperty("overlapUnit", overlapUnit);
        persisted.addProperty("screenRotation", unifiedRot);
        persisted.addProperty("sliceMode", autoSlice ? "auto" : "independent");
        persisted.addProperty("linkSync", linkSync);
        persisted.addProperty("totalWidth", totalW);
        persisted.addProperty("totalHeight", totalH);
        if (reqSeamsX != null) persisted.add("seamOverlapsX", reqSeamsX.deepCopy());
        if (reqSeamsY != null) persisted.add("seamOverlapsY", reqSeamsY.deepCopy());
        persisted.add("seamOverlapPxX", outSeamsX.deepCopy());
        persisted.add("seamOverlapPxY", outSeamsY.deepCopy());
        persisted.add("assignments", assignments.deepCopy());
        persisted.addProperty("savedAtMs", System.currentTimeMillis());
        synchronized (clusterMetaLock) {
            wallLayoutConfig = persisted;
            saveJsonFile(wallLayoutFile, persisted);
        }
        return out;
    }

    @Override public JsonObject projectionGroupAction(JsonObject req) throws Routes.Failure {
        if (req != null && req.has("clearWallLayout") && req.get("clearWallLayout").getAsBoolean()) {
            synchronized (clusterMetaLock) {
                wallLayoutConfig = null;
                try { if (wallLayoutFile.isFile()) wallLayoutFile.delete(); } catch (SecurityException ignored) { }
            }
        }
        JsonArray hosts = req.has("hosts") && req.get("hosts").isJsonArray()
                ? req.getAsJsonArray("hosts") : new JsonArray();
        boolean reset = req.has("reset") && req.get("reset").getAsBoolean();
        JsonObject patch = req.has("patch") && req.get("patch").isJsonObject()
                ? req.getAsJsonObject("patch") : new JsonObject();
        JsonArray results = new JsonArray();
        for (int i = 0; i < hosts.size(); i++) {
            String host = hosts.get(i).getAsString();
            JsonObject r = new JsonObject();
            r.addProperty("host", host);
            try {
                if (reset) projectionReset(host);
                else projectionUpdate(host, patch);
                r.addProperty("ok", true);
            } catch (Routes.Failure f) {
                r.addProperty("ok", false);
                r.addProperty("message", f.getMessage());
            }
            results.add(r);
        }
        JsonObject out = new JsonObject();
        out.add("results", results);
        return out;
    }

    private void saveProjectionDeferred() {
        ProjectionConfig toSave;
        synchronized (projectionConfig) {
            toSave = projectionConfig.copy();
        }
        try {
            toSave.save(projectionFile);
        } catch (IOException ignored) { }
    }

    ProjectionConfig currentProjection() {
        synchronized (projectionConfig) {
            return projectionConfig.copy();
        }
    }

    void setProjectionListener(java.util.function.Consumer<ProjectionConfig> listener) {
        this.projectionListener = listener;
        if (listener != null) notifyProjectionListener(currentProjection());
    }

    void setSourcePreSlicedListener(java.util.function.Consumer<Boolean> listener) {
        this.sourcePreSlicedListener = listener;
    }

    void setGlFpsSupplier(java.util.function.Supplier<Float> supplier) {
        this.glFpsSupplier = supplier;
    }

    private void notifySourcePreSliced(boolean preSliced) {
        java.util.function.Consumer<Boolean> l = sourcePreSlicedListener;
        if (l != null) {
            try { l.accept(preSliced); } catch (RuntimeException ignored) { }
        }
    }

    private static byte[] readAllBounded(java.io.InputStream in, int maxBytes) throws IOException {
        java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int total = 0, n;
        while ((n = in.read(buf)) >= 0) {
            total += n;
            if (total > maxBytes) throw new IOException("Payload exceeds limit");
            baos.write(buf, 0, n);
        }
        return baos.toByteArray();
    }

    private static void copyHealthFields(JsonObject src, JsonObject dst) {
        if (src == null || dst == null) return;
        if (src.has("fps")) dst.add("fps", src.get("fps"));
        if (src.has("freeStorageBytes")) dst.add("freeStorageBytes", src.get("freeStorageBytes"));
        if (src.has("totalStorageBytes")) dst.add("totalStorageBytes", src.get("totalStorageBytes"));
        if (src.has("displayWidth")) dst.add("displayWidth", src.get("displayWidth"));
        if (src.has("displayHeight")) dst.add("displayHeight", src.get("displayHeight"));
        if (src.has("enabled")) dst.add("enabled", src.get("enabled"));
        if (src.has("meshDensity")) dst.add("meshDensity", src.get("meshDensity"));
        if (src.has("edgeSmooth")) dst.add("edgeSmooth", src.get("edgeSmooth"));
    }

    private static JsonObject loadJsonFile(java.io.File file) {
        if (file == null || !file.isFile()) return null;
        try {
            String raw = new String(java.nio.file.Files.readAllBytes(file.toPath()), java.nio.charset.StandardCharsets.UTF_8);
            return com.google.gson.JsonParser.parseString(raw).getAsJsonObject();
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
    }

    private static void saveJsonFile(java.io.File file, JsonObject obj) {
        if (file == null || obj == null) return;
        try {
            java.nio.file.Files.write(file.toPath(), obj.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (IOException ignored) { }
    }

    private static JsonObject loadSliceGroupsState(java.io.File file) {
        JsonObject loaded = loadJsonFile(file);
        if (loaded == null) loaded = new JsonObject();
        if (!loaded.has("groups") || !loaded.get("groups").isJsonObject()) loaded.add("groups", new JsonObject());
        if (!loaded.has("preSlicedShas") || !loaded.get("preSlicedShas").isJsonObject()) loaded.add("preSlicedShas", new JsonObject());
        return loaded;
    }

    private void markShaPreSliced(String sha) {
        if (sha == null || sha.isEmpty()) return;
        String key = sha.toLowerCase(java.util.Locale.ROOT);
        synchronized (clusterMetaLock) {
            JsonObject pre = sliceGroupsState.getAsJsonObject("preSlicedShas");
            if (!pre.has(key)) {
                pre.addProperty(key, true);
                saveJsonFile(sliceGroupsFile, sliceGroupsState);
            }
        }
    }

    private boolean isMediaIdPreSliced(String mediaId) {
        if (mediaId == null || mediaId.isEmpty()) return false;
        try {
            String sha = null;
            for (MediaPlaylistStore.MediaRecord rec : store.media()) {
                if (mediaId.equals(rec.mediaId)) { sha = rec.sha256; break; }
            }
            if (sha == null || sha.isEmpty()) return false;
            String key = sha.toLowerCase(java.util.Locale.ROOT);
            synchronized (clusterMetaLock) {
                JsonObject pre = sliceGroupsState.getAsJsonObject("preSlicedShas");
                return pre.has(key) && pre.get(key).getAsBoolean();
            }
        } catch (IOException | RuntimeException ignored) {
            return false;
        }
    }

    private void recordSliceGroupEntry(String groupId, String host, String sha, String name, boolean isMasterLocal) {
        if (groupId == null || groupId.isEmpty() || sha == null || sha.isEmpty()) return;
        synchronized (clusterMetaLock) {
            JsonObject groups = sliceGroupsState.getAsJsonObject("groups");
            JsonObject grp = groups.has(groupId) && groups.get(groupId).isJsonObject()
                    ? groups.getAsJsonObject(groupId) : new JsonObject();
            if (!grp.has("slices") || !grp.get("slices").isJsonObject()) grp.add("slices", new JsonObject());
            JsonObject entry = new JsonObject();
            entry.addProperty("sha256", sha.toLowerCase(java.util.Locale.ROOT));
            entry.addProperty("name", name != null ? name : "");
            grp.getAsJsonObject("slices").add(host, entry);
            if (isMasterLocal) {
                grp.addProperty("masterSha", sha.toLowerCase(java.util.Locale.ROOT));
            }
            groups.add(groupId, grp);
            saveJsonFile(sliceGroupsFile, sliceGroupsState);
        }
    }

    private JsonObject findSliceForHost(String masterSha, String host) {
        if (masterSha == null || masterSha.isEmpty() || host == null || host.isEmpty()) return null;
        String key = masterSha.toLowerCase(java.util.Locale.ROOT);
        synchronized (clusterMetaLock) {
            JsonObject groups = sliceGroupsState.getAsJsonObject("groups");
            for (String gid : groups.keySet()) {
                JsonObject grp = groups.getAsJsonObject(gid);
                if (grp != null && grp.has("masterSha") && key.equalsIgnoreCase(grp.get("masterSha").getAsString())) {
                    JsonObject slices = grp.has("slices") && grp.get("slices").isJsonObject() ? grp.getAsJsonObject("slices") : null;
                    if (slices != null && slices.has(host) && slices.get(host).isJsonObject()) {
                        return slices.getAsJsonObject(host).deepCopy();
                    }
                }
            }
        }
        return null;
    }

    void setScalableLutListener(java.util.function.Consumer<ScalableMeshParser.LutData> listener) {
        this.scalableLutListener = listener;
        if (listener != null && scalableLut != null) notifyScalableLutListener(scalableLut);
    }

    void setProjectionMaskListener(java.util.function.Consumer<android.graphics.Bitmap> listener) {
        this.projectionMaskListener = listener;
        if (listener != null && projectionMaskBitmap != null) notifyProjectionMaskListener(projectionMaskBitmap);
    }

    private void notifyProjectionListener(ProjectionConfig cfg) {
        final java.util.function.Consumer<ProjectionConfig> l = projectionListener;
        if (l != null) owner.post(() -> l.accept(cfg));
    }

    private void notifyScalableLutListener(ScalableMeshParser.LutData lut) {
        final java.util.function.Consumer<ScalableMeshParser.LutData> l = scalableLutListener;
        if (l != null) owner.post(() -> l.accept(lut));
    }

    private void notifyProjectionMaskListener(android.graphics.Bitmap mask) {
        final java.util.function.Consumer<android.graphics.Bitmap> l = projectionMaskListener;
        if (l != null) owner.post(() -> l.accept(mask));
    }

    @Override public void close() {
        synchronized(lock) {
            if(closed) return;
            closed=true;
            emergencyAp.close();
            discovery.close();
            clusterProjection.close();
            sync.close();
            ndi.close();
            cast.close();
            owner.removeCallbacksAndMessages(null);
            playback.removeListener(listener);
            for(Receipt receipt:outcomes.values()) {
                if("pending".equals(receipt.status)) {
                    receipt.status="failed"; receipt.detail="Playback owner is closed.";
                }
            }
            nativeCommands.clear();
        }
    }

    private static final class Receipt {
        String status="pending",detail;
    }
    private static final class NativeCommand {
        final long receipt;
        final PlaybackController.EventType completion;
        NativeCommand(long receipt,PlaybackController.EventType completion) {
            this.receipt=receipt; this.completion=completion;
        }
    }
}





