package amp.videosync;

import java.util.Objects;

/** Opt-in group barrier. Invoke only after PeerLink verified both peers. All callbacks must be serialized by caller. */
public final class GroupBarrier {
    public enum Phase { OFFLINE, LINKED, PREPARING, READY, ARMED, COMMITTED, PLAYING, ERROR }
    public enum Action { WAIT, START_NATIVE, STOP_NATIVE }
    private static final long MS=1_000_000L, MIN_LEAD=500*MS, MAX_LEAD=2_000*MS, MAX_LATE=30*MS, LEASE=450*MS;
    private Phase phase=Phase.OFFLINE;
    private long epoch,ticket,deadline,sequence,lastLease;
    private String sha="";
    private long pts;
    private boolean localReady,peerReady,clockReady,peerArmed,started;
    public synchronized void link(long epoch){
        if(epoch<=0||epoch==this.epoch||started||phase==Phase.PLAYING)throw new IllegalArgumentException("fresh authenticated epoch expected");
        this.epoch=epoch;sequence=ticket=deadline=lastLease=pts=0;phase=Phase.LINKED;sha="";
        localReady=peerReady=clockReady=peerArmed=started=false;
    }
    public synchronized boolean prepare(long epoch,long seq,String mediaHash,long ptsUs){
        if(phase!=Phase.LINKED||!current(epoch,seq)||mediaHash==null||!mediaHash.matches("[a-f0-9]{64}")||ptsUs<0)return false;
        sequence=ticket=seq;sha=mediaHash;pts=ptsUs;phase=Phase.PREPARING;
        return true;
    }
    public synchronized boolean readiness(long epoch,long prepareTicket,String testedHash,long testedPtsUs,
                                           boolean localPrepared,boolean peerPrepared,boolean timebaseReady){
        if(epoch!=this.epoch||prepareTicket!=ticket||phase!=Phase.PREPARING||!sha.equals(testedHash)||pts!=testedPtsUs)return false;
        localReady=localPrepared;peerReady=peerPrepared;clockReady=timebaseReady;
        if(localReady&&peerReady&&clockReady)phase=Phase.READY;
        return phase==Phase.READY;
    }
    public synchronized boolean arm(long epoch,long seq,long prepareTicket,long now,long targetLocalNs){
        if(phase!=Phase.READY||prepareTicket!=ticket||!current(epoch,seq))return false;
        final long gap;
        try{gap=Math.subtractExact(targetLocalNs,now);}catch(ArithmeticException invalid){return false;}
        if(gap<MIN_LEAD||gap>MAX_LEAD)return false;
        sequence=seq;deadline=targetLocalNs;phase=Phase.ARMED;
        return true;
    }
    public synchronized boolean peerArmed(long epoch,long armSeq){
        if(epoch!=this.epoch||armSeq!=sequence||phase!=Phase.ARMED)return false;
        return peerArmed=true;
    }
    public synchronized boolean commit(long epoch,long armSeq,long generation,long now){
        if(phase!=Phase.ARMED||!peerArmed||this.epoch!=epoch||sequence!=armSeq||ticket!=generation||now>deadline-150*MS)return false;
        lastLease=now;phase=Phase.COMMITTED;return true;
    }
    public synchronized boolean pulse(long epoch,long seq,long generation,long now){
        if(!current(epoch,seq)||ticket!=generation||(phase!=Phase.COMMITTED&&phase!=Phase.PLAYING)
                ||elapsed(now,lastLease)>LEASE)return false;
        sequence=seq;lastLease=now;return true;
    }
    public synchronized Action tick(long now){
        if(phase!=Phase.COMMITTED&&phase!=Phase.PLAYING)return Action.WAIT;
        if(elapsed(now,lastLease)>LEASE||
                (phase==Phase.COMMITTED&&now>=deadline&&elapsed(now,deadline)>MAX_LATE)){
            phase=Phase.ERROR;started=false;return Action.STOP_NATIVE;
        }
        if(phase==Phase.COMMITTED&&now>=deadline) {
            phase=Phase.PLAYING;started=true;return Action.START_NATIVE;
        }
        return Action.WAIT;
    }
    public synchronized Action disconnect(long epoch){
        if(epoch!=this.epoch)return Action.WAIT;
        boolean release=phase!=Phase.OFFLINE&&phase!=Phase.LINKED;
        phase=Phase.OFFLINE;started=false;
        return release?Action.STOP_NATIVE:Action.WAIT;
    }
    public synchronized Phase phase(){return phase;}
    public synchronized String sha(){return sha;}
    private boolean current(long epoch,long seq){return this.epoch==epoch&&seq>sequence;}
    private static long elapsed(long now,long prior){try{long d=Math.subtractExact(now,prior);return d<0?Long.MAX_VALUE:d;}
        catch(ArithmeticException invalid){return Long.MAX_VALUE;}}
}