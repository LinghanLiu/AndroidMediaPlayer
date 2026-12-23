package amp.timebase;

import java.util.ArrayDeque;
import java.util.Arrays;

/** Opt-in interval estimator. Transport owns epoch, generation and probe correlation. */
public final class BoundedClock {
    private static final long MS=1_000_000L, SECOND=1_000*MS, MAX_RTT=40*MS, DRIFT_PPM=200;
    private static final long HISTORY=90*SECOND, RECENT_BUCKET=SECOND, GUARD=100_000;
    private final ArrayDeque<Sample> history=new ArrayDeque<>();
    private long last=Long.MIN_VALUE;
    private static final class Sample{
        final long at, rtt, low, high;
        Sample(long at,long rtt,long low,long high){this.at=at;this.rtt=rtt;this.low=low;this.high=high;}
    }
    public enum Failure { UNLOCKED, STALE, INCONSISTENT, UNCERTAIN, LATE, RANGE }
    public static final class Refused extends Exception{
        private static final long serialVersionUID=1L;
        public final Failure reason;
        Refused(Failure reason){super(reason.name());this.reason=reason;}
    }
    public static final class Offset{
        public final long lowNs,highNs,spanNs;
        Offset(long low,long high,long span){lowNs=low;highNs=high;spanNs=span;}
        public long center() {return (lowNs&highNs)+((lowNs^highNs)>>1);}
    }
    public static final class Launch{
        public final long followerDeadlineNs,uncertaintyNs;
        Launch(long deadline,long uncertainty){followerDeadlineNs=deadline;uncertaintyNs=uncertainty;}
    }
    public static final class Drift{
        public final long lowPpm,highPpm,spanNs;
        Drift(long low,long high,long span){lowPpm=low;highPpm=high;spanNs=span;}
    }
    public synchronized boolean observe(long t1,long t2,long t3,long t4){
        try{
            if(t1>t4||t2>t3||t4<=last)return false;
            long local=Math.subtractExact(t4,t1), remote=Math.subtractExact(t3,t2);
            long rtt=Math.subtractExact(local,remote);
            if(rtt<0||rtt>MAX_RTT||local>2*MAX_RTT)return false;
            long slack=rateAllowance(local);
            long low=Math.subtractExact(Math.subtractExact(t3,t4),slack);
            long high=Math.addExact(Math.subtractExact(t2,t1),slack);
            if(low>high)return false;
            if(last!=Long.MIN_VALUE&&Math.subtractExact(t4,last)>3*SECOND)history.clear();
            last=t4;
            history.addLast(new Sample(t4,rtt,low,high));
            while(history.size()>400||Math.subtractExact(t4,history.getFirst().at)>HISTORY)history.removeFirst();
            return true;
        }catch(ArithmeticException invalid){return false;}
    }
    public synchronized Offset recent(long now)throws Refused{
        try{
            if(history.isEmpty())throw new Refused(Failure.UNLOCKED);
            if(now<last||Math.subtractExact(now,last)>SECOND)throw new Refused(Failure.STALE);
            Sample[] samples=select(now,RECENT_BUCKET,3);
            if(Arrays.stream(samples).anyMatch(java.util.Objects::isNull))throw new Refused(Failure.UNLOCKED);
            long span=Math.subtractExact(samples[0].at,samples[2].at);
            if(span<1_200*MS)throw new Refused(Failure.UNLOCKED);
            long low=Long.MIN_VALUE, high=Long.MAX_VALUE;
            for(Sample sample:samples){
                long allowance=Math.addExact(GUARD,rateAllowance(Math.subtractExact(now,sample.at)));
                low=Math.max(low,Math.subtractExact(sample.low,allowance));
                high=Math.min(high,Math.addExact(sample.high,allowance));
            }
            if(low>high)throw new Refused(Failure.INCONSISTENT);
            return new Offset(low,high,span);
        }catch(ArithmeticException invalid){throw new Refused(Failure.RANGE);}
    }
    public synchronized Launch plan(long now,long leaderDeadline,long minLead,long maxBudget)throws Refused{
        try{
            if(minLead<0||maxBudget<=0)throw new IllegalArgumentException("invalid scheduling bounds");
            Offset offset=recent(now);
            long deadline=Math.subtractExact(leaderDeadline,offset.center());
            long lead=Math.subtractExact(deadline,now);
            if(lead>2*SECOND)throw new Refused(Failure.RANGE);
            if(lead<minLead)throw new Refused(Failure.LATE);
            long uncertainty=Math.addExact(Math.subtractExact(offset.highNs,offset.center()),rateAllowance(lead));
            if(uncertainty>maxBudget)throw new Refused(Failure.UNCERTAIN);
            if(lead<Math.addExact(minLead,uncertainty))throw new Refused(Failure.LATE);
            return new Launch(deadline,uncertainty);
        }catch(ArithmeticException invalid){throw new Refused(Failure.RANGE);}
    }
    /** Separate long window; lack of slope evidence never fills in a guessed drift. */
    public synchronized Drift longDrift(long now)throws Refused {
        recent(now);
        try{
            Sample[] chosen=select(now,12*SECOND,6);
            long low=-DRIFT_PPM, high=DRIFT_PPM, span=0;
            for(Sample a:chosen)for(Sample b:chosen){
                if(a==null||b==null||b.at<=a.at)continue;
                long delta=Math.subtractExact(b.at,a.at);
                if(delta<20*SECOND)continue;
                span=Math.max(span,delta);
                long n1=Math.subtractExact(Math.subtractExact(b.low,a.high),2*GUARD);
                long n2=Math.addExact(Math.subtractExact(b.high,a.low),2*GUARD);
                low=Math.max(low,Math.floorDiv(Math.multiplyExact(n1,1_000_000L),delta));
                high=Math.min(high,-Math.floorDiv(Math.negateExact(Math.multiplyExact(n2,1_000_000L)),delta));
            }
            if(low>high)throw new Refused(Failure.INCONSISTENT);
            if(span<20*SECOND||high-low>100)throw new Refused(Failure.UNCERTAIN);
            return new Drift(low,high,span);
        }catch(ArithmeticException invalid){throw new Refused(Failure.RANGE);}
    }
    private Sample[] select(long now,long width,int bins){
        Sample[] out=new Sample[bins];
        for(Sample sample:history){
            if(sample.at>now)continue;
            long offset=Math.subtractExact(now,sample.at)/width;
            if(offset>=bins)continue;
            int i=(int)offset;
            if(out[i]==null||sample.rtt<out[i].rtt||(sample.rtt==out[i].rtt&&sample.at>out[i].at))out[i]=sample;
        }
        return out;
    }
    private static long rateAllowance(long duration){
        return Math.addExact(Math.multiplyExact(duration,DRIFT_PPM),999_999L)/1_000_000L;
    }
}