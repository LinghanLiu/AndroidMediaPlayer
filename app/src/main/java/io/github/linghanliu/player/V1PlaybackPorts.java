package io.github.linghanliu.player;

import android.os.Handler;
import android.os.Looper;
import androidmediaplayer.playlist.MediaPlaylistStore;
import androidmediaplayer.playlist.PlaylistPolicy;
import amp.http.Routes;
import amp.http.StorePlayerPorts;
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
    private final MediaPlaylistStore store;
    private final PlaybackController playback;
    private final V1SurfacePreview preview;
    private final AndroidStillImageValidator imageValidator;
    private final Object lock=new Object();
    private final LinkedHashMap<Long,Receipt> outcomes=new LinkedHashMap<>();
    private final Map<Long,NativeCommand> nativeCommands=new HashMap<>();
    private final ArrayList<String> history=new ArrayList<>();
    private final PlaybackController.Listener listener=this::onNativeEvent;
    private boolean closed;
    private long nextCommand, stateSeq, lastPlaybackId, committedPlayId;
    private final DeferredPlaybackEof eof=new DeferredPlaybackEof();
    private String committedEntry, targetEntry, failureStatus;
    private boolean pendingVisit, policyRefreshPending, adHoc, activeOnDemand;
    private int consumeHistoryFrom=-1;

    private amp.http.PairedSyncControl.Selection syncCandidate;
    amp.http.PairedSyncControl.Selection selectedForGroup() {
        synchronized(lock) {
            if(closed||adHoc||playback.getState().playId!=lastPlaybackId||syncCandidate==null) return null;
            String actual=targetEntry==null?committedEntry:targetEntry;
            return syncCandidate.entryId.equals(actual)?syncCandidate:null;
        }
    }

    V1PlaybackPorts(MediaPlaylistStore store, PlaybackController playback,V1SurfacePreview preview,AndroidStillImageValidator imageValidator) {
        this.store=store; this.playback=playback; this.preview=preview; this.imageValidator=imageValidator;
        playback.addListener(listener);
        configurationChanged(); // Read the persisted display mode also before a first Web play.
    }

    @Override public Routes.State state() throws Routes.Failure {
        synchronized(lock) {
            if (closed) throw new Routes.Failure(503, "unavailable", "Playback owner is closed.");
            try {
                MediaPlaylistStore.PlaybackSnapshot snapshot=store.readPlaybackConfig();
                PlaybackController.Snapshot p=playback.getState();
                String active=p.playId == lastPlaybackId && lastPlaybackId > 0
                    ? (targetEntry != null ? targetEntry : committedEntry) : null;
                return new Routes.State(failureStatus == null ? p.phase.name().toLowerCase(Locale.ROOT) : "error",
                    active, p.positionMs, p.durationMs, Math.round(100f*p.volume),
                    MediaPlaylistStore.modeName(snapshot.settings.repeatMode), ++stateSeq, snapshot.playlist.playlistVersion, p.blank, p.mediaKind);
            } catch(IOException e) {
                throw new Routes.Failure(503, "unavailable", "Playlist storage is unavailable.");
            }
        }
    }

    private volatile java.util.function.BooleanSupplier groupOwns=()->false;
    void guardForGroup(java.util.function.BooleanSupplier guard){groupOwns=guard;}
    private static boolean changesTransport(String action){return "play".equals(action)||"next".equals(action)||"previous".equals(action)||"pause".equals(action)||"resume".equals(action)||"stop".equals(action)||"seek".equals(action); }
    @Override public long submit(Routes.Command c) throws Routes.Failure {
        if(changesTransport(c.action)&&groupOwns.getAsBoolean())throw new Routes.Failure(409,"sync_owns_player","Stop the synchronized session first.");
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
                stopActive(0,"Superseded by the local Stop control.");
            }
        });
    }

    void operatorOpen(String uri,String imageMime) {
        owner.post(() -> {
            synchronized(lock) {
                if(closed) return;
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
                try { applyDisplay(store.readPlaybackConfig()); }
                catch(IOException failure) { android.util.Log.w("V1Playback","Could not apply display settings"); }
                reconcileActiveLoop();
            }
        });
    }

    private void applyDisplay(MediaPlaylistStore.PlaybackSnapshot s) {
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

    @Override public void requestPreview() { preview.request(); }

    @Override public Routes.PreviewFrame previewFrame() {
        V1SurfacePreview.Frame frame=preview.frame();
        return frame==null?null:new Routes.PreviewFrame(frame.jpeg,frame.capturedAtNs,frame.width,frame.height,frame.mediaKind);
    }
    private void execute(Routes.Command c,long id) {
        synchronized(lock) {
            if (closed) { finish(id,false,"Playback owner is closed."); return; }
            try {
                if(changesTransport(c.action)&&groupOwns.getAsBoolean()){finish(id,false,"Stop the synchronized session first.");return;}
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
                        track(playback.resume(),id,PlaybackController.EventType.PLAYING); break;
                    case "stop":
                        stopActive(id,"Superseded by Stop."); break;
                    case "seek":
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
        MediaPlaylistStore.Item item=item(s.playlist,transition.targetId);
        if(item==null) throw new IOException("Unresolved playlist entry");
        MediaPlaylistStore.Item previous=item(s.playlist,committedEntry);
        boolean different=previous==null || !previous.mediaId.equals(item.mediaId);
        boolean animate=different && transition.action==PlaylistPolicy.Action.START;
        PlaylistPolicy.Media kind=null;
        for(PlaylistPolicy.Entry e:conf.entries) if(e.id.equals(item.entryId)) { kind=e.media;break; }
        syncCandidate=null;
        for(MediaPlaylistStore.MediaRecord r:store.media()) {
            if(item.mediaId.equals(r.mediaId)){
                syncCandidate=new amp.http.PairedSyncControl.Selection(item.entryId,
                    kind==PlaylistPolicy.Media.VIDEO?r.sha256:null,kind==PlaylistPolicy.Media.VIDEO);
                break;
            }
        }
        boolean image=kind==PlaylistPolicy.Media.STILL_IMAGE;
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
        MediaPlaylistStore.MediaHold lease=store.holdMedia(item.mediaId);
        boolean submitted=false;
        try {
            cancelWork("Superseded by a new playback item.");
            adHoc=false; activeOnDemand=s.settings.repeatMode==PlaylistPolicy.Mode.ON_DEMAND; targetEntry=item.entryId; pendingVisit=true; consumeHistoryFrom=transition.consumeHistoryFrom;
            failureStatus=null;
            applyDisplay(s);
            eof.start();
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

    private static PlaybackController.LoopMode loopFor(MediaPlaylistStore.PlaybackSnapshot s,String id) {
        if(item(s.playlist,id)==null) return PlaybackController.LoopMode.NONE;
        return (s.settings.repeatMode==PlaylistPolicy.Mode.SINGLE ||
                (s.settings.repeatMode==PlaylistPolicy.Mode.RETURN_FIRST &&
                 s.playlist.items.get(0).entryId.equals(id)))
            ? PlaybackController.LoopMode.CONTINUOUS : PlaybackController.LoopMode.NONE;
    }
    private static PlaybackController.LoopMode adHocLoop(MediaPlaylistStore.PlaybackSnapshot s) {
        return s.settings.repeatMode==PlaylistPolicy.Mode.SINGLE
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
                final long ended=lastPlaybackId;
                owner.post(() -> naturalEnd(ended));
            }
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





