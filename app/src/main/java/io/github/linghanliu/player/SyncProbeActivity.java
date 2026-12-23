package io.github.linghanliu.player;

import android.app.Activity;
import android.os.*;
import android.view.*;
import android.util.Log;
import amp.timebase.BoundedClock;
import android.widget.FrameLayout;
import java.io.*;
import java.net.*;
import java.security.*;
import java.security.cert.*;
import java.util.Locale;
import java.util.concurrent.*;
import javax.net.ssl.*;

/** Independent debug build only. Outbound localhost via explicitly provisioned ADB reverse test harness. */
public final class SyncProbeActivity extends Activity implements SurfaceHolder.Callback {
    private static final String TAG="AmpSyncProbe";
    private static final int PORT=18763, MAGIC=0x41565031;
    private static final long NS=1_000_000L;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final BlockingQueue<TimedEvent> events=new LinkedBlockingQueue<>();
    private volatile boolean alive=true;
    private volatile Socket connected;
    private volatile long trial, activeStart;
    private PlaybackController player;
    private View cover;
    private boolean started;
    private static long now(){return SystemClock.elapsedRealtimeNanos();}
    private static final class TimedEvent {
        final PlaybackController.Event event; final long at;
        TimedEvent(PlaybackController.Event event){this.event=event;at=now();}
    }
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        if((getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE)==0){finish();return;}
        SurfaceView surface=new SurfaceView(this);
        surface.setKeepScreenOn(true);
        player=new PlaybackController(this);
        player.addListener(e -> {if(events.size()<128)events.offer(new TimedEvent(e));});
        surface.getHolder().addCallback(this);
        FrameLayout scene=new FrameLayout(this);
        cover=new View(this);cover.setBackgroundColor(android.graphics.Color.BLACK);
        scene.addView(surface,new FrameLayout.LayoutParams(-1,-1));
        scene.addView(cover,new FrameLayout.LayoutParams(-1,-1));setContentView(scene);
    }
    @Override public void surfaceCreated(SurfaceHolder holder){
        if(player==null)return;
        player.setSurface(holder.getSurface());
        if(!started){started=true;new Thread(this::run,"sync-probe-worker").start();}
    }
    @Override public void surfaceChanged(SurfaceHolder holder,int pixelFormat,int width,int height) {}
    @Override public void surfaceDestroyed(SurfaceHolder holder){closeTrial();if(player!=null)player.setSurface(null);}
    @Override protected void onPause(){closeTrial();super.onPause();}
    @Override protected void onDestroy(){closeTrial();if(player!=null)player.close();super.onDestroy();}
    private void closeTrial(){
        alive=false;trial++;Socket sock=connected;if(sock!=null)try{sock.close();}catch(IOException ignored){}
        if(player!=null)player.stop();
    }
    private SSLSocket transport()throws Exception {
        java.security.cert.Certificate cert;
        try(InputStream in=new FileInputStream(new File(getFilesDir(),"sync-leader.cer"))){
            cert=CertificateFactory.getInstance("X.509").generateCertificate(in);
        }
        KeyStore trusted=KeyStore.getInstance(KeyStore.getDefaultType());
        trusted.load(null);trusted.setCertificateEntry("controlled-leader",cert);
        TrustManagerFactory factory=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(trusted);
        SSLContext tls=SSLContext.getInstance("TLS");tls.init(null,factory.getTrustManagers(),null);
        Socket raw=new Socket();
        try{
            raw.setTcpNoDelay(true); raw.connect(new InetSocketAddress("127.0.0.1",PORT),2000);
            SSLSocket sock=(SSLSocket)tls.getSocketFactory().createSocket(raw,"127.0.0.1",PORT,true);
            connected=sock;
            SSLParameters params=sock.getSSLParameters();params.setEndpointIdentificationAlgorithm("HTTPS");
            sock.setSSLParameters(params);sock.setSoTimeout(2000);sock.startHandshake();return sock;
        }catch(Exception failure){raw.close();throw failure;}
    }
    private File material()throws IOException{
        File file=new File(getFilesDir(),"sync-fixture.mp4");
        try(InputStream in=getAssets().open("sync-fixture.mp4");FileOutputStream out=new FileOutputStream(file)){
            byte[] buf=new byte[32768];for(int n;(n=in.read(buf))>=0;)out.write(buf,0,n);
        }return file;
    }
    private void run(){
        try{
            byte[] token=new byte[32];
            try(DataInputStream secret=new DataInputStream(new FileInputStream(new File(getFilesDir(),"sync-token.bin")))){
                secret.readFully(token);if(secret.read()!=-1)throw new IOException("Invalid local pairing token");
            }
            File asset=material();String sha=sha256(asset);
            try(SSLSocket sock=transport();
                DataInputStream in=new DataInputStream(new BufferedInputStream(sock.getInputStream()));
                DataOutputStream out=new DataOutputStream(new BufferedOutputStream(sock.getOutputStream()))){
                out.writeInt(MAGIC);out.write(token);out.flush();java.util.Arrays.fill(token,(byte)0);
                long epoch=in.readLong();if(epoch<=0)throw new IOException("No paired leader session");
                BoundedClock clock=new BoundedClock(); StringBuilder telemetry=new StringBuilder(); long firstLocal=0, firstOffset=0;
                int accepted=0; long minRttNs=Long.MAX_VALUE; for(int i=1;i<=36;i++){
                    long t1=now();out.writeInt(i);out.writeLong(t1);out.flush();
                    int seq=in.readInt();long echoed=in.readLong(),t2=in.readLong(),t3=in.readLong(),t4=now();
                    if(seq!=i||t1!=echoed)throw new IOException("Probe mismatch");
                    long rtt=(t4-t1)-(t3-t2); if(rtt>=0)minRttNs=Math.min(rtt,minRttNs); long center=((t2-t1)+(t3-t4))/2;
                    if(i==1){firstLocal=t1;firstOffset=center;}
                    telemetry.append((t1-firstLocal)/1000).append(':').append(rtt/1000).append(':').append((center-firstOffset)/1000).append(':').append((t3-t2)/1000).append(',');
                    if(clock.observe(t1,t2,t3,t4))accepted++;
                    Thread.sleep(180L);
                }
                byte[] other=new byte[64];in.readFully(other);
                String required=new String(other,java.nio.charset.StandardCharsets.US_ASCII);
                long seekMs=in.readLong();
                boolean locked; String why; try{clock.recent(now());locked=true;why="recent-interval";}
                catch(BoundedClock.Refused notLocked){locked=false;why=notLocked.reason.name();}
                boolean ready=alive&&locked&&sha.equals(required)&&seekMs>=0&&seekMs<=4000;
                Log.i(TAG,"samples_us=t1_rel:rtt:offset_rel:leader_duration "+telemetry);
                Log.i(TAG,"ready="+ready+" hashMatches="+sha.equals(required)+" clockLocked="+locked+" reason="+why+" accepted="+accepted+" minRttUs="+minRttNs/1000); if(!ready){out.writeBoolean(false);out.flush();return;}
                long prepAt=now(), id=player.prepareSyncOwned(asset.getAbsolutePath(),null);
                TimedEvent prepared=await(id,id,PlaybackController.EventType.PREPARED,6000);
                if(seekMs!=0){
                    long seek=player.seek(seekMs);
                    await(id,seek,PlaybackController.EventType.SEEKED,3000);
                }
                out.writeBoolean(true);out.writeLong((prepared.at-prepAt)/NS);out.flush();
                long target=in.readLong();
                BoundedClock.Launch plan=clock.plan(now(),target,150*NS,5*NS);
                out.writeBoolean(true);out.flush();
                long run=++trial;
                // A short read timeout lets socket EOF invalidate the ticket before the main-loop callback.
                sock.setSoTimeout(35);
                Runnable fire=new Runnable(){
                    @Override public void run(){
                        if(!alive||trial!=run)return;
                        long left=plan.followerDeadlineNs-now();
                        if(left>0){main.postDelayed(this,Math.max(1,(left+NS-1)/NS));return;}
                        if(left < -30*NS){trial++;return;}
                        activeStart=player.startSyncPrepared(id);
                    }
                };
                main.post(fire);
                long stopAt=plan.followerDeadlineNs+5_000*NS;
                long dispatch=0, render=0,renderPos=0;
                while(alive&&trial==run&&now()<stopAt&&render==0){
                    try{if(in.readByte()!=1)throw new IOException("Leader cancelled");}
                    catch(SocketTimeoutException timeout){/* periodic events */}
                    TimedEvent e;
                    while((e=events.poll())!=null){
                        if(e.event.snapshot.playId!=id||e.event.commandId!=activeStart||activeStart==0)continue;
                        if(e.event.type==PlaybackController.EventType.ERROR)throw new IOException("IJK sync start error");
                        if(e.event.type==PlaybackController.EventType.ACCEPTED)dispatch=e.at;
                        if(e.event.type==PlaybackController.EventType.PLAYING){render=e.at;renderPos=e.event.snapshot.positionMs;}
                    }
                }
                if(dispatch==0||render==0)throw new IOException("No native output before deadline");
                main.post(() -> { if (alive && trial==run) cover.setVisibility(View.INVISIBLE); });
                out.writeLong(dispatch-plan.followerDeadlineNs);out.writeLong(render-plan.followerDeadlineNs);
                out.writeLong(plan.uncertaintyNs);out.writeLong(renderPos);out.flush();
                Log.i(TAG,"Native first frame callback received"); sock.setSoTimeout(1800); try{in.read();}catch(SocketTimeoutException complete){/* bounded visible hold */}
            }
        }catch(Exception failure){Log.w(TAG,"Probe failed: "+failure.getClass().getSimpleName()+(failure instanceof BoundedClock.Refused ? "/"+((BoundedClock.Refused)failure).reason : ""));}
        finally{trial++;activeStart=0;if(player!=null)player.stop();connected=null;}
    }
    private TimedEvent await(long play,long command,PlaybackController.EventType type,long timeoutMs)throws Exception{
        long limit=now()+timeoutMs*NS;
        while(alive&&now()<limit){
            TimedEvent next=events.poll(50,TimeUnit.MILLISECONDS);
            if(next==null||next.event.snapshot.playId!=play)continue;
            if(next.event.type==PlaybackController.EventType.ERROR)throw new IOException("IJK prepare/seek error");
            if(next.event.commandId==command&&next.event.type==type)return next;
        }
        throw new IOException("Native event timeout");
    }
    private static String sha256(File file)throws Exception{
        MessageDigest hash=MessageDigest.getInstance("SHA-256");
        try(InputStream in=new FileInputStream(file)){
            byte[] buf=new byte[32768];for(int n;(n=in.read(buf))>=0;)hash.update(buf,0,n);
        }StringBuilder hex=new StringBuilder();
        for(byte i:hash.digest())hex.append(String.format(Locale.ROOT,"%02x",i&255));
        return hex.toString();
    }
}