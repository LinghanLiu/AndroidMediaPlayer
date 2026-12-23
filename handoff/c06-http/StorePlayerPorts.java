package amp.http;

import androidmediaplayer.playlist.MediaPlaylistStore;
import androidmediaplayer.playlist.DevicePlayerSettingsStore;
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

    public StorePlayerPorts(MediaPlaylistStore store, Player player, Assets assets) {
        this.store=Objects.requireNonNull(store);
        this.player=Objects.requireNonNull(player);
        this.assets=Objects.requireNonNull(assets);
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
            return dto(store.importMedia(body,length,name,classify(name)));
        } catch(MediaPlaylistStore.UploadException e) {
            switch(e.reason) {
                case TOO_LARGE: throw new Routes.Failure(413,"upload_too_large","Upload exceeds the media store limit.");
                case QUOTA: throw new Routes.Failure(507,"media_quota","Media store quota is exhausted.");
                default: throw new Routes.Failure(400,"invalid_upload","File is empty or its length did not match.");
            }
        } catch(Routes.UploadLimit | EOFException e) { throw e; }
        catch(java.net.SocketTimeoutException e) { throw new Routes.Failure(408,"upload_timeout","Upload timed out."); }
        catch(IllegalArgumentException e) { throw new Routes.Failure(400,"invalid_upload","Media metadata is invalid."); }
        catch(IOException e) { throw unavailable(); }
    }

    @Override public Routes.Playlist playlist() throws Routes.Failure {
        try { return convert(store.readPlaylist(),names()); }
        catch(IOException e) { throw unavailable(); }
    }
    @Override public Routes.Playlist replacePlaylist(long revision,List<Routes.Entry> entries) throws Routes.Failure {
        try {
            MediaPlaylistStore.Snapshot current=store.readPlaylist();
            if(current.playlistVersion!=revision) throw conflict("Playlist");
            Map<String,String> names=names();
            List<MediaPlaylistStore.Item> selected=new ArrayList<>();
            for(Routes.Entry e:entries) {
                if (!names.containsKey(e.mediaId)) throw new Routes.Failure(422,"unknown_media","A playlist entry references media that is not available.");
                selected.add(new MediaPlaylistStore.Item(e.entryId,e.mediaId));
            }
            MediaPlaylistStore.Snapshot persisted=store.savePlaylist(revision,selected);
            notifyConfigurationChanged();
            return convert(persisted,names);
        } catch(MediaPlaylistStore.VersionConflictException e) { throw conflict("Playlist"); }
        catch(MediaPlaylistStore.CustomReferenceConflictException e) {
            throw new Routes.Failure(409,"custom_reference_conflict","Update custom repeat targets before removing these playlist entries.");
        }
        catch(IllegalArgumentException e) { throw new Routes.Failure(422,"invalid_playlist","Playlist entries or transitions are invalid."); }
        catch(IOException e) { throw unavailable(); }
    }
    private static Routes.Playlist convert(MediaPlaylistStore.Snapshot source,Map<String,String> names) throws Routes.Failure {
        List<Routes.Entry> result=new ArrayList<>();
        for(MediaPlaylistStore.Item e:source.items) {
            String name=names.get(e.mediaId);
            if (name==null) throw unavailable();
            result.add(new Routes.Entry(e.entryId,e.mediaId,name));
        }
        return new Routes.Playlist(source.playlistVersion,result);
    }
    @Override public Routes.PlayerSettings playerSettings() throws Routes.Failure {
        try {return convertSettings(store.readPlayerSettings());}
        catch(IOException e){throw unavailable();}
    }
    @Override public Routes.PlayerSettings replacePlayerSettings(long expected,String repeatMode,Map<String,String> next)
            throws Routes.Failure {
        try {
            DevicePlayerSettingsStore.Snapshot persisted=store.savePlayerSettings(expected,MediaPlaylistStore.parseMode(repeatMode),next);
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
        return new Routes.PlayerSettings(s.settingsVersion,MediaPlaylistStore.modeName(s.repeatMode),s.customNext);
    }
    private Map<String,String> names() throws IOException {
        Map<String,String> names=new HashMap<>();
        for(MediaPlaylistStore.MediaRecord r:store.media()) names.put(r.mediaId,r.displayName);
        return names;
    }
    private static Routes.Media dto(MediaPlaylistStore.MediaRecord r) { return new Routes.Media(r.mediaId,r.displayName,r.sizeBytes); }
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
            case "jpg": case "jpeg": case "png": case "webp": case "bmp": return PlaylistPolicy.Media.STILL_IMAGE;
            default: throw new Routes.Failure(415,"unsupported_media","Unrecognized media filename extension.");
        }
    }
}

