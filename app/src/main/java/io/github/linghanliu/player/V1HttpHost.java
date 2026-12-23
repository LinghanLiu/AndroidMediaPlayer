package io.github.linghanliu.player;

import android.content.Context;
import android.os.Handler;
import android.net.Uri;
import android.os.Looper;
import androidmediaplayer.playlist.MediaPlaylistStore;
import amp.http.LanHttpServer;
import amp.http.PasswordAccount;
import amp.http.Routes;
import amp.http.StorePlayerPorts;
import com.google.gson.JsonObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import javax.net.ServerSocketFactory;

/** Activity-scoped C03 host. Provisioned TLS and explicit disposable loopback are separate modes. */
final class V1HttpHost implements AutoCloseable {
    interface Feedback { void report(String message); }

    private final Context context;
    private final PlaybackController playback;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final ExecutorService background=Executors.newSingleThreadExecutor();
    private volatile boolean closed;
    private LanHttpServer server;
    private volatile V1PlaybackPorts playerPorts;

    V1HttpHost(Context context,PlaybackController playback) {
        this.context=context.getApplicationContext(); this.playback=playback;
    }

    void operatorStop() {
        V1PlaybackPorts p=playerPorts;
        if(p==null) playback.stop(); else p.operatorStop();
    }

    void operatorOpen(String uri,PlaybackController.LoopMode loop) {
        V1PlaybackPorts p=playerPorts;
        if(p==null) playback.play(uri,loop); else p.operatorOpen(uri,loop);
    }

    /** Takes ownership of the password array and clears it on every success/failure path. */
    void provision(String username,char[] password,Feedback feedback) {
        if(closed) { Arrays.fill(password,'\0'); return; }
        try {
            background.execute(() -> {
                try {
                    if(closed) return;
                    if(!V1LanConfig.validUsername(username))
                        throw new IllegalArgumentException("Use 1–64 permitted username characters.");
                    String encoded=PasswordAccount.newRecord(password);
                    if(closed) return;
                    V1LanConfig.saveAccount(context,username,encoded);
                    closeServer(); // Password change invalidates all active web sessions.
                    report(feedback,"Management account saved. Local web test is off.");
                } catch(IllegalArgumentException | IllegalStateException e) {
                    report(feedback,"The management account could not be saved. Check the account fields.");
                } catch(GeneralSecurityException | SecurityException e) {
                    report(feedback,"The Android password verifier is unavailable. No account was configured.");
                } finally { Arrays.fill(password,'\0'); }
            });
        } catch(RejectedExecutionException e) {
            Arrays.fill(password,'\0');
        }
    }

    void startLocalTest(Feedback feedback) {
        if(closed) return;
        background.execute(() -> {
            if(closed) return;
            try {
                PasswordAccount account=V1LanConfig.readAccount(context);
                V1LanConfig config=V1LanConfig.create("127.0.0.1","127.0.0.1",account,false);
                bootLocalTest(config,feedback);
            } catch(IllegalArgumentException | IllegalStateException e) {
                report(feedback,e.getMessage());
            } catch(IOException | SecurityException e) {
                report(feedback,"Local web test did not start. Check port 8080 and app storage.");
            }
        });
    }

    /** Use only a local system-picker grant. The password char[] and file are never persisted. */
    void startProvisionedTls(Uri selected,String local,String peer,String host,char[] password,Feedback feedback) {
        if(closed) { Arrays.fill(password,'\0'); return; }
        try {
            background.execute(() -> {
                try {
                    if(closed) return;
                    if(selected==null || !"content".equals(selected.getScheme()))
                        throw new IllegalArgumentException("Select the supplied PKCS#12 from Android's document picker.");
                    PasswordAccount account=V1LanConfig.readAccount(context);
                    V1LanConfig config=V1LanConfig.create(local,peer,account,true);
                    V1TlsCredential.Endpoint identity;
                    try(InputStream stream=context.getContentResolver().openInputStream(selected)) {
                        if(stream==null) throw new IOException("The selected certificate file could not be read.");
                        identity=V1TlsCredential.load(stream,password,host,config.binding);
                    }
                    if(closed) return;
                    ensurePorts();
                    String origin=identity.origin(V1LanConfig.PORT);
                    String permitted=config.peer.getHostAddress();
                    Routes.Config configuration=new Routes.Config(Collections.singleton(origin),
                        permitted::equals,config.account,V1LanConfig.MAX_UPLOAD_BYTES,1,60L*60*1000);
                    closeServer();
                    server=new LanHttpServer(new Routes(new NotifyingPorts(ports,playerPorts),configuration),
                        config.binding,V1LanConfig.PORT,4,10_000,300_000,identity.factory);
                    if(closed) { closeServer(); return; }
                    report(feedback,"Provisioned HTTPS: " + origin + " · permitted " + permitted);
                } catch(IllegalArgumentException | IllegalStateException e) {
                    report(feedback,e.getMessage());
                } catch(GeneralSecurityException e) {
                    report(feedback,"HTTPS identity rejected. Verify the PKCS#12 password, exact SAN, dates and server chain. No HTTP fallback.");
                } catch(IOException | SecurityException e) {
                    report(feedback,"HTTPS did not start. Check the certificate file, binding IP and port. No HTTP fallback.");
                } finally { Arrays.fill(password,'\0'); }
            });
        } catch(RejectedExecutionException e) {
            Arrays.fill(password,'\0');
        }
    }

    void disable(Feedback feedback) {
        if(closed) return;
        background.execute(() -> {
            closeServer();
            report(feedback,"Local web test is off.");
        });
    }
    private void bootLocalTest(V1LanConfig v,Feedback feedback) throws IOException {
        if(closed) return;
        ensurePorts();
        if(v.tls || !v.binding.isLoopbackAddress() || !v.peer.isLoopbackAddress())
            throw new IllegalArgumentException("This candidate only supports the disposable local lab.");
        String permitted=v.peer.getHostAddress();
        Routes.Config configuration=new Routes.Config(Collections.singleton(v.origin),
                peer -> permitted.equals(peer),v.account,V1LanConfig.MAX_UPLOAD_BYTES,1,20L*60*1000,permitted);
        closeServer();
        server=new LanHttpServer(new Routes(new NotifyingPorts(ports,playerPorts),configuration),
                v.binding,V1LanConfig.PORT,4,10_000,300_000,ServerSocketFactory.getDefault());
        if(closed) { closeServer(); return; }
        report(feedback,"Disposable local web test: " + v.origin + " · localhost only");
    }

    private void ensurePorts() throws IOException {
        if(playerPorts==null) {
            MediaPlaylistStore store=new MediaPlaylistStore(new File(context.getFilesDir(),"amp-v1-store"),
                    V1LanConfig.MAX_UPLOAD_BYTES,V1LanConfig.STORAGE_QUOTA_BYTES);
            playerPorts=new V1PlaybackPorts(store,playback);
            ports=new StorePlayerPorts(store,playerPorts,this::asset);
        }
    }

    private StorePlayerPorts ports;

    private Routes.Response asset(String path) {
        final String file,mime;
        switch(path) {
            case "/": file="index.html"; mime="text/html; charset=UTF-8"; break;
            case "/playlist": file="playlist.html"; mime="text/html; charset=UTF-8"; break;
            case "/assets/control.js": file="control.js"; mime="text/javascript; charset=UTF-8"; break;
            case "/assets/control.css": file="control.css"; mime="text/css; charset=UTF-8"; break;
            default: return null;
        }
        try(InputStream in=context.getAssets().open(file); ByteArrayOutputStream out=new ByteArrayOutputStream()) {
            byte[] buffer=new byte[8192];
            for(int n; (n=in.read(buffer))!=-1;) {
                if(out.size()+n>262_144) return null;
                out.write(buffer,0,n);
            }
            return new Routes.Response(200,mime,out.toByteArray());
        } catch(IOException e) { return null; }
    }

    private void report(Feedback feedback,String message) {
        main.post(() -> { if(!closed) feedback.report(message); });
    }

    private void closeServer() {
        if(server!=null) { server.close(); server=null; }
    }

    @Override public void close() {
        closed=true;
        background.execute(() -> {
            closeServer();
            if(playerPorts!=null) { playerPorts.close(); playerPorts=null; }
            ports=null;
        });
        background.shutdown();
    }

    private static final class NotifyingPorts implements Routes.Ports {
        private final StorePlayerPorts d;
        private final V1PlaybackPorts player;
        NotifyingPorts(StorePlayerPorts d,V1PlaybackPorts player) { this.d=d; this.player=player; }
        @Override public Routes.State state() throws Routes.Failure { return d.state(); }
        @Override public List<Routes.Media> media() throws Routes.Failure { return d.media(); }
        @Override public Routes.Media upload(String name,long size,InputStream body)
                throws IOException,Routes.Failure { return d.upload(name,size,body); }
        @Override public Routes.Playlist playlist() throws Routes.Failure { return d.playlist(); }
        @Override public Routes.Playlist replacePlaylist(long revision,List<Routes.Entry> entries,String mode,
                                                         Map<String,String> customNext) throws Routes.Failure {
            Routes.Playlist saved=d.replacePlaylist(revision,entries,mode,customNext);
            player.playlistChanged();
            return saved;
        }
        @Override public long submit(Routes.Command command) throws Routes.Failure { return d.submit(command); }
        @Override public JsonObject commandResult(long id) throws Routes.Failure { return d.commandResult(id); }
        @Override public Routes.Response asset(String path) { return d.asset(path); }
    }
}



