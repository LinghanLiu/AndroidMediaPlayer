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
        /** Enqueue a refresh on the player owner; called after successful persistent CAS only. */
        default void configurationChanged() {}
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
    @Override public Routes.Storage storage() throws Routes.Failure {
        try {
            MediaPlaylistStore.Storage capacity=store.storage();
            return new Routes.Storage(capacity.availableBytes,capacity.totalBytes,capacity.mediaUsedBytes,capacity.mediaQuotaBytes);
        } catch(IOException e) {throw unavailable();}
    }
    @Override public void deleteMedia(String id) throws Routes.Failure {
        try {store.deleteMedia(id);}
        catch(MediaPlaylistStore.MediaInUseException e){
            throw new Routes.Failure(409,"media_in_use","Media is referenced by the playlist or is in use.");
        } catch(MediaPlaylistStore.MediaNotFoundException e){
            throw new Routes.Failure(404,"media_not_found","Media not found.");
        } catch(IOException e){throw unavailable();}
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
        try {
            DevicePlayerSettingsStore.Snapshot persisted=store.savePlayerSettings(expected,MediaPlaylistStore.parseMode(repeatMode),next,imageDurationMs,
                    displayMode==null?null:DevicePlayerSettingsStore.parseDisplayMode(displayMode),transitionDurationMs);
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
                DevicePlayerSettingsStore.displayModeName(s.displayMode),s.transitionDurationMs);
    }
    private Map<String,MediaPlaylistStore.MediaRecord> records() throws IOException {
        Map<String,MediaPlaylistStore.MediaRecord> output=new HashMap<>();
        for(MediaPlaylistStore.MediaRecord r:store.media()) output.put(r.mediaId,r);
        return output;
    }
    private static Routes.Media dto(MediaPlaylistStore.MediaRecord r) {
        return new Routes.Media(r.mediaId,r.displayName,r.sizeBytes,mediaKind(r.media),r.receivedBytes);
    }
    private static String mediaKind(PlaylistPolicy.Media media) {
        switch(media){
            case STILL_IMAGE:return "image";
            case AUDIO:return "audio";
            case VIDEO:return "video";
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

