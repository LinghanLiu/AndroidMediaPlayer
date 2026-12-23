package amp.http;

import java.io.Closeable;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Local projection of an already-provisioned group engine. No peer identities, networking,
 * decode work, persistent selection, or web authentication are managed here.
 */
public final class PairedSyncControl implements SyncControlPorts, Closeable {
    public interface PeerEngine {
        /** Coherent, immutable cached view, safe to call from an HTTP thread. */
        Snapshot read();
        /** Cached verified selection only. This must not resolve paths, hash files or pick a fallback. */
        Selection selectedVideo();
        /** Enqueue work, return quickly, and complete the generation on success, rejection or timeout. */
        void start(Selection selected,long generation,Completion completion);
        /** Cancel older generations and safely leave/stop; never stop unrelated standalone playback. */
        void stop(long generation,Completion completion);
    }

    public interface Completion {
        /** Recheck immediately before local/peer scheduling or other side effects. */
        boolean isCurrent();
        /** Run only a bounded local, non-blocking dispatch/actuation atomically against STOP. No IO or waiting. */
        boolean runIfCurrent(Runnable localAction);
        /** Complete the requested operation, not just the enqueue, once. */
        void finish(boolean success);
    }

    public static final class Selection {
        public final String entryId, sha256;
        public final boolean video;
        public Selection(String entryId,String sha256,boolean video) {
            if(entryId==null || !entryId.matches("[A-Za-z0-9_-]{1,128}") ||
               (video && (sha256==null || !sha256.matches("[a-f0-9]{64}"))))
                throw new IllegalArgumentException("An explicit verified selection is required.");
            this.entryId=entryId;this.sha256=video?sha256:null;this.video=video;
        }
        private boolean same(Selection other) {
            return other!=null && video==other.video && entryId.equals(other.entryId) &&
                   Objects.equals(sha256,other.sha256);
        }
    }

    private final PeerEngine engine;
    private final ExecutorService serial=Executors.newSingleThreadExecutor(r->{
        Thread t=new Thread(r,"AMP-sync-control");t.setDaemon(true);return t;
    });
    private Attempt current;
    private long generation;
    private boolean failed,closed;

    public PairedSyncControl(PeerEngine engine) {this.engine=Objects.requireNonNull(engine);}

    private static Snapshot empty(Phase phase) {
        return new Snapshot(phase,Role.NONE,false,false,false,false,false);
    }
    @Override public synchronized Snapshot snapshot() {
        if(closed)return empty(Phase.DISABLED);
        Snapshot s=readEngine();
        if(s==null)return empty(Phase.UNAVAILABLE);
        Phase phase=s.phase;
        if(current!=null&&current.action==Action.START&&phase==Phase.READY&&
                !s.sessionActive)phase=Phase.PREPARING;
        else if(failed&&phase==Phase.READY&&!s.sessionActive)phase=Phase.ERROR;
        return phase==s.phase?s:new Snapshot(phase,s.role,s.peerConfigured,s.peerConnected,
                s.clockReady,s.prepared,s.sessionActive);
    }

    @Override public synchronized Outcome submit(Action action) {
        Objects.requireNonNull(action);
        if(closed)return Outcome.DISABLED;
        // A local STOP is permitted to invalidate our outstanding work even if the peer/config dropped.
        if(action==Action.STOP&&current!=null){
            if(current.action==Action.STOP)return Outcome.ACCEPTED;
            return enqueue(Action.STOP,null);
        }
        Snapshot s=readEngine();
        if(s==null||s.phase==Phase.UNAVAILABLE)return Outcome.UNAVAILABLE;
        if(s.phase==Phase.DISABLED)return Outcome.DISABLED;
        if(!s.peerConfigured||s.phase==Phase.UNPAIRED)return Outcome.UNPAIRED;
        if(action==Action.STOP)return enqueue(action,null);
        if(current!=null||s.sessionActive)return Outcome.BUSY;
        if(s.role!=Role.LEADER)return Outcome.ROLE_DENIED;
        if(!ready(s))return Outcome.NOT_READY;
        Selection selected=readSelection();
        if(selected==null)return Outcome.NO_SELECTED_MEDIA;
        if(!selected.video)return Outcome.UNSUPPORTED_MEDIA;
        return enqueue(action,selected);
    }

    private Snapshot readEngine() {
        try{return engine.read();}catch(RuntimeException unavailable){return null;}
    }

    private Selection readSelection() {
        try{return engine.selectedVideo();}catch(RuntimeException unavailable){return null;}
    }

    private static boolean ready(Snapshot s) {
        return s!=null&&s.phase==Phase.READY&&s.role==Role.LEADER&&s.peerConfigured&&
            s.peerConnected&&s.clockReady&&!s.sessionActive;
    }

    private Outcome enqueue(Action action,Selection selection) {
        // Called under this object's lock; one active attempt and at most one superseding STOP.
        Attempt op=new Attempt(action,selection,++generation);
        current=op;failed=false;
        serial.execute(()->run(op));
        return Outcome.ACCEPTED;
    }

    private void run(Attempt op) {
        if(!op.isCurrent())return;
        try{
            if(op.action==Action.START) {
                if(!ready(readEngine())||!op.selection.same(readSelection())) {
                    op.finish(false);return;
                }
                if(op.isCurrent())engine.start(op.selection,op.id,op);
            }else if(op.isCurrent())engine.stop(op.id,op);
        }catch(RuntimeException unavailable){op.finish(false);}
    }

    @Override public synchronized void close() {
        if(closed)return;
        closed=true;
        // Cancel/leave even if the last view is unavailable. Engine STOP must be safe when idle.
        enqueue(Action.STOP,null);
        serial.shutdown();
    }

    private final class Attempt implements Completion {
        final Action action;final Selection selection;final long id;
        Attempt(Action action,Selection selection,long id){
            this.action=action;this.selection=selection;this.id=id;
        }
        @Override public boolean isCurrent(){
            synchronized(PairedSyncControl.this){return current==this;}
        }
        @Override public boolean runIfCurrent(Runnable localAction){
            synchronized(PairedSyncControl.this){
                if(current!=this)return false;
                Objects.requireNonNull(localAction).run();
                return true;
            }
        }
        @Override public void finish(boolean success){
            synchronized(PairedSyncControl.this){
                if(current!=this)return;
                current=null;failed=!success;
            }
        }
    }
}

