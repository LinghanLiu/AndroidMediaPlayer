package amp.timebase;

public final class BoundedClockTest{
    private static final long MS=1_000_000L, DELTA=70_000*MS;
    private static int checks;
    public static void main(String[]args)throws Exception{
        BoundedClock bounds=new BoundedClock();
        SyncClock legacy=new SyncClock(SyncClock.Config.defaults());legacy.beginEpoch(3,1);
        long now=0;
        // Synthetic distribution matching only observed minimum RTT and accepted sample count.
        // The old core discarded all refresh candidates outside one global low-RTT burst.
        for(int i=1;i<=35;i++){
            long t1=i*180*MS, rtt=i>=30?3_068_000L:4_700_000L+(i%5)*100_000L;
            long fwd=rtt*8/10, reverse=rtt-fwd,t2=t1+fwd+DELTA,t3=t2+60_000L,t4=t1+rtt+60_000L;
            if(!bounds.observe(t1,t2,t3,t4))throw new AssertionError("synthetic sample");
            legacy.observe(3,1,t1,t2,t3,t4);
            now=t4;
        }
        check(!legacy.locked(now),"global minimum burst leaves no fit span in synthetic trace");
        BoundedClock.Offset offset=bounds.recent(now);
        check(offset.spanNs>=1200*MS && offset.lowNs<=DELTA&&offset.highNs>=DELTA,
              "distributed bins lock bounded near-term offset even under deliberate path asymmetry");
        long target=now+DELTA+1200*MS;
        BoundedClock.Launch launch=bounds.plan(now,target,150*MS,5*MS);
        check(Math.abs(launch.followerDeadlineNs-(target-DELTA))<=launch.uncertaintyNs
              && launch.uncertaintyNs<=5*MS,"reported deadline bound contains known synthetic true deadline");
        long fresh=now;
        rejects(BoundedClock.Failure.UNCERTAIN,()->bounds.longDrift(fresh));
        rejects(BoundedClock.Failure.STALE,()->bounds.plan(fresh+1100*MS,target,150*MS,5*MS));
        rejects(BoundedClock.Failure.UNCERTAIN,()->bounds.plan(fresh,target,150*MS,50_000));
        rejects(BoundedClock.Failure.LATE,()->bounds.plan(fresh,fresh+DELTA,150*MS,5*MS));

        BoundedClock inconsistent=new BoundedClock();
        long now2=0;
        for(int i=1;i<=35;i++){
            long t=i*180*MS, d=i<25?DELTA:DELTA+50*MS;
            long a=t+d+MS; now2=t+2*MS; inconsistent.observe(t,a,a,now2);
        }
        long bad=now2;
        rejects(BoundedClock.Failure.INCONSISTENT,()->inconsistent.recent(bad));

        BoundedClock longRun=new BoundedClock();
        long last=0;
        for(int i=1;i<=340;i++){
            long t=i*200*MS, drift=t*80/1_000_000L;
            long t2=t+DELTA+drift+1_000_000L;last=t+2*MS;
            longRun.observe(t,t2,t2,last);
        }
        BoundedClock.Drift drift=longRun.longDrift(last);
        check(drift.spanNs>=20_000*MS&&drift.lowPpm<=80&&drift.highPpm>=80,"long-running drift band contains simulated 80ppm");
        System.out.println("BoundedClock: "+checks+" checks passed; aggregate-shaped synthetic input, NOT captured route replay.");
    }
    private static void check(boolean result,String label){if(!result)throw new AssertionError(label);checks++;}
    private interface Work{void run()throws Exception;}
    private static void rejects(BoundedClock.Failure expected,Work work)throws Exception{
        try{work.run();}catch(BoundedClock.Refused denied){check(denied.reason==expected,"expected "+expected+", got "+denied.reason);return;}
        throw new AssertionError("Expected "+expected);
    }
}