package amp.http;

import androidmediaplayer.playlist.MediaPlaylistStore;
import androidmediaplayer.playlist.DevicePlayerSettingsStore;
import androidmediaplayer.playlist.ImagePayload;
import androidmediaplayer.playlist.PlaylistPolicy;
import com.google.gson.JsonObject;
import java.io.*;
import java.util.*;

/** Single adapter between HTTP DTOs, the V1 store, and the Activity's playback orchestrator. */
public final class StorePlayerPorts implements Routes.Ports {
    public interface Player {
        /** Capture actual current playback and its associated playlist revision atomically. */
        Routes.State state() throws Routes.Failure;
        /** Called on an HTTP worker. Dispatch actual mutations to the serial playback owner. */
        long submit(Routes.Command command) throws Routes.Failure;
        /** Return a bounded retained outcome: commandId, status pending/completed/failed, optional detail. */
        JsonObject commandResult(long id) throws Routes.Failure;
        /** Nonblocking request for the player's actual presentation surface. No screenshot fallback. */
        default void requestPreview() throws Routes.Failure {}
        default Routes.PreviewFrame previewFrame() throws Routes.Failure {return null;}
        default JsonObject syncStatus() throws Routes.Failure {return null;}
        default JsonObject updateSync(String role, int groupId, String masterHost) throws Routes.Failure {
            throw new Routes.Failure(501, "sync_unavailable", "Multi-box sync is unavailable.");
        }
        default JsonObject ndiStatus() throws Routes.Failure {
            throw new Routes.Failure(501, "ndi_unavailable", "NDI discovery is unavailable.");
        }
        default JsonObject ndiScan() throws Routes.Failure {
            throw new Routes.Failure(501, "ndi_unavailable", "NDI discovery is unavailable.");
        }
        default JsonObject ndiBind(String ndiName, String name, String host, int port) throws Routes.Failure {
            throw new Routes.Failure(501, "ndi_unavailable", "NDI discovery is unavailable.");
        }
        default JsonObject ndiUnbind(String id) throws Routes.Failure {
            throw new Routes.Failure(501, "ndi_unavailable", "NDI discovery is unavailable.");
        }
        default void ndiPlay(String ndiName, String host, int port) throws Routes.Failure {
            throw new Routes.Failure(501, "ndi_unavailable", "NDI playback is unavailable.");
        }
        /** Enqueue a refresh on the player owner; called after successful persistent CAS only. */
        default void configurationChanged() {}
        /** Called after an editable welcome banner program is updated in-place so active playback refreshes live. */
        default void welcomeUpdated(String mediaId) {}
        default JsonObject castStatus() throws Routes.Failure {
            throw new Routes.Failure(501, "cast_unavailable", "Screen cast is unavailable.");
        }
        default JsonObject castUpdate(String deviceName, Boolean airplayEnabled, Boolean miracastEnabled, Boolean dlnaEnabled) throws Routes.Failure {
            throw new Routes.Failure(501, "cast_unavailable", "Screen cast is unavailable.");
        }
        default JsonObject castStop() throws Routes.Failure {
            throw new Routes.Failure(501, "cast_unavailable", "Screen cast is unavailable.");
        }
        default JsonObject clusterDevices() throws Routes.Failure {
            throw new Routes.Failure(501, "cluster_unavailable", "LAN discovery is unavailable.");
        }
        default JsonObject clusterScan() throws Routes.Failure {
            throw new Routes.Failure(501, "cluster_unavailable", "LAN discovery is unavailable.");
        }
        default JsonObject clusterSyncAll(JsonObject req) throws Routes.Failure {
            throw new Routes.Failure(501, "cluster_unavailable", "Cluster sync is unavailable.");
        }
        default JsonObject clusterPushMedia(String host, String filename, String kind, long length, InputStream body) throws IOException, Routes.Failure {
            throw new Routes.Failure(501, "cluster_unavailable", "Cluster media push is unavailable.");
        }
        default JsonObject clusterPushMedia(String host, String filename, String kind,
                                            String sliceGroup, String origName, boolean preSliced,
                                            long length, InputStream body) throws IOException, Routes.Failure {
            return clusterPushMedia(host, filename, kind, length, body);
        }
        default JsonObject networkStatus() throws Routes.Failure {
            throw new Routes.Failure(501, "network_unavailable", "Network manager is unavailable.");
        }
        default JsonObject networkUpdateAp(Boolean enabled, Boolean autoEnabled, String ssid, String password) throws Routes.Failure {
            throw new Routes.Failure(501, "network_unavailable", "Network manager is unavailable.");
        }
        default JsonObject networkWifiScan() throws Routes.Failure {
            throw new Routes.Failure(501, "network_unavailable", "Network manager is unavailable.");
        }
        default JsonObject networkWifiConnect(String ssid, String security, String password) throws Routes.Failure {
            throw new Routes.Failure(501, "network_unavailable", "Network manager is unavailable.");
        }
        default JsonObject systemHealth() throws Routes.Failure {
            throw new Routes.Failure(501, "system_unavailable", "System health is unavailable.");
        }
        default JsonObject systemExportConfig() throws Routes.Failure {
            throw new Routes.Failure(501, "system_unavailable", "Config export is unavailable.");
        }
        default JsonObject systemImportConfig(JsonObject bundle) throws Routes.Failure {
            throw new Routes.Failure(501, "system_unavailable", "Config import is unavailable.");
        }
        default long systemEstimateFullBackupBytes() throws Routes.Failure { return 0L; }
        default void systemExportFullBackup(OutputStream out) throws IOException, Routes.Failure {
            throw new Routes.Failure(501, "system_unavailable", "Full backup is unavailable.");
        }
        default JsonObject systemRestoreBackup(long length, InputStream body) throws IOException, Routes.Failure {
            throw new Routes.Failure(501, "system_unavailable", "Backup restore is unavailable.");
        }
        default JsonObject systemReset() throws Routes.Failure {
            throw new Routes.Failure(501, "system_unavailable", "Factory reset is unavailable.");
        }
        default JsonObject systemUpgradeApk(long length, InputStream body) throws IOException, Routes.Failure {
            throw new Routes.Failure(501, "system_unavailable", "OTA upgrade is unavailable.");
        }
        default JsonObject systemReboot() throws Routes.Failure {
            throw new Routes.Failure(501, "system_unavailable", "Remote reboot is unavailable.");
        }
        default JsonObject projectionStatus(String peerHost) throws Routes.Failure {
            throw new Routes.Failure(501, "projection_unavailable", "Projection blending is unavailable.");
        }
        default JsonObject projectionUpdate(String peerHost, JsonObject patch) throws Routes.Failure {
            throw new Routes.Failure(501, "projection_unavailable", "Projection blending is unavailable.");
        }
        default JsonObject projectionReset(String peerHost) throws Routes.Failure {
            throw new Routes.Failure(501, "projection_unavailable", "Projection blending is unavailable.");
        }
        default JsonObject projectionUploadScalable(String peerHost, String filename, long length, InputStream body) throws IOException, Routes.Failure {
            throw new Routes.Failure(501, "projection_unavailable", "Projection blending is unavailable.");
        }
        default JsonObject projectionClearScalable(String peerHost) throws Routes.Failure {
            throw new Routes.Failure(501, "projection_unavailable", "Projection blending is unavailable.");
        }
        default JsonObject projectionUploadMask(String peerHost, String filename, long length, InputStream body) throws IOException, Routes.Failure {
            throw new Routes.Failure(501, "projection_unavailable", "Projection blending is unavailable.");
        }
        default JsonObject projectionClearMask(String peerHost) throws Routes.Failure {
            throw new Routes.Failure(501, "projection_unavailable", "Projection blending is unavailable.");
        }
        default void projectionExportFile(String peerHost, OutputStream out) throws IOException, Routes.Failure {
            throw new Routes.Failure(501, "projection_unavailable", "Projection blending is unavailable.");
        }
        default JsonObject projectionCluster() throws Routes.Failure {
            throw new Routes.Failure(501, "projection_unavailable", "Projection blending is unavailable.");
        }
        default JsonObject projectionGroupLayout(JsonObject req) throws Routes.Failure {
            throw new Routes.Failure(501, "projection_unavailable", "Projection blending is unavailable.");
        }
        default JsonObject projectionGroupAction(JsonObject req) throws Routes.Failure {
            throw new Routes.Failure(501, "projection_unavailable", "Projection blending is unavailable.");
        }
    }
    public interface Assets { Routes.Response get(String path); }
    private final MediaPlaylistStore store;
    private final Player player;
    private final Assets assets;
    private final ImagePayload.Validator imageValidator;

    public StorePlayerPorts(MediaPlaylistStore store, Player player, Assets assets) {
        this(store,player,assets,null);
    }
    public StorePlayerPorts(MediaPlaylistStore store, Player player, Assets assets, ImagePayload.Validator imageValidator) {
        this.store=Objects.requireNonNull(store);
        this.player=Objects.requireNonNull(player);
        this.assets=Objects.requireNonNull(assets);this.imageValidator=imageValidator;
    }
    @Override public Routes.Response asset(String path) { return assets.get(path); }
    @Override public Routes.State state() throws Routes.Failure { return player.state(); }
    @Override public JsonObject commandResult(long id) throws Routes.Failure { return player.commandResult(id); }
    @Override public long submit(Routes.Command cmd) throws Routes.Failure { return player.submit(cmd); }
    @Override public void requestPreview() throws Routes.Failure {player.requestPreview();}
    @Override public Routes.PreviewFrame previewFrame() throws Routes.Failure {return player.previewFrame();}
    @Override public JsonObject syncStatus() throws Routes.Failure {return player.syncStatus();}
    @Override public JsonObject updateSync(String role, int groupId, String masterHost) throws Routes.Failure {
        return player.updateSync(role, groupId, masterHost);
    }
    @Override public JsonObject castStatus() throws Routes.Failure { return player.castStatus(); }
    @Override public JsonObject castUpdate(String deviceName, Boolean airplayEnabled, Boolean miracastEnabled, Boolean dlnaEnabled) throws Routes.Failure {
        return player.castUpdate(deviceName, airplayEnabled, miracastEnabled, dlnaEnabled);
    }
    @Override public JsonObject castStop() throws Routes.Failure { return player.castStop(); }
    @Override public JsonObject clusterDevices() throws Routes.Failure { return player.clusterDevices(); }
    @Override public JsonObject clusterScan() throws Routes.Failure { return player.clusterScan(); }
    @Override public JsonObject clusterSyncAll(JsonObject req) throws Routes.Failure { return player.clusterSyncAll(req); }
    @Override public JsonObject clusterPushMedia(String host, String filename, String kind, long length, InputStream body) throws IOException, Routes.Failure {
        return player.clusterPushMedia(host, filename, kind, length, body);
    }
    @Override public JsonObject clusterPushMedia(String host, String filename, String kind,
                                                 String sliceGroup, String origName, boolean preSliced,
                                                 long length, InputStream body) throws IOException, Routes.Failure {
        return player.clusterPushMedia(host, filename, kind, sliceGroup, origName, preSliced, length, body);
    }
    @Override public JsonObject networkStatus() throws Routes.Failure { return player.networkStatus(); }
    @Override public JsonObject networkUpdateAp(Boolean enabled, Boolean autoEnabled, String ssid, String password) throws Routes.Failure {
        return player.networkUpdateAp(enabled, autoEnabled, ssid, password);
    }
    @Override public JsonObject networkWifiScan() throws Routes.Failure { return player.networkWifiScan(); }
    @Override public JsonObject networkWifiConnect(String ssid, String security, String password) throws Routes.Failure {
        return player.networkWifiConnect(ssid, security, password);
    }
    @Override public JsonObject systemHealth() throws Routes.Failure { return player.systemHealth(); }
    @Override public JsonObject systemExportConfig() throws Routes.Failure { return player.systemExportConfig(); }
    @Override public JsonObject systemImportConfig(JsonObject bundle) throws Routes.Failure {
        return player.systemImportConfig(bundle);
    }
    @Override public long systemEstimateFullBackupBytes() throws Routes.Failure {
        return player.systemEstimateFullBackupBytes();
    }
    @Override public void systemExportFullBackup(OutputStream out) throws IOException, Routes.Failure {
        player.systemExportFullBackup(out);
    }
    @Override public JsonObject systemRestoreBackup(long length, InputStream body) throws IOException, Routes.Failure {
        return player.systemRestoreBackup(length, body);
    }
    @Override public JsonObject systemReset() throws Routes.Failure { return player.systemReset(); }
    @Override public JsonObject systemUpgradeApk(long length, InputStream body) throws IOException, Routes.Failure {
        return player.systemUpgradeApk(length, body);
    }
    @Override public JsonObject systemReboot() throws Routes.Failure { return player.systemReboot(); }
    @Override public JsonObject projectionStatus(String peerHost) throws Routes.Failure { return player.projectionStatus(peerHost); }
    @Override public JsonObject projectionUpdate(String peerHost, JsonObject patch) throws Routes.Failure {
        return player.projectionUpdate(peerHost, patch);
    }
    @Override public JsonObject projectionReset(String peerHost) throws Routes.Failure { return player.projectionReset(peerHost); }
    @Override public JsonObject projectionUploadScalable(String peerHost, String filename, long length, InputStream body) throws IOException, Routes.Failure {
        return player.projectionUploadScalable(peerHost, filename, length, body);
    }
    @Override public JsonObject projectionClearScalable(String peerHost) throws Routes.Failure {
        return player.projectionClearScalable(peerHost);
    }
    @Override public JsonObject projectionUploadMask(String peerHost, String filename, long length, InputStream body) throws IOException, Routes.Failure {
        return player.projectionUploadMask(peerHost, filename, length, body);
    }
    @Override public JsonObject projectionClearMask(String peerHost) throws Routes.Failure {
        return player.projectionClearMask(peerHost);
    }
    @Override public void projectionExportFile(String peerHost, OutputStream out) throws IOException, Routes.Failure {
        player.projectionExportFile(peerHost, out);
    }
    @Override public JsonObject projectionCluster() throws Routes.Failure { return player.projectionCluster(); }
    @Override public JsonObject projectionGroupLayout(JsonObject req) throws Routes.Failure {
        return player.projectionGroupLayout(req);
    }
    @Override public JsonObject projectionGroupAction(JsonObject req) throws Routes.Failure {
        return player.projectionGroupAction(req);
    }

    @Override public JsonObject ndiStatus() throws Routes.Failure { return player.ndiStatus(); }
    @Override public JsonObject ndiScan() throws Routes.Failure { return player.ndiScan(); }
    @Override public JsonObject ndiBind(String ndiName, String name, String host, int port) throws Routes.Failure {
        return player.ndiBind(ndiName, name, host, port);
    }
    @Override public JsonObject ndiUnbind(String id) throws Routes.Failure { return player.ndiUnbind(id); }
    @Override public void ndiPlay(String ndiName, String host, int port) throws Routes.Failure {
        player.ndiPlay(ndiName, host, port);
    }
    @Override public Routes.Media addNdiMedia(String displayName, String ndiName, String host, int port) throws Routes.Failure {
        try {
            return dto(store.importNdi(displayName, ndiName, host, port));
        } catch (IllegalArgumentException e) {
            throw new Routes.Failure(400, "invalid_ndi", e.getMessage());
        } catch (IOException e) {
            throw unavailable();
        }
    }
    @Override public JsonObject getNdiMedia(String mediaId) throws Routes.Failure {
        try {
            MediaPlaylistStore.NdiData data = store.readNdi(mediaId);
            JsonObject cfg = com.google.gson.JsonParser.parseString(data.configJson).getAsJsonObject();
            JsonObject out = new JsonObject();
            out.addProperty("id", data.mediaId);
            out.addProperty("name", data.displayName);
            out.addProperty("ndiName", cfg.has("ndiName") ? cfg.get("ndiName").getAsString() : "");
            out.addProperty("host", cfg.has("host") ? cfg.get("host").getAsString() : "");
            out.addProperty("port", cfg.has("port") ? cfg.get("port").getAsInt() : 0);
            return out;
        } catch (MediaPlaylistStore.MediaNotFoundException e) {
            throw new Routes.Failure(404, "media_not_found", "NDI source not found.");
        } catch (IllegalArgumentException e) {
            throw new Routes.Failure(400, "invalid_ndi", e.getMessage());
        } catch (IOException e) {
            throw unavailable();
        }
    }
    @Override public Routes.Media updateNdiMedia(String mediaId, String displayName, String ndiName, String host, int port) throws Routes.Failure {
        try {
            MediaPlaylistStore.MediaRecord rec = store.updateNdi(mediaId, displayName, ndiName, host, port);
            try { player.welcomeUpdated(mediaId); } catch (RuntimeException ignored) { }
            return dto(rec);
        } catch (MediaPlaylistStore.MediaNotFoundException e) {
            throw new Routes.Failure(404, "media_not_found", "NDI source not found.");
        } catch (IllegalArgumentException e) {
            throw new Routes.Failure(400, "invalid_ndi", e.getMessage());
        } catch (IOException e) {
            throw unavailable();
        }
    }
    @Override public Routes.Media createWelcome(String displayName, JsonObject config) throws Routes.Failure {
        try {
            return dto(store.importWelcome(displayName, config.toString()));
        } catch (IllegalArgumentException e) {
            throw new Routes.Failure(400, "invalid_welcome", e.getMessage());
        } catch (IOException e) {
            throw unavailable();
        }
    }
    @Override public JsonObject getWelcome(String mediaId) throws Routes.Failure {
        try {
            MediaPlaylistStore.WelcomeData data = store.readWelcome(mediaId);
            JsonObject out = new JsonObject();
            out.addProperty("id", data.mediaId);
            out.addProperty("name", data.displayName);
            out.add("config", com.google.gson.JsonParser.parseString(data.configJson).getAsJsonObject());
            return out;
        } catch (MediaPlaylistStore.MediaNotFoundException e) {
            throw new Routes.Failure(404, "media_not_found", "Welcome program not found.");
        } catch (IllegalArgumentException e) {
            throw new Routes.Failure(400, "invalid_welcome", e.getMessage());
        } catch (IOException e) {
            throw unavailable();
        }
    }
    @Override public Routes.Media updateWelcome(String mediaId, String displayName, JsonObject config) throws Routes.Failure {
        try {
            MediaPlaylistStore.MediaRecord rec = store.updateWelcome(mediaId, displayName, config.toString());
            try { player.welcomeUpdated(mediaId); } catch (RuntimeException ignored) { }
            return dto(rec);
        } catch (MediaPlaylistStore.MediaNotFoundException e) {
            throw new Routes.Failure(404, "media_not_found", "Welcome program not found.");
        } catch (IllegalArgumentException e) {
            throw new Routes.Failure(400, "invalid_welcome", e.getMessage());
        } catch (IOException e) {
            throw unavailable();
        }
    }
    @Override public Routes.Storage storage() throws Routes.Failure {
        try {
            MediaPlaylistStore.Storage capacity=store.storage();
            return new Routes.Storage(capacity.availableBytes,capacity.totalBytes,capacity.mediaUsedBytes,capacity.mediaQuotaBytes);
        } catch(IOException e) {throw unavailable();}
    }
    @Override public Routes.Media renameMedia(String id, String name) throws Routes.Failure {
        try {
            return dto(store.renameMedia(id, name));
        } catch (MediaPlaylistStore.MediaNotFoundException e) {
            throw new Routes.Failure(404, "media_not_found", "Media not found.");
        } catch (IllegalArgumentException e) {
            throw new Routes.Failure(400, "invalid_name", e.getMessage());
        } catch (IOException e) {
            throw unavailable();
        }
    }
    @Override public void deleteMedia(String id) throws Routes.Failure {
        try {store.deleteMedia(id);}
        catch(MediaPlaylistStore.MediaInUseException e){
            if (e.active) {
                throw new Routes.Failure(409,"media_active","该素材正在播放或预览占用中，请稍候或先切换其他节目后再删除。");
            }
            throw new Routes.Failure(409,"media_in_use","此素材仍被播放列表引用，请先从列表移除并保存。");
        } catch(MediaPlaylistStore.MediaNotFoundException e){
            throw new Routes.Failure(404,"media_not_found","Media not found.");
        } catch(IOException e){throw unavailable();}
    }
    @Override public Routes.MediaStream openMediaStream(String id) throws Routes.Failure {
        try {
            String mime="video/mp4";
            for(MediaPlaylistStore.MediaRecord r : store.media()) {
                if(id.equals(r.mediaId) && r.displayName!=null) {
                    String lower=r.displayName.toLowerCase(java.util.Locale.ROOT);
                    if(lower.endsWith(".webm")) mime="video/webm";
                    else if(lower.endsWith(".mkv")) mime="video/x-matroska";
                    else if(lower.endsWith(".mov")) mime="video/quicktime";
                    else if(lower.endsWith(".ts") || lower.endsWith(".m2ts")) mime="video/mp2t";
                    else if(lower.endsWith(".png")) mime="image/png";
                    else if(lower.endsWith(".jpg") || lower.endsWith(".jpeg")) mime="image/jpeg";
                    break;
                }
            }
            MediaPlaylistStore.MediaHold hold=store.holdMedia(id);
            return new Routes.MediaStream(hold.file, mime, hold);
        } catch(MediaPlaylistStore.MediaNotFoundException e) {
            throw new Routes.Failure(404,"media_not_found","Media not found.");
        } catch(IOException e) {
            throw unavailable();
        }
    }
    @Override public List<Routes.Media> media() throws Routes.Failure {
        try {
            List<Routes.Media> output=new ArrayList<>();
            for(MediaPlaylistStore.MediaRecord r:store.media()) output.add(dto(r));
            return output;
        } catch(IOException e) { throw unavailable(); }
    }

    @Override public Routes.Media upload(String name,long length,InputStream body) throws IOException, Routes.Failure {
        try {
            PlaylistPolicy.Media media=classify(name);
            if(media==PlaylistPolicy.Media.STILL_IMAGE){
                if(imageValidator==null)throw new Routes.Failure(503,"image_validation_unavailable","Image validation is unavailable.");
                return dto(store.importImage(body,length,name,imageValidator));
            }
            return dto(store.importMedia(body,length,name,media));
        } catch(MediaPlaylistStore.UploadException e) {
            switch(e.reason) {
                case TOO_LARGE: throw new Routes.Failure(413,"upload_too_large","Upload exceeds the media store limit.");
                case QUOTA: throw new Routes.Failure(507,"media_quota","Media store quota is exhausted.");
                case IMAGE_DIMENSIONS_EXCEEDED:
                    ImagePayload.DimensionsExceeded bounds=(ImagePayload.DimensionsExceeded)e.getCause();
                    boolean axis = bounds.width>ImagePayload.MAX_AXIS || bounds.height>ImagePayload.MAX_AXIS;
                    boolean area = (long)bounds.width*bounds.height>ImagePayload.MAX_PIXELS;
                    String limit = axis && area ? "单边尺寸和总像素均超限" : axis ? "单边尺寸超限" : "总像素超限";
                    throw new Routes.Failure(422,"image_dimensions_exceeded",
                        "图片尺寸 "+bounds.width+" × "+bounds.height+" 像素，"+limit+"。宽、高各不能超过 "+
                        ImagePayload.MAX_AXIS+" 像素，总像素不能超过 "+ImagePayload.MAX_PIXELS+
                        "。请缩小图片或拆成多张再上传。");
                case INVALID_IMAGE: throw new Routes.Failure(415,"invalid_image",
                    "无法解码图片。文件可能已损坏、截断，或实际内容不是支持的静态 PNG/JPEG。请重新导出后上传。");
                default: throw new Routes.Failure(400,"invalid_upload","File is empty or its length did not match.");
            }
        } catch(Routes.UploadLimit | EOFException e) { throw e; }
        catch(java.net.SocketTimeoutException e) { throw new Routes.Failure(408,"upload_timeout","Upload timed out."); }
        catch(IllegalArgumentException e) { throw new Routes.Failure(400,"invalid_upload","Media metadata is invalid."); }
        catch(IOException e) { throw unavailable(); }
    }

    @Override public Routes.Playlist playlist() throws Routes.Failure {
        try { return convert(store.readPlaylist(),records()); }
        catch(IOException e) { throw unavailable(); }
    }
    @Override public Routes.Playlist replacePlaylist(long revision,List<Routes.Entry> entries) throws Routes.Failure {
        try {
            MediaPlaylistStore.Snapshot current=store.readPlaylist();
            if(current.playlistVersion!=revision) throw conflict("Playlist");
            Map<String,MediaPlaylistStore.MediaRecord> known=records();
            List<MediaPlaylistStore.Item> selected=new ArrayList<>();
            for(Routes.Entry e:entries) {
                if (!known.containsKey(e.mediaId)) throw new Routes.Failure(422,"unknown_media","A playlist entry references media that is not available.");
                selected.add(new MediaPlaylistStore.Item(e.entryId,e.mediaId));
            }
            MediaPlaylistStore.Snapshot persisted=store.savePlaylist(revision,selected);
            notifyConfigurationChanged();
            return convert(persisted,known);
        } catch(MediaPlaylistStore.VersionConflictException e) { throw conflict("Playlist"); }
        catch(MediaPlaylistStore.CustomReferenceConflictException e) {
            throw new Routes.Failure(409,"custom_reference_conflict","Update custom repeat targets before removing these playlist entries.");
        }
        catch(IllegalArgumentException e) { throw new Routes.Failure(422,"invalid_playlist","Playlist entries or transitions are invalid."); }
        catch(IOException e) { throw unavailable(); }
    }
    private static Routes.Playlist convert(MediaPlaylistStore.Snapshot source,Map<String,MediaPlaylistStore.MediaRecord> known)
            throws Routes.Failure {
        List<Routes.Entry> result=new ArrayList<>();
        for(MediaPlaylistStore.Item e:source.items) {
            MediaPlaylistStore.MediaRecord record=known.get(e.mediaId);
            if(record==null) throw unavailable();
            result.add(new Routes.Entry(e.entryId,e.mediaId,record.displayName,mediaKind(record.media)));
        }
        return new Routes.Playlist(source.playlistVersion,result);
    }
    @Override public Routes.PlayerSettings playerSettings() throws Routes.Failure {
        try {return convertSettings(store.readPlayerSettings());}
        catch(IOException e){throw unavailable();}
    }
    @Override public Routes.PlayerSettings replacePlayerSettings(long expected,String repeatMode,Map<String,String> next,
                                                                   Integer imageDurationMs,String displayMode,Integer transitionDurationMs) throws Routes.Failure {
        return replacePlayerSettings(expected,repeatMode,next,imageDurationMs,displayMode,transitionDurationMs,null);
    }
    @Override public Routes.PlayerSettings replacePlayerSettings(long expected,String repeatMode,Map<String,String> next,
                                                                   Integer imageDurationMs,String displayMode,Integer transitionDurationMs,
                                                                   Boolean autoPlay) throws Routes.Failure {
        return replacePlayerSettings(expected,repeatMode,next,imageDurationMs,displayMode,transitionDurationMs,autoPlay,null,null);
    }
    @Override public Routes.PlayerSettings replacePlayerSettings(long expected,String repeatMode,Map<String,String> next,
                                                                   Integer imageDurationMs,String displayMode,Integer transitionDurationMs,
                                                                   Boolean autoPlay,Integer welcomeDurationMs,Integer ndiDurationMs) throws Routes.Failure {
        try {
            DevicePlayerSettingsStore.Snapshot persisted=store.savePlayerSettings(expected,MediaPlaylistStore.parseMode(repeatMode),next,imageDurationMs,
                    displayMode==null?null:DevicePlayerSettingsStore.parseDisplayMode(displayMode),transitionDurationMs,autoPlay,welcomeDurationMs,ndiDurationMs);
            notifyConfigurationChanged();
            return convertSettings(persisted);
        } catch(MediaPlaylistStore.VersionConflictException e){throw conflict("Player settings");}
        catch(MediaPlaylistStore.CustomReferenceConflictException | IllegalArgumentException e){
            throw new Routes.Failure(422,"invalid_custom_reference","Custom repeat references must point to current playlist entries.");
        } catch(IOException e){throw unavailable();}
    }
    private void notifyConfigurationChanged() {
        // The edit is already committed. A callback failure cannot turn success into an apparent rollback.
        try {player.configurationChanged();} catch(RuntimeException ignored) { /* owner may be shutting down */ }
    }
    private static Routes.PlayerSettings convertSettings(DevicePlayerSettingsStore.Snapshot s) {
        return new Routes.PlayerSettings(s.settingsVersion,MediaPlaylistStore.modeName(s.repeatMode),s.customNext,s.imageDurationMs,
                DevicePlayerSettingsStore.displayModeName(s.displayMode),s.transitionDurationMs,s.autoPlay,s.welcomeDurationMs,s.ndiDurationMs);
    }
    private Map<String,MediaPlaylistStore.MediaRecord> records() throws IOException {
        Map<String,MediaPlaylistStore.MediaRecord> output=new HashMap<>();
        for(MediaPlaylistStore.MediaRecord r:store.media()) output.put(r.mediaId,r);
        return output;
    }
    private static Routes.Media dto(MediaPlaylistStore.MediaRecord r) {
        return new Routes.Media(r.mediaId,r.displayName,r.sizeBytes,mediaKind(r.media),r.receivedBytes,r.modifiedAtMs);
    }
    private static String mediaKind(PlaylistPolicy.Media media) {
        switch(media){
            case STILL_IMAGE:return "image";
            case AUDIO:return "audio";
            case VIDEO:return "video";
            case NDI_STREAM:return "ndi";
            case WELCOME_BANNER:return "welcome";
            default:throw new IllegalArgumentException("unknown storage media kind");
        }
    }
    private static Routes.Failure unavailable(){return new Routes.Failure(503,"store_unavailable","Media or playlist storage is unavailable.");}
    private static Routes.Failure conflict(String what){return new Routes.Failure(412,"version_conflict",what+" changed; reload before saving.");}
    /** Classification is for the store only, not verified decoder compatibility. */
    private static PlaylistPolicy.Media classify(String name) throws Routes.Failure {
        int dot=name.lastIndexOf('.');
        String ext=dot>=0?name.substring(dot+1).toLowerCase(Locale.ROOT):"";
        switch(ext) {
            case "mp4": case "m4v": case "mov": case "mkv": case "avi": case "webm":
            case "wmv": case "ts": case "mpeg": case "mpg": return PlaylistPolicy.Media.VIDEO;
            case "wav": case "mp3": case "aac": case "m4a": case "flac": case "ogg": return PlaylistPolicy.Media.AUDIO;
            case "jpg": case "jpeg": case "png": return PlaylistPolicy.Media.STILL_IMAGE;
            case "webp": case "bmp":
                throw new Routes.Failure(415,"unsupported_image","New stills must be PNG or JPEG; legacy library records are retained.");
            default: throw new Routes.Failure(415,"unsupported_media","Unrecognized media filename extension.");
        }
    }
}

