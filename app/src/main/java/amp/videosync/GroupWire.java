package amp.videosync;

import amp.timebase.BoundedClock;
import java.io.*;
import java.security.SecureRandom;
import java.util.Objects;
import java.util.concurrent.*;
import javax.net.ssl.SSLSocket;

/** Scoped two-device command channel, used only with a pre-verified PeerLink socket. */
public final class GroupWire {
    public static final int MAGIC=0x41564731;
    private static final int IDLE=0, PREPARE=1, ARM=2, GO=3, STOP=4;
    private static final int NO_REPORT=0, READY=1, ARMED=2, REJECTED=3, ACTIVATED=4;
    private static final long MS=1_000_000L;
    public interface Engine {
        /** In a background worker; verify this exact local content and native prepare without any visible output. */
        boolean prepare(String sha256) throws Exception;
        /** Start the held generation at position zero, native direct output. */
        void begin();
        void stop();
    }
    public enum Phase { LINKING, CLOCKING, READY, PREPARING, SCHEDULED, PLAYING, ERROR }
    private GroupWire(){}

    public static final class Leader implements AutoCloseable {
        private final Engine engine;
        private final ScheduledExecutorService timer=Executors.newSingleThreadScheduledExecutor();
        private final ExecutorService work=Executors.newSingleThreadExecutor();
        private final ExecutorService actions=Executors.newSingleThreadExecutor();
        private final long epoch=1+(new SecureRandom().nextLong()&0x3fff_ffff_ffff_ffffL);
        private long ordinal,job,target,lastPulse;
        private volatile SSLSocket channel;
        private String hash="";
        private boolean localReady,outReady,armedPeer,playIssued,confirmedGo; private volatile boolean readyClock,alive;
        private int command;
        private volatile Phase phase=Phase.LINKING;
        public Leader(Engine engine){this.engine=Objects.requireNonNull(engine);}
        public Phase phase(){return phase;}
        public boolean clockReady(){return alive&&readyClock;}
        public synchronized boolean requestStart(String sha){
            if(!validHash(sha)||!alive||!readyClock||phase!=Phase.READY||command!=IDLE)return false;
            final long generation=++ordinal;
            job=generation;phase=Phase.PREPARING;hash=sha;command=PREPARE;
            localReady=outReady=armedPeer=playIssued=confirmedGo=false;
            work.execute(()->{
                boolean ok=false;try{ok=engine.prepare(sha);}catch(Exception ignored){}
                synchronized(Leader.this){if(job!=generation||command!=PREPARE){if(ok)cleanup(actions,engine::stop);return;}localReady=ok;if(!ok)cancel();}
            });
            timer.schedule(()->{synchronized(Leader.this){if(job==generation&&phase==Phase.PREPARING)cancel();}},5,TimeUnit.SECONDS);
            return true;
        }
        public synchronized void requestStop(){if(alive)cancel();}
        private void cancel(){if(command==STOP)return; command=STOP;phase=Phase.ERROR;cleanup(actions,engine::stop);}
        public void drive(SSLSocket socket)throws IOException {
            synchronized(this){
                if(channel!=null)throw new IOException("One connection per epoch");
                channel=socket;alive=true;phase=Phase.CLOCKING;lastPulse=System.nanoTime();
            }
            timer.scheduleAtFixedRate(()->{synchronized(this){
                if((phase==Phase.SCHEDULED||phase==Phase.PLAYING)&&System.nanoTime()-lastPulse>450*MS)cancel();
            }},75,75,TimeUnit.MILLISECONDS);
            try(DataInputStream in=new DataInputStream(socket.getInputStream());DataOutputStream out=new DataOutputStream(socket.getOutputStream())){
                if(in.readInt()!=MAGIC)throw new IOException("Wrong protocol");
                out.writeLong(epoch);out.flush();
                long lastProbe=0;
                while(!socket.isClosed()){
                    long seq=in.readLong(), echo=in.readLong();boolean locked=in.readBoolean();
                    long reportJob=in.readLong();int report=in.readUnsignedByte();long receipt=System.nanoTime();
                    if(seq<=lastProbe||report>ACTIVATED)throw new IOException("Stale/invalid probe");
                    lastProbe=seq;
                    final int response; final long activeJob, activeTarget; final String activeHash;
                    synchronized(this){
                        lastPulse=receipt;readyClock=locked;
                        if(command==IDLE)phase=locked?Phase.READY:Phase.CLOCKING;
                        if(reportJob==job&&job!=0){
                            if(report==REJECTED)cancel();
                            if(report==READY)outReady=true;
                            if(report==ARMED&&command==ARM)armedPeer=true; if(report==ACTIVATED&&command==GO)confirmedGo=true;
                        }
                        if(command==PREPARE&&localReady&&outReady&&readyClock){
                            command=ARM;target=receipt+1_300*MS;
                        }
                        if(command==ARM&&armedPeer&&readyClock&&target-receipt>250*MS){
                            command=GO;phase=Phase.SCHEDULED;final long generation=job;
                            timer.schedule(()->onDeadline(generation),target-System.nanoTime(),TimeUnit.NANOSECONDS);
                        }else if(command==ARM&&target-receipt<=250*MS){cancel();}
                        response=command;activeJob=job;activeTarget=target;activeHash=hash;
                    }
                    out.writeLong(seq);out.writeLong(echo);out.writeLong(receipt);out.writeLong(System.nanoTime());
                    out.writeByte(response);out.writeLong(activeJob);out.writeLong(activeTarget);
                    if(response==PREPARE)out.write(activeHash.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                    out.flush();
                    if(response==STOP)return;
                }
            }finally{close();}
        }
        private synchronized void onDeadline(long generation){
            long now=System.nanoTime();
            if(job!=generation||command!=GO||!armedPeer||!confirmedGo||!readyClock||now-lastPulse>450*MS||now-target>30*MS){cancel();return;}
            if(!playIssued){playIssued=true;cleanup(actions,engine::begin);phase=Phase.PLAYING;}
        }
        @Override public synchronized void close(){
            boolean wasAlive=alive;alive=false;readyClock=false;command=STOP;phase=Phase.ERROR;
            if(wasAlive)cleanup(actions,engine::stop);
            SSLSocket socket=channel;if(socket!=null)try{socket.close();}catch(IOException ignored){}
            timer.shutdownNow();work.shutdownNow();actions.shutdown();
        }
    }

    public static final class Follower implements AutoCloseable{
        private final Engine engine;
        private final BoundedClock clock=new BoundedClock();
        private final ScheduledExecutorService timer=Executors.newSingleThreadScheduledExecutor();
        private final ExecutorService work=Executors.newSingleThreadExecutor();
        private final ExecutorService actions=Executors.newSingleThreadExecutor();
        private volatile SSLSocket channel;
        private long job,deadline,lastPulse;
        private int report;
        private boolean activated,started; private volatile boolean alive;
        private volatile Phase phase=Phase.LINKING;
        public Follower(Engine engine){this.engine=Objects.requireNonNull(engine);}
        public Phase phase(){return phase;}
        public boolean clockReady(){return alive&&locked(System.nanoTime());}
        public void drive(SSLSocket socket)throws IOException{
            synchronized(this){if(channel!=null)throw new IOException("Fresh connection needs fresh session");channel=socket;alive=true;}
            try(DataInputStream in=new DataInputStream(socket.getInputStream());DataOutputStream out=new DataOutputStream(socket.getOutputStream())){
                out.writeInt(MAGIC);out.flush();
                if(in.readLong()<=0)throw new IOException("Invalid session");
                timer.scheduleAtFixedRate(()->{synchronized(this){
                    if(activated&&System.nanoTime()-lastPulse>450*MS)cancel();
                }},75,75,TimeUnit.MILLISECONDS);
                for(long seq=1;!socket.isClosed();seq++){
                    long t1=System.nanoTime();out.writeLong(seq);out.writeLong(t1);out.writeBoolean(locked(t1));
                    synchronized(this){out.writeLong(job);out.writeByte(report);}out.flush();
                    long ack=in.readLong(),echo=in.readLong(),t2=in.readLong(),t3=in.readLong();
                    long t4=System.nanoTime();
                    if(seq!=ack||echo!=t1)throw new IOException("Probe correlation failed");
                    clock.observe(t1,t2,t3,t4);
                    int command=in.readUnsignedByte();long generation=in.readLong(),target=in.readLong();
                    if(command>IDLE&&generation<=0)throw new IOException("No positive generation");
                    String hash="";
                    if(command==PREPARE){byte[] b=new byte[64];in.readFully(b);hash=new String(b,java.nio.charset.StandardCharsets.US_ASCII);
                        if(!validHash(hash))throw new IOException("Invalid media identity");}
                    receive(command,generation,target,hash);
                    if(command==STOP)return;
                    try{Thread.sleep(130L);}catch(InterruptedException interrupted){Thread.currentThread().interrupt();return;}
                }
            }finally{close();}
        }
        private boolean locked(long now){
            try{clock.recent(now);return true;}catch(BoundedClock.Refused unavailable){return false;}
        }
        private synchronized void receive(int command,long generation,long target,String hash)throws IOException{
            if(command>STOP)throw new IOException("Unknown command");
            long now=System.nanoTime();lastPulse=now;
            if(command==IDLE){if(job==0)phase=locked(now)?Phase.READY:Phase.CLOCKING;return;}
            if(command==STOP){cancel();return;}
            if(generation<job)throw new IOException("Retired command");
            if(command==PREPARE&&generation>job){
                job=generation;report=NO_REPORT;phase=Phase.PREPARING;activated=started=false;
                work.execute(()->{
                    boolean ok=false;try{ok=engine.prepare(hash);}catch(Exception ignored){}
                    synchronized(Follower.this){
                        if(job!=generation||phase!=Phase.PREPARING){if(ok)cleanup(actions,engine::stop);return;}
                        report=ok?READY:REJECTED;phase=ok?Phase.READY:Phase.ERROR;
                    }
                });
            }else if(command==ARM&&generation==job&&report==READY){
                try{deadline=clock.plan(now,target,350*MS,5*MS).followerDeadlineNs;report=ARMED;}
                catch(BoundedClock.Refused invalid){cancel();}
            }else if(command==GO&&generation==job&&report==ARMED&&!activated){
                if(deadline-now<100*MS||!locked(now)){cancel();return;}
                activated=true;report=ACTIVATED;phase=Phase.SCHEDULED;
                timer.schedule(()->onDeadline(generation),deadline-System.nanoTime(),TimeUnit.NANOSECONDS);
            }
        }
        private synchronized void onDeadline(long generation){
            long now=System.nanoTime();
            if(!alive||!activated||generation!=job||now-lastPulse>450*MS||now-deadline>30*MS||!locked(now)){cancel();return;}
            if(!started){started=true;cleanup(actions,engine::begin);phase=Phase.PLAYING;}
        }
        private void cancel(){if(phase!=Phase.ERROR){phase=Phase.ERROR;report=REJECTED;activated=false;cleanup(actions,engine::stop);}}
        @Override public synchronized void close(){
            alive=false;cancel();SSLSocket socket=channel;if(socket!=null)try{socket.close();}catch(IOException ignored){}
            timer.shutdownNow();work.shutdownNow();actions.shutdown();
        }
    }
    private static void cleanup(ExecutorService actions,Runnable r){try { actions.execute(r); } catch(RejectedExecutionException closed){/* closing lane drained */}}
    private static boolean validHash(String sha){return sha!=null&&sha.matches("[a-f0-9]{64}");}
}