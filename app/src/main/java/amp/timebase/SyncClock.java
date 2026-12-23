package amp.timebase;

import java.math.BigInteger;
import java.util.*;

/** Follower-side monotonic clock estimator. No wall time, transport or presentation API. */
public final class SyncClock {
    private static final long BILLION=1_000_000_000L;
    public enum Observation { ACCEPTED, EPOCH_MISMATCH, BAD_TIMESTAMPS, REORDERED, RTT_LIMIT, OFFSET_OUTLIER }
    public enum Problem { EPOCH_MISMATCH, NOT_LOCKED, STALE, LOCAL_TIME_REVERSED, DRIFT_UNTRUSTED, TOO_LATE, TOO_FAR, RANGE }
    public static final class Unavailable extends Exception {
        private static final long serialVersionUID=1L;
        public final Problem problem;
        Unavailable(Problem problem){super(problem.name());this.problem=problem;}
    }
    public static final class Config {
        public final long maxRttNs, lowRttSlackNs, maxResidualNs, windowNs, staleNs, lockSpanNs, maxLeadNs, maxDriftPpb;
        public final int minSamples, maxSamples;
        public Config(long maxRttNs,long lowRttSlackNs,long maxResidualNs,long windowNs,long staleNs,
                      long lockSpanNs,long maxLeadNs,long maxDriftPpb,int minSamples,int maxSamples) {
            if(maxRttNs<=0 || lowRttSlackNs<0 || lowRttSlackNs>maxRttNs || maxResidualNs<=0 ||
               lockSpanNs<=0 || staleNs<lockSpanNs || windowNs<staleNs || maxLeadNs<=0 ||
               maxDriftPpb<=0 || maxDriftPpb>=BILLION || minSamples<3 || maxSamples<minSamples || maxSamples>128)
                throw new IllegalArgumentException("invalid timebase bounds");
            this.maxRttNs=maxRttNs;this.lowRttSlackNs=lowRttSlackNs;this.maxResidualNs=maxResidualNs;
            this.windowNs=windowNs;this.staleNs=staleNs;this.lockSpanNs=lockSpanNs;this.maxLeadNs=maxLeadNs;
            this.maxDriftPpb=maxDriftPpb;this.minSamples=minSamples;this.maxSamples=maxSamples;
        }
        public static Config defaults() {
            return new Config(40_000_000L,500_000L,2_000_000L,20*BILLION,4*BILLION,
                              BILLION,8*BILLION,200_000,4,48);
        }
    }
    public static final class Estimate {
        public final long leaderNs, offsetNs, driftPpb, uncertaintyNs;
        public final boolean monotonicClamp, driftSaturated;
        private Estimate(long leaderNs,long offsetNs,long driftPpb,long uncertaintyNs,boolean monotonicClamp,boolean driftSaturated) {
            this.leaderNs=leaderNs;this.offsetNs=offsetNs;this.driftPpb=driftPpb;
            this.uncertaintyNs=uncertaintyNs;this.monotonicClamp=monotonicClamp;this.driftSaturated=driftSaturated;
        }
    }
    public static final class Launch {
        public final long epoch, generation, leaderTargetNs, followerDeadlineNs, uncertaintyNs;
        private Launch(long epoch,long generation,long leaderTargetNs,long followerDeadlineNs,long uncertaintyNs){
            this.epoch=epoch;this.generation=generation;this.leaderTargetNs=leaderTargetNs;
            this.followerDeadlineNs=followerDeadlineNs;this.uncertaintyNs=uncertaintyNs;
        }
    }
    private static final class Sample {
        final long at, offset, rtt, received;
        Sample(long at,long offset,long rtt,long received){this.at=at;this.offset=offset;this.rtt=rtt;this.received=received;}
    }
    private static final class Model {
        final long ref, offset, drift, received, baseError;
        final boolean saturated;
        Model(long ref,long offset,long drift,long received,long baseError,boolean saturated) {
            this.ref=ref;this.offset=offset;this.drift=drift;this.received=received;this.baseError=baseError;this.saturated=saturated;
        }
        long predictOffset(long t) {
            return Math.addExact(offset,mulDiv(Math.subtractExact(t,ref),drift,BILLION,false));
        }
    }
    private final Config config;
    private final Deque<Sample> history=new ArrayDeque<>();
    private long epoch, generation, lastReceipt, lastLocal, lastLeader;
    private boolean active, receiptSet, served;
    private Model model;
    public SyncClock(Config config) {this.config=Objects.requireNonNull(config);}

    /** Caller identifies authoritative session and makes generation unique for every reconnect. */
    public synchronized void beginEpoch(long epoch,long generation) {
        if(active && this.epoch==epoch && this.generation==generation) return;
        this.epoch=epoch;this.generation=generation;active=true;
        history.clear();model=null;receiptSet=false;served=false;
    }

    /** t1/t4 follower send/receive; t2/t3 leader receive/send. Units: monotonic nanoseconds. */
    public synchronized Observation observe(long epoch,long generation,long t1,long t2,long t3,long t4){
        if(!matches(epoch,generation))return Observation.EPOCH_MISMATCH;
        if(t4<=t1 || t3<t2)return Observation.BAD_TIMESTAMPS;
        if(receiptSet && t4<=lastReceipt)return Observation.REORDERED;
        try{
            long localSpan=Math.subtractExact(t4,t1), leaderSpan=Math.subtractExact(t3,t2);
            long rtt=Math.subtractExact(localSpan,leaderSpan);
            if(rtt<0)return Observation.BAD_TIMESTAMPS;
            if(rtt>config.maxRttNs)return Observation.RTT_LIMIT;
            long at=Math.addExact(t1,localSpan/2);
            long offset=big(t2).subtract(big(t1)).add(big(t3).subtract(big(t4)))
                .divide(BigInteger.valueOf(2)).longValueExact();
            // Reject an offset whose affine mapping cannot represent the sampled monotonic time.
            Math.addExact(at,offset);
            if(model!=null && !model.saturated && t4>=model.received && age(t4,model.received)<=config.staleNs) {
                long predicted=model.predictOffset(at);
                long tolerance=satAdd(config.maxResidualNs,satAdd(model.baseError,rtt/2));
                if(absDiff(offset,predicted)>tolerance)return Observation.OFFSET_OUTLIER;
            }
            while(!history.isEmpty() && age(t4,history.peekFirst().received)>config.windowNs) history.removeFirst();
            // After a quiet gap, reacquire against a fresh sample cohort, not the previous path.
            if(receiptSet && age(t4,lastReceipt)>config.staleNs) history.clear();
            history.addLast(new Sample(at,offset,rtt,t4));
            while(history.size()>config.maxSamples)history.removeFirst();
            lastReceipt=t4;receiptSet=true;
            model=fit();
            return Observation.ACCEPTED;
        } catch(ArithmeticException ex){return Observation.BAD_TIMESTAMPS;}
    }

    public synchronized boolean locked(long followerNow) {
        return model!=null && !model.saturated && followerNow>=model.received && age(followerNow,model.received)<=config.staleNs;
    }

    /** Streaming estimate for increasing local arguments. Across model updates, hold rather than go backwards. */
    public synchronized Estimate estimateLeaderNs(long followerNow) throws Unavailable {
        if(served && followerNow<lastLocal)throw new Unavailable(Problem.LOCAL_TIME_REVERSED);
        Model m=requireModel(followerNow);
        try{
            long predicted=Math.addExact(followerNow,m.predictOffset(followerNow));
            long value=served?Math.max(lastLeader,predicted):predicted;
            long err=satAdd(errorAt(m,followerNow),absDiff(value,predicted));
            Estimate result=new Estimate(value,Math.subtractExact(value,followerNow),m.drift,err,value!=predicted,m.saturated);
            served=true;lastLocal=followerNow;lastLeader=value;
            return result;
        } catch(ArithmeticException ex){throw new Unavailable(Problem.RANGE);}
    }

    /** Convert an absolute future leader target to a follower deadline; reject late/uncertain schedules. */
    public synchronized Launch plan(long epoch,long generation,long followerNow,long targetLeaderNs,long minLeadNs)
        throws Unavailable {
        if(!matches(epoch,generation))throw new Unavailable(Problem.EPOCH_MISMATCH);
        if(minLeadNs<0)throw new IllegalArgumentException("negative lead");
        if(served && followerNow<lastLocal)throw new Unavailable(Problem.LOCAL_TIME_REVERSED);
        Model m=requireModel(followerNow);
        try{
            if(m.saturated)throw new Unavailable(Problem.DRIFT_UNTRUSTED);
            long mappedNow=Math.addExact(followerNow,m.predictOffset(followerNow));
            if(targetLeaderNs<=mappedNow || (served && targetLeaderNs<=lastLeader))
                throw new Unavailable(Problem.TOO_LATE);
            if(age(targetLeaderNs,mappedNow)>config.maxLeadNs)throw new Unavailable(Problem.TOO_FAR);
            long mappedRef=Math.addExact(m.ref,m.offset);
            long deadline=Math.addExact(m.ref,mulDiv(Math.subtractExact(targetLeaderNs,mappedRef),BILLION,
                                                     BILLION+m.drift,true));
            if(age(deadline,followerNow)>config.maxLeadNs)throw new Unavailable(Problem.TOO_FAR);
            long clampError=served && lastLeader>mappedNow ? absDiff(lastLeader,mappedNow) : 0;
            long uncertainty=satAdd(errorAt(m,deadline),clampError);
            if(deadline<=followerNow || age(deadline,followerNow)<=satAdd(minLeadNs,uncertainty))
                throw new Unavailable(Problem.TOO_LATE);
            return new Launch(epoch,generation,targetLeaderNs,deadline,uncertainty);
        } catch(ArithmeticException ex){throw new Unavailable(Problem.RANGE);}
    }

    public synchronized boolean isCurrent(Launch launch) {
        return launch!=null && matches(launch.epoch,launch.generation);
    }

    private Model requireModel(long now) throws Unavailable {
        if(model==null)throw new Unavailable(Problem.NOT_LOCKED);
        if(now<model.received)throw new Unavailable(Problem.LOCAL_TIME_REVERSED);
        if(age(now,model.received)>config.staleNs)throw new Unavailable(Problem.STALE);
        return model;
    }
    private Model fit(){
        long min=Long.MAX_VALUE;
        for(Sample s:history) min=Math.min(min,s.rtt);
        List<Sample> selected=new ArrayList<>();
        long cutoff=satAdd(min,config.lowRttSlackNs);
        for(Sample s:history)if(s.rtt<=cutoff)selected.add(s);
        if(selected.size()<config.minSamples)return null;
        selected.sort(Comparator.comparingLong(s -> s.at));
        Sample ref=selected.get(selected.size()-1);
        if(age(ref.at,selected.get(0).at)<config.lockSpanNs)return null;

        // Robust median of long-baseline pair slopes; short-baseline jitter is excluded.
        List<Long> slopes=new ArrayList<>();
        for(int i=0;i<selected.size();i++)for(int j=i+1;j<selected.size();j++){
            Sample a=selected.get(i), b=selected.get(j);
            long span=age(b.at,a.at);
            if(span<Math.max(1,config.lockSpanNs/2))continue;
            BigInteger slope=big(b.offset).subtract(big(a.offset)).multiply(big(BILLION)).divide(big(span));
            long marker=config.maxDriftPpb+1;
            slopes.add(slope.max(big(-marker)).min(big(marker)).longValueExact());
        }
        long rawDrift=slopes.isEmpty()?0:median(slopes);
        boolean saturated=Math.abs(rawDrift)>config.maxDriftPpb;
        long drift=Math.max(-config.maxDriftPpb,Math.min(config.maxDriftPpb,rawDrift));
        List<Long> offsets=new ArrayList<>();
        long worstRtt=0, latest=ref.received;
        for(Sample s:selected) {
            // Implausible but arithmetically valid extreme clock offsets cannot form a usable model.
            try {offsets.add(Math.addExact(s.offset,mulDiv(Math.subtractExact(ref.at,s.at),drift,BILLION,false)));}
            catch(ArithmeticException ex){return null;}
            worstRtt=Math.max(worstRtt,s.rtt);latest=Math.max(latest,s.received);
        }
        long offset=median(offsets);
        List<Long> deviations=new ArrayList<>();
        for(long v:offsets)deviations.add(absDiff(v,offset));
        long baseError=satAdd(worstRtt/2,median(deviations));
        return new Model(ref.at,offset,drift,latest,baseError,saturated);
    }

    private long errorAt(Model m,long future) {
        if(m.saturated)return Long.MAX_VALUE;
        long horizon=age(future,m.received);
        long remaining=mulDiv(horizon,config.maxDriftPpb+Math.abs(m.drift),BILLION,true);
        return satAdd(m.baseError,remaining);
    }
    private boolean matches(long e,long g){return active && epoch==e && generation==g;}
    private static long median(List<Long> values){Collections.sort(values);return values.get(values.size()/2);}
    private static BigInteger big(long v){return BigInteger.valueOf(v);}
    static long mulDiv(long a,long b,long c,boolean ceil){
        BigInteger[] qr=big(a).multiply(big(b)).divideAndRemainder(big(c));
        if(ceil && qr[1].signum()>0)qr[0]=qr[0].add(BigInteger.ONE);
        return qr[0].longValueExact();
    }
    private static long age(long later,long before) {
        if(later<=before)return 0;
        try{return Math.subtractExact(later,before);}catch(ArithmeticException e){return Long.MAX_VALUE;}
    }
    private static long absDiff(long a,long b){return a>=b ? age(a,b) : age(b,a);}
    private static long satAdd(long a,long b){
        try{return Math.addExact(a,b);}catch(ArithmeticException e){return Long.MAX_VALUE;}
    }
}

