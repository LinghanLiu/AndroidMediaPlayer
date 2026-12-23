package io.github.linghanliu.player;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.security.KeyChain;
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
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/** Automatically opens only the factory-authorized HTTPS endpoint. */
final class V1HttpHost implements AutoCloseable {
    interface Feedback { void report(String message); }

    private final Context context;
    private final PlaybackController playback;
    private final V1SurfacePreview preview;
    private final WebPlaybackDisplayGate displayGate;
    private final AndroidStillImageValidator imageValidator=new AndroidStillImageValidator();
    private final Handler main=new Handler(Looper.getMainLooper());
    private final ExecutorService operator=Executors.newSingleThreadExecutor();
    private final ExecutorService management=Executors.newSingleThreadExecutor();
    private final AtomicLong refreshVersion=new AtomicLong();
    private final AtomicBoolean invalidateOnRefresh=new AtomicBoolean();
    private static final int[] RETRY_DELAY_MS={1000,2500,5000,10_000};
    private volatile boolean closed;
    private final Object serverLock=new Object();
    private LanHttpServer server;
    private volatile String activeBinding;
    private final ConnectivityManager connectivity;
    private boolean watchingNetwork;
    private boolean watchingPolicy;
    private boolean observing;
    private volatile String managementStatus="Checking web control…";
    private volatile Feedback managementFeedback;
    private final Runnable refreshJob=() -> {
        if(closed) return;
        submitRefresh(refreshVersion.get(),0);
    };
    private final ConnectivityManager.NetworkCallback networkObserver=new ConnectivityManager.NetworkCallback() {
        @Override public void onAvailable(Network network) { scheduleRefresh(); }
        @Override public void onLost(Network network) { scheduleRefresh(); }
        @Override public void onLinkPropertiesChanged(Network network,LinkProperties props) { scheduleRefresh(); }
        @Override public void onCapabilitiesChanged(Network network,NetworkCapabilities caps) { scheduleRefresh(); }
    };
    private final BroadcastReceiver policyObserver=new BroadcastReceiver() {
        @Override public void onReceive(Context c,Intent intent) {
            invalidateOnRefresh.set(true);
            scheduleRefresh();
        }
    };
    private volatile V1PlaybackPorts playerPorts;

    V1HttpHost(Context context,PlaybackController playback,V1SurfacePreview preview) {
        this(context,playback,preview,new WebPlaybackDisplayGate(false));
    }

    V1HttpHost(Context context,PlaybackController playback,V1SurfacePreview preview,WebPlaybackDisplayGate displayGate) {
        this.displayGate=displayGate;
        this.context=context.getApplicationContext(); this.playback=playback; this.preview=preview;
        connectivity=this.context.getSystemService(ConnectivityManager.class);
    }

    void operatorStop() {
        if(closed) return;
        operator.execute(() -> {
            if(closed) return;
            V1PlaybackPorts p=playerPorts;
            if(p==null) playback.stop(); else p.operatorStop();
        });
    }

    void operatorOpen(String uri) {
        if(closed) return;
        operator.execute(() -> {
            if(closed) return;
            String imageMime=selectedImageMime(uri);
            try {
                ensurePorts();
                V1PlaybackPorts p=playerPorts;
                if(p!=null) p.operatorOpen(uri,imageMime);
            } catch(IOException failedStorage) {
                if(closed) return;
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
        if(BuildConfig.AMP_EXISTING_DEVELOPER_DEVICE) {
            Arrays.fill(password,'\0');
            report(feedback,"The separate developer HTTPS account is provisioned outside the player; original login is unchanged.");
            return;
        }
        if(closed) { Arrays.fill(password,'\0'); return; }
        try {
            management.execute(() -> {
                try {
                    if(closed) return;
                    if(!V1LanConfig.validUsername(username))
                        throw new IllegalArgumentException("Use 1–64 permitted username characters.");
                    String encoded=PasswordAccount.newRecord(password);
                    if(closed) return;
                    closeServer(); // A credential transition, including an uncertain write, may never leave the old listener active.
                    V1LanConfig.saveAccount(context,username,encoded);
                    report(feedback,"Management account saved.");
                    invalidateOnRefresh.set(true);
                    scheduleRefresh();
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

    String managementStatus() { return managementStatus; }

    /** The one owner can attach a local screen without restarting its HTTPS listening socket. */
    void observe(Feedback feedback) {
        if(closed) return;
        managementFeedback=feedback;
        if(observing)return;
        observing=true;
        try {
            if(connectivity!=null) { connectivity.registerDefaultNetworkCallback(networkObserver); watchingNetwork=true; }
            IntentFilter filter=new IntentFilter(Intent.ACTION_APPLICATION_RESTRICTIONS_CHANGED);
            filter.addAction(KeyChain.ACTION_KEY_ACCESS_CHANGED);
            if(Build.VERSION.SDK_INT>=33) context.registerReceiver(policyObserver,filter,Context.RECEIVER_NOT_EXPORTED);
            else context.registerReceiver(policyObserver,filter);
            watchingPolicy=true;
        } catch(RuntimeException observerUnavailable) {
            // Startup still checks actual policy and exact network state once.
        }
        scheduleRefresh();
    }

    void displayReady(boolean ready) {
        if(closed || !displayGate.setReady(ready))return;
        V1PlaybackPorts ports=playerPorts;
        if(ports==null)playback.stop();
        else ports.displayLost();
    }

    private void scheduleRefresh() {
        if(closed) return;
        refreshVersion.incrementAndGet();
        main.removeCallbacks(refreshJob);
        main.postDelayed(refreshJob,150);
    }

    private void status(String message) {
        if(message.equals(managementStatus)) return;
        managementStatus=message;
        if(managementFeedback!=null) report(managementFeedback,message);
    }

    private void submitRefresh(long version,int attempt) {
        if(closed || version!=refreshVersion.get()) return;
        try { management.execute(() -> refresh(version,attempt)); }
        catch(RejectedExecutionException ignored) { }
    }

    private void retryIfCurrent(long version,int attempt) {
        if(attempt<RETRY_DELAY_MS.length && !closed && version==refreshVersion.get())
            main.postDelayed(() -> submitRefresh(version,attempt+1),RETRY_DELAY_MS[attempt]);
    }

    private void refresh(long version,int attempt) {
        if(closed || version!=refreshVersion.get()) return;
        if(invalidateOnRefresh.getAndSet(false)) closeServer();
        try {
            V1LanTlsSettings policy=BuildConfig.AMP_EXISTING_DEVELOPER_DEVICE ? null : V1LanTlsSettings.read(context);
            DevOwnedWebTlsLab.Settings lab=policy==null ? DevOwnedWebTlsLab.read(context) : null;
            if(lab!=null) policy=lab.policy;
            if(policy==null) {
                closeServer();
                status("Web control is not provisioned. Contact the equipment supplier.");
                return;
            }
            String bind=policy.discoverBind(connectivity);
            if(bind==null) {
                closeServer();
                status("Waiting for the authorized wired or Wi-Fi network.");
                retryIfCurrent(version,attempt);
                return;
            }
            String bindingKey=policy.bindingKey(bind)+(lab==null?"":lab.discriminator());
            if(bindingKey.equals(activeBinding)) return;
            closeServer(); // Never leave a previous listen scope active after a network/policy change.
            if(attempt==0) status("Checking web control…");
            InetAddress address=V1LanConfig.parsePrivate(bind);
            if(address.isLoopbackAddress() || NetworkInterface.getByInetAddress(address)==null)
                throw new IOException("The selected private LAN address changed.");
            V1TlsCredential.Endpoint identity=lab==null
                ? V1TlsCredential.openGranted(context,policy.endpointHost(bind),policy.alias)
                : lab.open(context,connectivity);
            if(closed || version!=refreshVersion.get()) return;
            // Require the current intended link and usable protected identity before changing a fresh account.
            V1LanTlsSettings current=BuildConfig.AMP_EXISTING_DEVELOPER_DEVICE ? null : V1LanTlsSettings.read(context);
            DevOwnedWebTlsLab.Settings refreshedLab=current==null ? DevOwnedWebTlsLab.read(context) : null;
            if(refreshedLab!=null) current=refreshedLab.policy;
            if(!policy.sameAs(current) || !bind.equals(current.discoverBind(connectivity)) ||
                    (lab==null)!=(refreshedLab==null) ||
                    lab!=null && !lab.discriminator().equals(refreshedLab.discriminator())) {
                scheduleRefresh();
                return;
            }
            final PasswordAccount account;
            if(BuildConfig.AMP_EXISTING_DEVELOPER_DEVICE) {
                if(lab==null)throw new GeneralSecurityException("The dedicated developer policy is missing.");
                // A distinct one-time sealed verifier; never read, seed or replace the installed app's original account.
                account=lab.sealDeviceAccount();
            } else {
                V1LanConfig.seedFactoryAccount(context,policy.initialUser,policy.initialVerifier);
                account=V1LanConfig.readLanAccount(context);
            }
            ensurePorts();
            String origin=identity.origin(V1LanConfig.PORT);
            Routes.Config routes=new Routes.Config(Collections.singleton(origin),policy.scope::allows,
                account,V1LanConfig.MAX_UPLOAD_BYTES,1,60L*60*1000);
            synchronized(serverLock) {
                if(closed || version!=refreshVersion.get()) return;
                server=new LanHttpServer(new Routes(ports,routes),address,V1LanConfig.PORT,4,
                    10_000,300_000,identity.factory);
                activeBinding=bindingKey;
            }
            status("Web control: "+origin);
        } catch(DevOwnedWebTlsLab.Pending awaitingCertificate) {
            closeServer();
            status("Developer web control is waiting for the issued public certificate.");
            retryIfCurrent(version,attempt);
        } catch(IllegalStateException notReady) {
            closeServer();
            status("Web control is waiting for a valid administrator account.");
        } catch(IOException | GeneralSecurityException transientUnavailable) {
            closeServer();
            status("Web control is unavailable. Contact the equipment supplier.");
            retryIfCurrent(version,attempt);
        } catch(RuntimeException invalid) {
            closeServer();
            status("Web control is unavailable. Contact the equipment supplier.");
        }
    }

    private synchronized void ensurePorts() throws IOException {
        if(closed) throw new IOException("Management host closed.");
        if(playerPorts==null) {
            MediaPlaylistStore store=new MediaPlaylistStore(new File(context.getFilesDir(),"amp-v1-store"),
                    V1LanConfig.MAX_UPLOAD_BYTES,V1LanConfig.STORAGE_QUOTA_BYTES);
            V1PlaybackPorts created=new V1PlaybackPorts(store,playback,preview,imageValidator,displayGate);
            ports=new StorePlayerPorts(store,created,this::asset,AndroidStillImageDecoder.supported()?imageValidator:null);
            playerPorts=created;
        }
    }

    private StorePlayerPorts ports;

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
        synchronized(serverLock) {
            if(server!=null) { server.close(); server=null; }
            activeBinding=null;
        }
    }

    @Override public void close() {
        if(closed) return;
        closed=true;
        main.removeCallbacks(refreshJob);
        if(watchingNetwork) { try { connectivity.unregisterNetworkCallback(networkObserver); } catch(RuntimeException ignored) { } }
        if(watchingPolicy) { try { context.unregisterReceiver(policyObserver); } catch(RuntimeException ignored) { } }
        closeServer();
        operator.execute(() -> {
            synchronized(this) {
                if(playerPorts!=null) { playerPorts.close(); playerPorts=null; }
                ports=null;
            }
        });
        operator.shutdown();
        management.shutdown();
    }

}






