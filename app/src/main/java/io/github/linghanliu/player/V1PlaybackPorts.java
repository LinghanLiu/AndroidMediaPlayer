package io.github.linghanliu.player;

import android.os.Handler;
import android.os.Looper;
import androidmediaplayer.playlist.MediaPlaylistStore;
import androidmediaplayer.playlist.PlaylistPolicy;
import amp.http.Routes;
import amp.http.StorePlayerPorts;
import com.google.gson.JsonObject;
import java.io.File;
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
    private final MediaPlaylistStore store;
    private final PlaybackController playback;
    private final Object lock=new Object();
    private final LinkedHashMap<Long,Receipt> outcomes=new LinkedHashMap<>();
    private final Map<Long,NativeCommand> nativeCommands=new HashMap<>();
    private final ArrayList<String> history=new ArrayList<>();
    private final PlaybackController.Listener listener=this::onNativeEvent;
    private boolean closed;
    private long nextCommand, stateSeq, lastPlaybackId;
    private String committedEntry, targetEntry, failureStatus;
    private boolean pendingVisit;
    private int consumeHistoryFrom=-1;

    V1PlaybackPorts(MediaPlaylistStore store, PlaybackController playback) {
        this.store=store; this.playback=playback;
        playback.addListener(listener);
    }

    @Override public Routes.State state() throws Routes.Failure {
        synchronized(lock) {
            if (closed) throw new Routes.Failure(503, "unavailable", "Playback owner is closed.");
            try {
                MediaPlaylistStore.Snapshot snapshot=store.readPlaylist();
                PlaybackController.Snapshot p=playback.getState();
                String active=p.playId == lastPlaybackId && lastPlaybackId > 0
                    ? (targetEntry != null ? targetEntry : committedEntry) : null;
                return new Routes.State(failureStatus == null ? p.phase.name().toLowerCase(Locale.ROOT) : "error",
                    active, p.positionMs, p.durationMs, Math.round(100f*p.volume),
                    MediaPlaylistStore.modeName(snapshot.mode), ++stateSeq, snapshot.playlistVersion, p.blank);
            } catch(IOException e) {
                throw new Routes.Failure(503, "unavailable", "Playlist storage is unavailable.");
            }
        }
    }

    @Override public long submit(Routes.Command c) throws Routes.Failure {
        synchronized(lock) {
            if (closed) throw new Routes.Failure(503, "unavailable", "Playback owner is closed.");
            for (Iterator<Map.Entry<Long,Receipt>> i=outcomes.entrySet().iterator(); outcomes.size()>=MAX_RECEIPTS && i.hasNext();) {
                if (!"pending".equals(i.next().getValue().status)) i.remove();
            }
            if (outcomes.size()>=MAX_RECEIPTS)
                throw new Routes.Failure(429, "busy", "Playback command queue is full.");
            long id=++nextCommand;
            outcomes.put(id,new Receipt());
            owner.post(() -> execute(c,id));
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

    /** Use the same queue for local transport that can supersede an automatic playlist transition. */
    void operatorStop() {
        owner.post(() -> {
            synchronized(lock) {
                if(closed) return;
                cancelWork("Superseded by the local Stop control.");
                pendingVisit=false; targetEntry=null; failureStatus=null;
                playback.stop();
            }
        });
    }

    void operatorOpen(String uri, PlaybackController.LoopMode loop) {
        owner.post(() -> {
            synchronized(lock) {
                if(closed) return;
                cancelWork("Superseded by playback from a local file.");
                lastPlaybackId=0; pendingVisit=false; targetEntry=null; committedEntry=null;
                history.clear(); failureStatus=null;
                playback.play(uri,loop);
            }
        });
    }

    /** PUT playlist commits on the HTTP worker; playback reconciliation remains main-thread only. */
    void playlistChanged() {
        owner.post(() -> {
            synchronized(lock) {
                if (closed || lastPlaybackId <= 0 || playback.getState().playId != lastPlaybackId) return;
                try {
                    MediaPlaylistStore.Snapshot s=store.readPlaylist();
                    String active=targetEntry != null ? targetEntry : committedEntry;
                    PlaybackController.LoopMode mode=loopFor(s,active);
                    if (mode != playback.getState().requestedLoop) playback.setLoopMode(mode);
                } catch (IOException e) {
                    android.util.Log.w("V1Playback", "Could not reconcile a playlist update");
                }
            }
        });
    }

    private void execute(Routes.Command c,long id) {
        synchronized(lock) {
            if (closed) { finish(id,false,"Playback owner is closed."); return; }
            try {
                MediaPlaylistStore.Snapshot s=store.readPlaylist();
                if (c.playlistRevision!=null && c.playlistRevision.longValue()!=s.playlistVersion) {
                    finish(id,false,"Playlist changed. Reload it before issuing this command."); return;
                }
                switch(c.action) {
                    case "play": {
                        PlaylistPolicy.Config conf=store.toPolicyConfig(s);
                        String requested=c.entryId;
                        if (requested==null) {
                            String active=targetEntry!=null?targetEntry:committedEntry;
                            requested=item(s,active)!=null ? active : s.items.isEmpty()?null:s.items.get(0).entryId;
                        }
                        if (requested==null) { finish(id,false,"The playlist is empty."); break; }
                        follow(s,conf,PlaylistPolicy.jump(conf,requested),id);
                        break;
                    }
                    case "next": {
                        PlaylistPolicy.Config conf=store.toPolicyConfig(s);
                        follow(s,conf,PlaylistPolicy.next(conf,targetEntry!=null?targetEntry:committedEntry),id);
                        break;
                    }
                    case "previous": {
                        PlaylistPolicy.Config conf=store.toPolicyConfig(s);
                        follow(s,conf,PlaylistPolicy.previous(conf,targetEntry!=null?targetEntry:committedEntry,history),id);
                        break;
                    }
                    case "pause":
                        track(playback.pause(),id,PlaybackController.EventType.PAUSED); break;
                    case "resume":
                        track(playback.resume(),id,PlaybackController.EventType.PLAYING); break;
                    case "stop":
                        cancelWork("Superseded by Stop.");
                        failureStatus=null;
                        pendingVisit=false;
                        targetEntry=null;
                        track(playback.stop(),id,PlaybackController.EventType.STOPPED); break;
                    case "seek":
                        track(playback.seek(c.positionMs),id,PlaybackController.EventType.SEEKED); break;
                    case "volume":
                        track(playback.setVolume(c.volume/100f),id,PlaybackController.EventType.VOLUME_CHANGED); break;
                    case "blank":
                    case "unblank":
                        track(playback.setBlank("blank".equals(c.action)),id,PlaybackController.EventType.BLANK_CHANGED);
                        break;
                    case "mode": {
                        PlaylistPolicy.Mode next=MediaPlaylistStore.parseMode(c.mode);
                        if(next!=s.mode) s=store.savePlaylist(s.playlistVersion,s.items,next,s.customNext);
                        String active=targetEntry!=null?targetEntry:committedEntry;
                        if(lastPlaybackId>0 && playback.getState().playId==lastPlaybackId)
                            track(playback.setLoopMode(loopFor(s,active)),id,PlaybackController.EventType.LOOP_CHANGED);
                        else finish(id,true,null);
                        break;
                    }
                    default: finish(id,false,"Unknown playback command."); break;
                }
            } catch(MediaPlaylistStore.VersionConflictException e) {
                finish(id,false,"Playlist changed. Reload it before issuing this command.");
            } catch(UnsupportedOperationException e) {
                finish(id,false,"Still images can be saved but are not playable in this V1 build.");
            } catch(IOException | IllegalArgumentException e) {
                finish(id,false,"Cannot resolve an available playlist entry or its media.");
            } catch(RuntimeException e) {
                finish(id,false,"The playback command could not be executed.");
            }
        }
    }

    private void follow(MediaPlaylistStore.Snapshot s, PlaylistPolicy.Config conf,
                        PlaylistPolicy.Transition transition,long receipt) throws IOException {
        if (transition.action==PlaylistPolicy.Action.NONE) {
            if(receipt!=0) finish(receipt,false,"No matching current or target item in this playlist.");
            return;
        }
        if (transition.action==PlaylistPolicy.Action.HOLD) {
            throw new UnsupportedOperationException("Still playback not available");
        }
        MediaPlaylistStore.Item item=item(s,transition.targetId);
        if(item==null) throw new IOException("Unresolved playlist entry");
        for (PlaylistPolicy.Entry e:conf.entries) {
            if (e.id.equals(item.entryId) && e.media==PlaylistPolicy.Media.STILL_IMAGE)
                throw new UnsupportedOperationException("Still playback not available");
        }
        File file=store.resolveMediaFile(item.mediaId);
        cancelWork("Superseded by a new playback item.");
        targetEntry=item.entryId; pendingVisit=true; consumeHistoryFrom=transition.consumeHistoryFrom;
        failureStatus=null;
        lastPlaybackId=playback.play(file.getAbsolutePath(),loopFor(s,item.entryId));
        if(receipt!=0) track(lastPlaybackId,receipt,PlaybackController.EventType.PLAYING);
    }

    private static MediaPlaylistStore.Item item(MediaPlaylistStore.Snapshot s,String id) {
        if(id!=null) for(MediaPlaylistStore.Item x:s.items) if(id.equals(x.entryId)) return x;
        return null;
    }

    private static PlaybackController.LoopMode loopFor(MediaPlaylistStore.Snapshot s,String id) {
        if(item(s,id)==null) return PlaybackController.LoopMode.NONE;
        return (s.mode==PlaylistPolicy.Mode.SINGLE ||
                (s.mode==PlaylistPolicy.Mode.RETURN_FIRST && s.items.get(0).entryId.equals(id)))
            ? PlaybackController.LoopMode.CONTINUOUS : PlaybackController.LoopMode.NONE;
    }

    private void onNativeEvent(PlaybackController.Event event) {
        synchronized(lock) {
            if (closed) return;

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
            if (lastPlaybackId<=0 || event.snapshot.playId!=lastPlaybackId) return;
            if(event.type==PlaybackController.EventType.PLAYING && pendingVisit) {
                NativeCommand original=nativeCommands.remove(lastPlaybackId);
                if(original!=null) finish(original.receipt,true,event.detail);
                if(consumeHistoryFrom>=0 && consumeHistoryFrom<=history.size()) {
                    history.subList(consumeHistoryFrom,history.size()).clear();
                } else if(committedEntry!=null && !committedEntry.equals(targetEntry)) {
                    history.add(committedEntry);
                    if(history.size()>512) history.remove(0);
                }
                committedEntry=targetEntry;
                pendingVisit=false;
            } else if(event.type==PlaybackController.EventType.ERROR && event.snapshot.phase==PlaybackController.Phase.ERROR) {
                if(pendingVisit) {
                    NativeCommand opening=nativeCommands.remove(lastPlaybackId);
                    if(opening!=null) finish(opening.receipt,false,event.detail);
                    pendingVisit=false;
                }
            } else if(event.type==PlaybackController.EventType.COMPLETED && event.commandId==lastPlaybackId) {
                final long ended=lastPlaybackId;
                owner.post(() -> naturalEnd(ended));
            }
        }
    }

    private void naturalEnd(long ended) {
        synchronized(lock) {
            if(closed || ended!=lastPlaybackId || playback.getState().playId!=ended
                    || playback.getState().phase!=PlaybackController.Phase.COMPLETED || pendingVisit) return;
            try {
                MediaPlaylistStore.Snapshot s=store.readPlaylist();
                PlaylistPolicy.Config conf=store.toPolicyConfig(s);
                follow(s,conf,PlaylistPolicy.naturalEnd(conf,committedEntry),0);
            } catch(UnsupportedOperationException e) {
                failureStatus="Still images can be saved but are not playable in this V1 build.";
                android.util.Log.w("V1Playback", failureStatus);
            } catch(IOException | IllegalArgumentException e) {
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

    @Override public void close() {
        synchronized(lock) {
            if(closed) return;
            closed=true;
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

