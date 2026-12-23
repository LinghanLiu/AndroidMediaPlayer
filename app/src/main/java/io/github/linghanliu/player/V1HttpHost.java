package io.github.linghanliu.player;

import android.content.Context;
import android.os.Handler;
import android.net.Uri;
import android.os.Looper;
import android.os.SystemClock;
import androidmediaplayer.playlist.MediaPlaylistStore;
import amp.http.LanHttpServer;
import amp.http.LocalAdminEnrollment;
import amp.http.LoopbackSetupServer;
import amp.http.PasswordAccount;
import amp.http.Routes;
import amp.http.StorePlayerPorts;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import javax.net.ServerSocketFactory;

/** C05 Activity-scoped host. Factory setup, ordinary loopback and provisioned TLS never share a listener. */
final class V1HttpHost implements AutoCloseable {
    interface Feedback { void report(String message); }

    private final Context context;
    private final PlaybackController playback;
    private final V1SurfacePreview preview;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final ExecutorService background=Executors.newSingleThreadExecutor();
    private volatile boolean closed;
    private LanHttpServer server;
    private LoopbackSetupServer firstSetup;
    private final Object setupGate=new Object();
    private long setupGeneration, setupExpiresAt;
    private static final long SETUP_LIFETIME_MS=10L*60*1000;
    private volatile V1PlaybackPorts playerPorts;

    V1HttpHost(Context context,PlaybackController playback,V1SurfacePreview preview) {
        this.context=context.getApplicationContext(); this.playback=playback; this.preview=preview;
    }

    void operatorStop() {
        if(closed) return;
        background.execute(() -> {
            if(closed) return;
            V1PlaybackPorts p=playerPorts;
            if(p==null) playback.stop(); else p.operatorStop();
        });
    }

    void operatorOpen(String uri) {
        if(closed) return;
        background.execute(() -> {
            if(closed) return;
            if(V1LanConfig.accountState(context)!=V1LanConfig.AccountState.PROVISIONED) return;
            try {
                ensurePorts();
                V1PlaybackPorts p=playerPorts;
                if(p!=null) p.operatorOpen(uri);
            } catch(IOException failedStorage) {
                // A viewer's own picked file is still usable; no automatic repeat is inferred.
                playback.play(uri,PlaybackController.LoopMode.NONE);
            }
        });
    }
    void startWindowsFirstSetup(Feedback feedback) {
        submit(() -> {
            if(closed) return;
            if(V1LanConfig.accountState(context)!=V1LanConfig.AccountState.FRESH) {
                report(feedback,"First setup is unavailable. Existing account data was not changed.");
                return;
            }
            closeFirstSetup();
            closeServer();
            final long run;
            synchronized(setupGate) {
                run=++setupGeneration;
                setupExpiresAt=SystemClock.elapsedRealtime()+SETUP_LIFETIME_MS;
            }
            try {
                final LocalAdminEnrollment enrollment=V1LanConfig.openFactoryEnrollment(context);
                firstSetup=new LoopbackSetupServer(enrollment,(username,verifier) -> {
                    synchronized(setupGate) {
                        if(closed || setupGeneration!=run || SystemClock.elapsedRealtime()>=setupExpiresAt)
                            return false;
                        return V1LanConfig.commitFirstAccount(context,username,verifier);
                    }
                },this::setupAsset,V1LanConfig.PORT,V1LanConfig.PORT,() -> submit(() -> completeWindowsSetup(run,feedback)));
                if(closed) {closeFirstSetup();return;}
                main.postDelayed(() -> submit(() -> expireSetup(run,feedback)),SETUP_LIFETIME_MS);
                report(feedback,"First setup is open on http://127.0.0.1:" + V1LanConfig.PORT + " (10 min, no LAN or controls).");
            } catch(IOException | IllegalArgumentException | IllegalStateException | SecurityException failed) {
                closeFirstSetup();
                report(feedback,"First setup did not start. Check localhost port " + V1LanConfig.PORT + ". No LAN listener was opened.");
            }
        });
    }

    private void expireSetup(long run,Feedback feedback) {
        synchronized(setupGate) {
            if(closed || setupGeneration!=run) return;
        }
        closeFirstSetup();
        report(feedback,"The local first-setup window expired. Start it again on this Android device.");
    }

    private void completeWindowsSetup(long run,Feedback feedback) {
        synchronized(setupGate) {
            if(closed || setupGeneration!=run) return;
        }
        // Backend invokes this only after the setup reply is sent and its listener closed.
        closeFirstSetup();
        try {
            V1LanConfig config=V1LanConfig.create("127.0.0.1","127.0.0.1",V1LanConfig.readAccount(context),false);
            bootLocalTest(config,feedback);
        } catch(IOException | IllegalArgumentException | IllegalStateException | SecurityException failed) {
            report(feedback,"Password change saved. Start localhost sign-in again on this Android device; no LAN listener was opened.");
        }
    }

    private void submit(Runnable command) {
        if(closed) return;
        try { background.execute(command); } catch(RejectedExecutionException ignored) { }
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
                report(feedback,"Local web test did not start. Check localhost port 8081 and app storage.");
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
                    closeFirstSetup();
                    closeServer();
                    server=new LanHttpServer(new Routes(ports,configuration),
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
            closeFirstSetup();
            closeServer();
            report(feedback,"Web control is off.");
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
        closeFirstSetup();
        closeServer();
        server=new LanHttpServer(new Routes(ports,configuration),
                v.binding,V1LanConfig.PORT,4,10_000,300_000,ServerSocketFactory.getDefault());
        if(closed) { closeServer(); return; }
        report(feedback,"Disposable local web test: " + v.origin + " · localhost only");
    }

    private void ensurePorts() throws IOException {
        if(playerPorts==null) {
            MediaPlaylistStore store=new MediaPlaylistStore(new File(context.getFilesDir(),"amp-v1-store"),
                    V1LanConfig.MAX_UPLOAD_BYTES,V1LanConfig.STORAGE_QUOTA_BYTES);
            playerPorts=new V1PlaybackPorts(store,playback,preview);
            ports=new StorePlayerPorts(store,playerPorts,this::asset);
        }
    }

    private StorePlayerPorts ports;

    private Routes.Response setupAsset(String path) {
        switch(path) {
            case "/": return assetFile("setup.html","text/html; charset=UTF-8");
            case "/assets/setup.js": return assetFile("setup.js","text/javascript; charset=UTF-8");
            case "/assets/setup.css": return assetFile("setup.css","text/css; charset=UTF-8");
            default: return null;
        }
    }

    private Routes.Response asset(String path) {
        final String file,mime;
        switch(path) {
            case "/": file="index.html"; mime="text/html; charset=UTF-8"; break;
            case "/playlist": file="playlist.html"; mime="text/html; charset=UTF-8"; break;
            case "/library": file="library.html"; mime="text/html; charset=UTF-8"; break;
            case "/assets/control.js": file="control.js"; mime="text/javascript; charset=UTF-8"; break;
            case "/assets/control.css": file="control.css"; mime="text/css; charset=UTF-8"; break;
            default: return null;
        }
        return assetFile(file,mime);
    }

    private Routes.Response assetFile(String file,String mime) {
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

    private void closeFirstSetup() {
        synchronized(setupGate) {
            setupGeneration++;
            setupExpiresAt=0;
        }
        LoopbackSetupServer closing=firstSetup;
        firstSetup=null;
        if(closing!=null) closing.close();
    }

    private void closeServer() {
        if(server!=null) { server.close(); server=null; }
    }

    @Override public void close() {
        closed=true;
        background.execute(() -> {
            closeFirstSetup();
            closeServer();
            if(playerPorts!=null) { playerPorts.close(); playerPorts=null; }
            ports=null;
        });
        background.shutdown();
    }

}








