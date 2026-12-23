package io.github.linghanliu.player;

import amp.http.*;
import amp.videosync.*;
import android.content.Context;
import android.os.SystemClock;
import android.util.Log;
import androidmediaplayer.playlist.*;
import java.io.*;
import java.security.*;
import java.security.cert.CertificateFactory;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.*;

/** Explicitly provisioned opt-in, independent candidate. No management cookies pass to the paired socket. */
final class ProductionSync implements PairedSyncControl.PeerEngine, AutoCloseable {
    private final Context context;
    private final MediaPlaylistStore store;
    private final V1PlaybackPorts ports;
    private final PlaybackController player;
    private final ExecutorService networking=Executors.newSingleThreadExecutor();
    private final BlockingQueue<PlaybackController.Event> events=new LinkedBlockingQueue<>(128);
    private final PlaybackController.Listener listener=this::onEvent;
    private final ForegroundGate gate=new ForegroundGate();
    private volatile long linkTicket, nativeTicket;
    private final OwnerEpoch ownerEpoch=new OwnerEpoch();
    private final Object ownerLock=new Object();
    private Attempt makeAttempt(long ticket){synchronized(ownerLock){Attempt a=new Attempt(ticket);currentAttempt=a;return a;}}
    private volatile Attempt currentAttempt;
    private final class Attempt implements GroupWire.Engine {
        final long generation, ticket;
        volatile long heldPlay;
        Attempt(long ticket){this.ticket=ticket;generation=ownerEpoch.replace();}
        boolean current(){return ownerEpoch.matches(generation)&&gate.allows(ticket)&&!closed;}
        @Override public boolean prepare(String sha)throws Exception{return prepareOwned(this,sha);}
        @Override public void begin(){beginOwned(this);}
        @Override public void stop(){stopOwned(this);}
    }
    private final AtomicBoolean active=new AtomicBoolean();
    private volatile boolean closed, configured, linked;
    private volatile String setupStage="PROFILE";
    private String lastNetworkError="";
    private volatile SyncControlPorts.Role role=SyncControlPorts.Role.NONE;
    private volatile SyncControlPorts.Phase fallback=SyncControlPorts.Phase.DISABLED;
    private volatile GroupWire.Leader leader;
    private volatile GroupWire.Follower follower;
    private volatile SSLServerSocket listenerSocket;
    private volatile PairedSyncControl.Completion startGuard;
    private volatile long playId, startId;

    ProductionSync(Context context,MediaPlaylistStore store,V1PlaybackPorts ports,PlaybackController player) {
        this.context=context.getApplicationContext();this.store=store;this.ports=ports;this.player=player;
        player.addListener(listener);
    }
    void boot() {networking.execute(this::run);}
    boolean ownsPlayback() {return active.get()||startGuard!=null;}
    void foreground(boolean visible){gate.foreground(visible);if(!visible)foregroundLost();}
    void surface(boolean usable){gate.surface(usable);if(!usable)foregroundLost();}
    void foregroundLost() {
        gate.revoke(); linked=false; linkTicket=0; Attempt retiring=currentAttempt; if(retiring!=null)ownerEpoch.retire(retiring.generation);
        GroupWire.Leader l=leader;GroupWire.Follower f=follower;
        if(l!=null)l.close();if(f!=null)f.close();
        SSLServerSocket server=listenerSocket;if(server!=null)try{server.close();}catch(IOException ignored){}
        stop();
    }
    private boolean ownsLink(){return !closed&&linked&&gate.allows(linkTicket);}
    private long awaitForeground()throws InterruptedException{
        for(;!closed;Thread.sleep(100L)){long ticket=gate.ticket();if(ticket!=0)return ticket;}
        return 0;
    }
    @Override public PairedSyncControl.Selection selectedVideo() {return ports.selectedForGroup();}
    @Override public SyncControlPorts.Snapshot read(){
        GroupWire.Leader l=leader;GroupWire.Follower f=follower;
        GroupWire.Phase p=l!=null?l.phase():f!=null?f.phase():null;
        SyncControlPorts.Phase phase=fallback;
        if(p!=null) switch (p){
            case LINKING: phase=SyncControlPorts.Phase.LINKING;break;
            case CLOCKING: phase=SyncControlPorts.Phase.CLOCKING;break;
            case READY: phase=SyncControlPorts.Phase.READY;break;
            case PREPARING: phase=SyncControlPorts.Phase.PREPARING;break;
            case SCHEDULED: phase=SyncControlPorts.Phase.SCHEDULED;break;
            case PLAYING: phase=SyncControlPorts.Phase.PLAYING;break;
            case ERROR: phase=SyncControlPorts.Phase.ERROR;break;
            default: break;
        }
        boolean clock=l!=null?l.clockReady():f!=null&&f.clockReady();
        return new SyncControlPorts.Snapshot(phase,role,configured,linked,clock,
                phase==SyncControlPorts.Phase.SCHEDULED||phase==SyncControlPorts.Phase.PLAYING,
                active.get());
    }
    @Override public void start(PairedSyncControl.Selection selected,long generation,PairedSyncControl.Completion guard){
        GroupWire.Leader l=leader;
        if(!ownsLink()||l==null||!guard.isCurrent()){guard.finish(false);return;}
        PairedSyncControl.Selection fresh=selectedVideo();
        if(fresh==null||!fresh.video||!selected.entryId.equals(fresh.entryId)||!selected.sha256.equals(fresh.sha256)){
            guard.finish(false);return;
        }
        startGuard=guard;
        if(!l.requestStart(selected.sha256)){startGuard=null;guard.finish(false);}
    }
    @Override public void stop(long generation,PairedSyncControl.Completion completion){
        GroupWire.Leader l=leader;GroupWire.Follower f=follower;
        startGuard=null;
        if(l!=null)l.requestStop();
        if(f!=null)f.close();
        stop();
        completion.finish(true);
    }
    /** A trusted peer can request only its exact, locally decoded video SHA; no HTTP path comes here. */
    private boolean prepareOwned(Attempt owner,String sha) throws Exception {
        long ticket=owner.ticket; if(!owner.current()||!ownsLink()||!active.compareAndSet(false,true))return false; nativeTicket=ticket;
        if(role==SyncControlPorts.Role.LEADER&&(startGuard==null||!startGuard.isCurrent())){
            stopOwned(owner);return false;
        }
        MediaPlaylistStore.MediaHold lease=null;
        try{
            MediaPlaylistStore.MediaRecord candidate=null;
            for(MediaPlaylistStore.MediaRecord r:store.media()){
                if(r.media==PlaylistPolicy.Media.VIDEO&&sha.equals(r.sha256)){candidate=r;break;}
            }
            if(candidate==null){stopOwned(owner);return false;}
            lease=store.holdMedia(candidate.mediaId);
            if(!sha.equals(contentSha(lease.file)) || !owner.current() || !gate.allows(ticket) || closed || !active.get()){lease.close();stopOwned(owner);return false;}
            playId=0;startId=0;events.clear();
            long id=player.prepareGroupOwned(lease.file.getAbsolutePath(),lease,owner::current);
            owner.heldPlay=id; if(owner.current())playId=id;
            lease=null;
            if(!active.get()||!owner.current()||!gate.allows(ticket)){player.stopGroupOwned(id);return false;}
            long until=SystemClock.elapsedRealtime()+4500;
            while(!closed&&active.get()&&owner.current()&&gate.allows(ticket)&&SystemClock.elapsedRealtime()<until){
                PlaybackController.Event e=events.poll(70,TimeUnit.MILLISECONDS);
                if(e==null||e.snapshot.playId!=id)continue;
                if(e.type==PlaybackController.EventType.PREPARED){ if("video".equals(e.snapshot.mediaKind)){Log.i("AmpGroup","Native video prepared");return true;} break; }
                if(e.type==PlaybackController.EventType.ERROR)break;
            }
        }finally{if(lease!=null)lease.close();}
        stopOwned(owner);
        return false;
    }
    private void beginOwned(Attempt owner){
        long expected=owner.heldPlay;
        PairedSyncControl.Completion guard=startGuard;
        long ticket=owner.ticket; if(expected<=0||!active.get()||!ownsLink()||!owner.current()||!gate.allows(ticket)){stopOwned(owner);return;}
        startId=player.beginGroupOwned(expected, action -> {
            if(!owner.current()||!ownsLink()||!active.get()||playId!=expected||!gate.allows(ticket))return;
            if(role==SyncControlPorts.Role.LEADER){
                if(guard==null||!guard.runIfCurrent(action))stopOwned(owner);
            }else action.run();
        });
    }
    private void onEvent(PlaybackController.Event e){
        if(!active.get())return;
        if(playId>0&&e.snapshot.playId!=playId&&e.type==PlaybackController.EventType.PREPARING){foregroundLost();return;}
        if(e.snapshot.playId!=playId)return;
        if(e.type==PlaybackController.EventType.PREPARED||e.type==PlaybackController.EventType.ERROR)events.offer(e);
        PairedSyncControl.Completion guard=startGuard;
        if(e.commandId==startId&&e.type==PlaybackController.EventType.PLAYING&&ownsLink()&&gate.allows(nativeTicket)) Log.i("AmpGroup","Native IJK group output at media position "+e.snapshot.positionMs+" ms");
        if(e.commandId==startId&&e.type==PlaybackController.EventType.PLAYING&&guard!=null&&ownsLink()&&gate.allows(nativeTicket)){
            startGuard=null;guard.finish(true);
        }
        if(e.type==PlaybackController.EventType.COMPLETED ||
                (e.type==PlaybackController.EventType.ERROR&&e.commandId==startId)){
            GroupWire.Leader l=leader;if(l!=null)l.requestStop();else stop();
        }
    }
    private void stopOwned(Attempt owner){
        long exact=owner.heldPlay;
        PairedSyncControl.Completion oldGuard=null;
        synchronized(ownerLock){
            if(currentAttempt==owner && ownerEpoch.retire(owner.generation)){
                active.set(false);oldGuard=startGuard;startGuard=null;
            }
        }
        if(exact>0)player.stopGroupOwned(exact);
        if(oldGuard!=null)oldGuard.finish(false);
    }
    private void stop(){
        long owned=playId;
        if(active.getAndSet(false)&&owned>0)player.stopGroupOwned(owned);
        PairedSyncControl.Completion guard=startGuard;
        if(guard!=null){startGuard=null;guard.finish(false);}
    }
    private void run(){
        try{
            setupStage="APP_PRIVATE_DIRECTORY";
            File base=PrivatePeerFiles.directory(context.getFilesDir());
            setupStage="KEYSTORE_ENROLL"; AndroidPeerIdentity.enrollWhenRequested(base);
            File profile=new File(base,"profile.properties");
            if(!profile.exists())return;
            Settings set=Settings.read(base,stage -> setupStage=stage);
            if(set==null)return;
            role=set.peer.localRole==PeerLink.Role.LEADER?SyncControlPorts.Role.LEADER:SyncControlPorts.Role.FOLLOWER;
            configured=true;fallback=SyncControlPorts.Phase.LINKING;
            while(!closed){
                long ticket=awaitForeground();
                if(ticket==0)return;
                if(role==SyncControlPorts.Role.LEADER){
                    if(!gate.allows(ticket))continue;
                    try(SSLServerSocket server=PeerLink.listen(set.tls,set.peer,true)){
                        listenerSocket=server;
                        if(!gate.allows(ticket))continue;
                        while(!closed&&gate.allows(ticket)){
                            try(SSLSocket socket=PeerLink.accept(server,set.peer)){
                                if(!gate.allows(ticket))continue;
                                Attempt attempt=makeAttempt(ticket); GroupWire.Leader owner=new GroupWire.Leader(attempt);
                                leader=owner;linkTicket=ticket;linked=true;
                                if(gate.allows(ticket))owner.drive(socket);else owner.close();
                            }catch(IOException connection){if(!gate.allows(ticket)||closed)break;reportNetwork(connection);}
                            finally{leader=null;linked=false;linkTicket=0;Attempt expired=currentAttempt;if(expired!=null)ownerEpoch.retire(expired.generation);stop();}
                        }
                    }finally{listenerSocket=null;}
                }else{
                    if(!gate.allows(ticket))continue;
                    try(SSLSocket socket=PeerLink.dial(set.tls,set.peer)){
                        if(!gate.allows(ticket))continue;
                        Attempt attempt=makeAttempt(ticket); GroupWire.Follower owner=new GroupWire.Follower(attempt);follower=owner;linkTicket=ticket;linked=true;
                        if(gate.allows(ticket))owner.drive(socket);else owner.close();
                    }catch(IOException missing){if(closed)return;reportNetwork(missing);}
                    finally{follower=null;linked=false;linkTicket=0;Attempt expired=currentAttempt;if(expired!=null)ownerEpoch.retire(expired.generation);stop();}
                    Thread.sleep(800L);
                }
            }
        }catch(Exception blocked){fallback=SyncControlPorts.Phase.ERROR;Log.w("AmpGroup","Group rejected stage="+setupStage+" class="+blocked.getClass().getSimpleName());}
        finally{listenerSocket=null;linked=false;stop();}
    }
    private void reportNetwork(IOException e){
        String label=amp.videosync.PeerDiagnostics.category(e);
        if(!label.equals(lastNetworkError)){
            lastNetworkError=label;
            Log.w("AmpGroup","Peer transport rejected reason="+label);
        }
    }
    @Override public void close(){
        closed=true;gate.close();player.removeListener(listener);GroupWire.Leader l=leader;GroupWire.Follower f=follower;
        if(l!=null)l.close();if(f!=null)f.close();
        SSLServerSocket server=listenerSocket;if(server!=null)try{server.close();}catch(IOException ignored){}
        stop();networking.shutdownNow();
    }
    private static String contentSha(File f)throws Exception{
        MessageDigest d=MessageDigest.getInstance("SHA-256");
        try(InputStream in=new FileInputStream(f)){byte[] b=new byte[65536];for(int n;(n=in.read(b))>=0;)
            {if(Thread.currentThread().isInterrupted())throw new IOException("Cancelled");d.update(b,0,n);}}
        StringBuilder hex=new StringBuilder();
        for(byte i:d.digest())hex.append(String.format(Locale.ROOT,"%02x",i&255));return hex.toString();
    }

    private static final class Settings{
        final PeerLink.Peer peer;final SSLContext tls;
        Settings(PeerLink.Peer peer,SSLContext tls){this.peer=peer;this.tls=tls;}
        static Settings read(File root,java.util.function.Consumer<String> stage)throws Exception{
            stage.accept("PROFILE_FILE");
            Properties p=new Properties();
            try(InputStream in=new ByteArrayInputStream(PrivatePeerFiles.read(root,"profile.properties",4096))){stage.accept("PROFILE_PROPERTIES");p.load(in);}
            if(!"true".equals(p.getProperty("enabled")))return null;
            stage.accept("PROFILE_FIELDS");
            Set<String> required=new HashSet<>(Arrays.asList("enabled","labLoopback","role","local","peer","port","serverIdentity","peerSha256"));
            Set<String> used=new HashSet<>(p.stringPropertyNames());used.remove("identity");used.remove("localIssuerSha256");
            if(!used.equals(required))throw new IOException("Unexpected peer profile fields");
            String identityMode=p.getProperty("identity","pkcs12");
            boolean useCa=identityMode.equals("androidKeyStoreCa");
            if(!identityMode.equals("pkcs12")&&!identityMode.equals("androidKeyStore")&&!useCa)throw new IOException("Unknown identity source");
            if(useCa!=p.containsKey("localIssuerSha256"))throw new IOException("Unexpected local issuer pin");
            stage.accept("PROFILE_LAB_ADDRESS");
            if(!"true".equals(p.getProperty("labLoopback"))||!"127.0.0.1".equals(p.getProperty("local"))||!"127.0.0.1".equals(p.getProperty("peer"))) throw new IOException("This audited development build is loopback-only");
            stage.accept("PROFILE_ROLE");
            String role=p.getProperty("role");
            PeerLink.Role r="leader".equals(role)?PeerLink.Role.LEADER:"follower".equals(role)?PeerLink.Role.FOLLOWER:null;
            if(r==null)throw new IOException("Invalid role");
            stage.accept("PROFILE_PORT");
            int port=Integer.parseInt(p.getProperty("port"));if(port==8083||port==18083)throw new IOException("Management port is not a peer port");
            stage.accept("PROFILE_PIN");
            String h=p.getProperty("peerSha256");if(!h.matches("[a-f0-9]{64}"))throw new IOException("Invalid peer pin");
            byte[] digest=new byte[32];for(int i=0;i<32;i++)digest[i]=(byte)Integer.parseInt(h.substring(i*2,i*2+2),16);
            stage.accept("PROFILE_PEER");
            PeerLink.Peer peer=new PeerLink.Peer(r,ip(p.getProperty("local")),ip(p.getProperty("peer")),port,
                                                p.getProperty("serverIdentity"),digest,true);
            KeyManager[] localKeys;
            if(identityMode.equals("androidKeyStore")||useCa){
                if(r!=PeerLink.Role.FOLLOWER)throw new IOException("Device-generated lab key is follower-only");
                stage.accept("ANDROID_KEYSTORE_LOAD");
                byte[] issuer=null;
                if(useCa){
                    stage.accept("ANDROID_KEYSTORE_CHAIN");
                    String localPin=p.getProperty("localIssuerSha256");
                    if(!localPin.matches("[a-f0-9]{64}"))throw new IOException("Invalid local issuer pin");
                    issuer=new byte[32];
                    for(int i=0;i<32;i++)issuer[i]=(byte)Integer.parseInt(localPin.substring(i*2,i*2+2),16);
                }
                localKeys=AndroidPeerIdentity.keyManagers(root,issuer);
            }else{
            stage.accept("KEY_PASSWORD");
            byte[] passBytes=PrivatePeerFiles.read(root,"identity.pass",256);
            char[] password;
            try(Reader read=new InputStreamReader(new ByteArrayInputStream(passBytes),java.nio.charset.StandardCharsets.UTF_8)){
                char[] pad=new char[257];int n=read.read(pad);if(n<=0||n>256)throw new IOException("Empty password");
                if(pad[n-1]=='\n')n--;if(n>0&&pad[n-1]=='\r')n--;password=Arrays.copyOf(pad,n);Arrays.fill(pad,'\0');
            }
            Arrays.fill(passBytes,(byte)0); stage.accept("KEY_PROVIDER");
            KeyManagerFactory km=KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            try(InputStream in=new ByteArrayInputStream(PrivatePeerFiles.read(root,"identity.p12",262144))){
                stage.accept("PKCS12_LOAD");KeyStore own=KeyStore.getInstance("PKCS12");own.load(in,password);stage.accept("KEY_MANAGER");km.init(own,password);
                localKeys=km.getKeyManagers();
            }finally{Arrays.fill(password,'\0');}
            }
            stage.accept("TRUST_CERT");
            KeyStore trust=KeyStore.getInstance(KeyStore.getDefaultType());trust.load(null);
            try(InputStream in=new ByteArrayInputStream(PrivatePeerFiles.read(root,"peer-trust.cer",65536))){
                trust.setCertificateEntry("paired",CertificateFactory.getInstance("X.509").generateCertificate(in));
            }
            TrustManagerFactory tm=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());tm.init(trust);
            stage.accept("TLS_CONTEXT");SSLContext tls=SSLContext.getInstance("TLS");tls.init(localKeys,tm.getTrustManagers(),null);
            return new Settings(peer,tls);
        }
        private static byte[] ip(String s)throws IOException{
            if(s==null||!s.matches("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}"))throw new IOException("Only explicit literal IPv4 is supported");
            byte[] ip=new byte[4];String[] parts=s.split("\\.");
            for(int i=0;i<4;i++){int n=Integer.parseInt(parts[i]);if(n>255)throw new IOException("Invalid local address");ip[i]=(byte)n;}
            return ip;
        }
    }
}