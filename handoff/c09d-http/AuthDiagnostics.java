package amp.http;

import java.util.Arrays;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/** Opt-in, in-process, one-shot timing; never include HTTP headers, strings, bodies or keys. */
public final class AuthDiagnostics {
    public enum Phase { HEADER_WAIT, SOCKET_BODY, JSON_PARSE, PROVIDER_LOOKUP, DERIVE, SESSION_COOKIE, WRITE_AND_FLUSH }
    public static final class Sample {
        public final int status;
        public final boolean responseFlushed;
        public final long totalWallNs, deriveCpuNs;
        public final String provider;
        private final long[] times;
        private Sample(int status,boolean responseFlushed,long totalWallNs,long deriveCpuNs,String provider,long[] times){
            this.status=status;this.responseFlushed=responseFlushed;this.totalWallNs=totalWallNs;
            this.deriveCpuNs=deriveCpuNs;this.provider=provider;this.times=times.clone();
        }
        /** -1 means the stage did not occur/was not measured. */
        public long wallNs(Phase phase){return times[phase.ordinal()];}
        /** Safe for optional local diagnostics only. No location/clock origin, identifiers or credential lengths. */
        @Override public String toString(){
            StringBuilder s=new StringBuilder("auth_timing status=").append(status)
                .append(" flushed=").append(responseFlushed).append(" total_wall_ns=").append(totalWallNs);
            for(Phase phase:Phase.values())s.append(' ').append(phase.name()).append("_wall_ns=").append(wallNs(phase));
            return s.append(" derive_cpu_ns=").append(deriveCpuNs).append(" provider=").append(provider).toString();
        }
    }
    public static final long ARM_WINDOW_MS=90_000;
    private enum Arming { DISARMED, ARMED, CLAIMED, COMPLETED, CANCELLED }
    private Arming arming=Arming.DISARMED;
    private long armedAtNs;
    private final LongSupplier threadCpuNs;
    private final Consumer<Sample> sink;
    /** Initially disarmed. Option: use () -> -1 for no thread CPU clock. */
    public AuthDiagnostics(LongSupplier threadCpuNs,Consumer<Sample> sink){
        this.threadCpuNs=Objects.requireNonNull(threadCpuNs);this.sink=Objects.requireNonNull(sink);
    }
    /** Explicitly arm one observation. A used/cancelled/expired collector cannot be rearmed. */
    public synchronized boolean arm(){
        if(arming!=Arming.DISARMED)return false;
        armedAtNs=System.nanoTime();arming=Arming.ARMED;return true;
    }
    /** Prevent a pending or in-flight observation from reaching the redacted sink. */
    public synchronized boolean cancel(){
        if(arming==Arming.COMPLETED || arming==Arming.CANCELLED)return false;
        arming=Arming.CANCELLED;return true;
    }
    private synchronized boolean canClaim(){
        if(arming!=Arming.ARMED)return false;
        long age=System.nanoTime()-armedAtNs;
        if(age<0 || age>ARM_WINDOW_MS*1_000_000L){arming=Arming.CANCELLED;return false;}
        arming=Arming.CLAIMED;return true;
    }
    private synchronized boolean canPublish(){
        if(arming!=Arming.CLAIMED)return false;
        arming=Arming.COMPLETED;return true;
    }
    Context context(long acceptedAtNs,long headersAtNs){return new Context(this,acceptedAtNs,headersAtNs);}
    static final class Context {
        final AuthDiagnostics owner;
        final long acceptedAtNs,headersAtNs;
        Trace trace;
        Context(AuthDiagnostics owner,long acceptedAtNs,long headersAtNs){
            this.owner=owner;this.acceptedAtNs=acceptedAtNs;this.headersAtNs=headersAtNs;
        }
        // Invoked only after Routes has already accepted the peer, Host, same Origin and method.
        Trace claim(){
            if(trace==null && owner.canClaim())trace=new Trace(owner,acceptedAtNs,headersAtNs);
            return trace;
        }
        void publish(int status,boolean flushed){
            if(trace==null || !owner.canPublish())return;
            try{owner.sink.accept(trace.sample(status,flushed));}catch(RuntimeException ignored){}
        }
    }
    static final class Trace {
        private final AuthDiagnostics owner;
        private final long acceptedAtNs;
        private final long[] times=new long[Phase.values().length];
        private long deriveCpu=-1;
        private String provider="unavailable";
        Trace(AuthDiagnostics owner,long acceptedAtNs,long headersAtNs){
            this.owner=owner;this.acceptedAtNs=acceptedAtNs;Arrays.fill(times,-1);
            times[Phase.HEADER_WAIT.ordinal()]=duration(acceptedAtNs,headersAtNs);
        }
        void end(Phase stage,long from){times[stage.ordinal()]=duration(from,System.nanoTime());}
        long nowCpu(){
            try{return owner.threadCpuNs.getAsLong();}catch(RuntimeException e){return -1;}
        }
        void cpuEnd(long before){
            long after=nowCpu();
            deriveCpu=before>=0 && after>=before?after-before:-1;
        }
        void provider(String actualName){
            if(actualName!=null && actualName.matches("[A-Za-z0-9_.-]{1,64}"))provider=actualName;
        }
        Sample sample(int status,boolean flushed){
            return new Sample(status,flushed,duration(acceptedAtNs,System.nanoTime()),deriveCpu,provider,times);
        }
        private static long duration(long begin,long end){long elapsed=end-begin;return elapsed>=0?elapsed:-1;}
    }
}

