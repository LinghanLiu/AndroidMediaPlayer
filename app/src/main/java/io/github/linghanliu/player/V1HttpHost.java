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

/** C06 activity-scoped host. Ordinary loopback and provisioned TLS are explicit, separate modes. */
final class V1HttpHost implements AutoCloseable {
    interface Feedback { void report(String message); }

    private final Context context;
    private final PlaybackController playback;
    private final V1SurfacePreview preview;
    private final AndroidStillImageValidator imageValidator=new AndroidStillImageValidator();
    private final Handler main=new Handler(Looper.getMainLooper());
    private final ExecutorService background=Executors.newSingleThreadExecutor();
    private volatile boolean closed;
    private LanHttpServer server;
    private volatile V1PlaybackPorts playerPorts;

    V1HttpHost(Context context,PlaybackController playback,V1SurfacePreview preview) {
        this.context=context.getApplicationContext(); this.playback=playback; this.preview=preview;
    }

    boolean groupOwnsPlayback(){return productionSync!=null&&productionSync.ownsPlayback();}
    private volatile boolean groupForeground, groupSurface;
    void groupForeground(boolean visible){groupForeground=visible;ProductionSync p=productionSync;if(p!=null)p.foreground(visible);}
    void groupSurface(boolean valid){groupSurface=valid;ProductionSync p=productionSync;if(p!=null)p.surface(valid);}
    void startConfiguredSync(){if((new File(context.getFilesDir(),"sync-peer/profile.properties").isFile()||new File(context.getFilesDir(),"sync-peer/enroll-lab-identity").isFile()))background.execute(() -> {try{ensurePorts();}catch(IOException blocked){}}); }
    void operatorStop() {
        if(groupOwnsPlayback())return;
        if(closed) return;
        background.execute(() -> {
            if(closed) return;
            V1PlaybackPorts p=playerPorts;
            if(p==null) playback.stop(); else p.operatorStop();
        });
    }

    void operatorOpen(String uri) {
        if(groupOwnsPlayback())return;
        if(closed) return;
        background.execute(() -> {
            if(closed) return;
            String imageMime=selectedImageMime(uri);
            try {
                ensurePorts();
                V1PlaybackPorts p=playerPorts;
                if(p!=null) p.operatorOpen(uri,imageMime);
            } catch(IOException failedStorage) {
                // A picked local file is still usable if playlist storage is not ready.
                if(imageMime!=null) playback.playStillUri(uri,imageMime,StillPlaybackClock.DEFAULT_DURATION_MS);
                else playback.play(uri,PlaybackController.LoopMode.NONE);
            }
        });
    }
    private String selectedImageMime(String value) {
        Uri uri=Uri.parse(value);
        if("content".equalsIgnoreCase(uri.getScheme())) {
            try {
                String type=context.getContentResolver().getType(uri);
                if("image/png".equals(type) || "image/jpeg".equals(type)) return type;
                try(android.database.Cursor cursor=context.getContentResolver().query(uri,
                      new String[]{android.provider.OpenableColumns.DISPLAY_NAME},null,null,null)) {
                    if(cursor!=null && cursor.moveToFirst()) {
                        String mime=AndroidStillImageDecoder.mimeForName(cursor.getString(0));
                        if(mime!=null) return mime;
                    }
                }
            } catch(RuntimeException ignored) { }
        }
        return AndroidStillImageDecoder.mimeForName(uri.getPath());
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
                    closeServer(); // A credential transition, including an uncertain write, may never leave the old listener active.
                    V1LanConfig.saveAccount(context,username,encoded);
                    report(feedback,"Management account saved. The web listener is off; start it again if needed.");
                } catch(IllegalArgumentException | IllegalStateException e) {
                    report(feedback,"The management account was not saved. Check the fields or storage; no credentials were reset.");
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
                PasswordAccount account=V1LanConfig.readLocalAccount(context);
                V1LanConfig config=V1LanConfig.create("127.0.0.1","127.0.0.1",account,false);
                bootLocalTest(config,feedback);
            } catch(IllegalArgumentException | IllegalStateException e) {
                report(feedback,e.getMessage());
            } catch(IOException | GeneralSecurityException | SecurityException e) {
                report(feedback,"Local web control did not start. Check device port 18083 and account storage.");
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
                    PasswordAccount account=V1LanConfig.readLanAccount(context);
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
                    server=new LanHttpServer(new Routes(ports,configuration,syncControl),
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
            report(feedback,"Web control is off.");
        });
    }
    private void bootLocalTest(V1LanConfig v,Feedback feedback) throws IOException {
        if(closed) return;
        ensurePorts();
        if(v.tls || !v.binding.isLoopbackAddress() || !v.peer.isLoopbackAddress())
            throw new IllegalArgumentException("Local web control must bind exactly to loopback.");
        String permitted=v.peer.getHostAddress();
        Routes.Config configuration=new Routes.Config(Collections.singleton(v.origin),
                peer -> permitted.equals(peer),v.account,V1LanConfig.MAX_UPLOAD_BYTES,1,20L*60*1000,permitted);
        closeServer();
        server=new LanHttpServer(new Routes(ports,configuration,syncControl),
                v.binding,V1LanConfig.PORT,4,10_000,300_000,ServerSocketFactory.getDefault());
        if(closed) { closeServer(); return; }
        report(feedback,"Windows localhost web control: " + v.origin + " · localhost only");
    }

    private void ensurePorts() throws IOException {
        if(playerPorts==null) {
            MediaPlaylistStore store=new MediaPlaylistStore(new File(context.getFilesDir(),"amp-v1-store"),
                    V1LanConfig.MAX_UPLOAD_BYTES,V1LanConfig.STORAGE_QUOTA_BYTES);
            playerPorts=new V1PlaybackPorts(store,playback,preview,imageValidator);
            productionSync=new ProductionSync(context,store,playerPorts,playback);
            syncControl=new amp.http.PairedSyncControl(productionSync); playerPorts.guardForGroup(productionSync::ownsPlayback); productionSync.foreground(groupForeground); productionSync.surface(groupSurface);productionSync.boot();
            ports=new StorePlayerPorts(store,playerPorts,this::asset,AndroidStillImageDecoder.supported()?imageValidator:null);
        }
    }

    private StorePlayerPorts ports;
    private volatile ProductionSync productionSync;
    private amp.http.PairedSyncControl syncControl;

    private Routes.Response asset(String path) {
        final String file,mime;
        switch(path) {
            case "/": file="index.html"; mime="text/html; charset=UTF-8"; break;
            case "/playlist": file="playlist.html"; mime="text/html; charset=UTF-8"; break;
            case "/library": file="library.html"; mime="text/html; charset=UTF-8"; break;
            case "/assets/control.js": file="control.js"; mime="text/javascript; charset=UTF-8"; break;
            case "/assets/sync-control.js": file="sync-control.js"; mime="text/javascript; charset=UTF-8"; break;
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
            if(syncControl!=null) {syncControl.close();syncControl=null;}
            if(productionSync!=null) {productionSync.close();productionSync=null;}
            if(playerPorts!=null) { playerPorts.close(); playerPorts=null; }
            ports=null;
        });
        background.shutdown();
    }

}






