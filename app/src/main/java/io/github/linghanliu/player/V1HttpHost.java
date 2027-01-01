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

/** Automatically opens the account-protected HTTP endpoint on the current network. */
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
    private volatile java.util.function.Consumer<ProjectionConfig> projectionObserver;
    private volatile java.util.function.Consumer<ScalableMeshParser.LutData> scalableLutObserver;
    private volatile java.util.function.Consumer<android.graphics.Bitmap> projectionMaskObserver;
    private volatile java.util.function.Consumer<Boolean> sourcePreSlicedObserver;
    private volatile java.util.function.Supplier<Float> glFpsSupplier;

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

    void operatorPlay() {
        if(closed) return;
        operator.execute(() -> {
            if(closed) return;
            try { ensurePorts(); } catch(IOException ignored) { }
            V1PlaybackPorts p=playerPorts;
            if(p!=null) p.operatorPlay();
        });
    }

    void operatorNext() {
        if(closed) return;
        operator.execute(() -> {
            if(closed) return;
            try { ensurePorts(); } catch(IOException ignored) { }
            V1PlaybackPorts p=playerPorts;
            if(p!=null) p.operatorNext();
        });
    }

    void operatorPrevious() {
        if(closed) return;
        operator.execute(() -> {
            if(closed) return;
            try { ensurePorts(); } catch(IOException ignored) { }
            V1PlaybackPorts p=playerPorts;
            if(p!=null) p.operatorPrevious();
        });
    }

    MultiBoxSync.Status syncStatus() {
        V1PlaybackPorts p=playerPorts;
        return p!=null ? p.currentSyncStatus() : null;
    }

    java.util.List<LanDiscoveryManager.Peer> discoveredPeers() {
        V1PlaybackPorts p=playerPorts;
        return p!=null ? p.discoveredPeers() : java.util.Collections.emptyList();
    }

    void probeCluster() {
        V1PlaybackPorts p=playerPorts;
        if(p!=null) p.probeCluster();
    }

    EmergencyApManager emergencyAp() {
        V1PlaybackPorts p=playerPorts;
        return p!=null ? p.emergencyApManager() : null;
    }

    void onDisplayOrientationChanged() {
        V1PlaybackPorts p = playerPorts;
        if (p != null) p.onDisplayOrientationChanged();
    }

    void observeProjection(java.util.function.Consumer<ProjectionConfig> listener) {
        projectionObserver = listener;
        V1PlaybackPorts p = playerPorts;
        if (p != null) p.setProjectionListener(listener);
    }

    void observeScalableLut(java.util.function.Consumer<ScalableMeshParser.LutData> listener) {
        scalableLutObserver = listener;
        V1PlaybackPorts p = playerPorts;
        if (p != null) p.setScalableLutListener(listener);
    }

    void observeProjectionMask(java.util.function.Consumer<android.graphics.Bitmap> listener) {
        projectionMaskObserver = listener;
        V1PlaybackPorts p = playerPorts;
        if (p != null) p.setProjectionMaskListener(listener);
    }

    void observeSourcePreSliced(java.util.function.Consumer<Boolean> listener) {
        sourcePreSlicedObserver = listener;
        V1PlaybackPorts p = playerPorts;
        if (p != null) p.setSourcePreSlicedListener(listener);
    }

    void setGlFpsSupplier(java.util.function.Supplier<Float> supplier) {
        glFpsSupplier = supplier;
        V1PlaybackPorts p = playerPorts;
        if (p != null) p.setGlFpsSupplier(supplier);
    }

    void cycleSyncRole(Runnable onUpdated) {
        if(closed) return;
        operator.execute(() -> {
            if(closed) return;
            try {
                ensurePorts();
                V1PlaybackPorts p=playerPorts;
                if(p!=null) p.cycleSyncRole();
            } catch(IOException ignored) { }
            if(onUpdated!=null) main.post(onUpdated);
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
        if(closed) return;
        boolean lost = displayGate.setReady(ready);
        if(ready && displayGate.lease()!=null) {
            operator.execute(() -> {
                if(closed) return;
                try { ensurePorts(); } catch(IOException ignored) { }
                V1PlaybackPorts p=playerPorts;
                if(p!=null) p.autoStartIfIdle();
            });
            return;
        }
        if(!lost) return;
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
        if(!closed && version==refreshVersion.get()) {
            int delay = attempt < RETRY_DELAY_MS.length ? RETRY_DELAY_MS[attempt] : 5000;
            main.postDelayed(() -> submitRefresh(version, attempt + 1), delay);
        }
    }

    private String resolveLanIpv4() {
        Network network=connectivity==null?null:connectivity.getActiveNetwork();
        LinkProperties link=network==null?null:connectivity.getLinkProperties(network);
        if(link!=null) for(android.net.LinkAddress entry:link.getLinkAddresses()) {
            InetAddress ip=entry.getAddress();
            if(ip instanceof java.net.Inet4Address && !ip.isLoopbackAddress()) {
                return ip.getHostAddress();
            }
        }
        // Fallback for offline LAN / slow boot DHCP where ConnectivityManager has no active default network yet.
        try {
            String fallback=null;
            for(NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if(!nif.isUp() || nif.isLoopback()) continue;
                String name=nif.getName()==null?"":nif.getName().toLowerCase(java.util.Locale.ROOT);
                for(InetAddress ip : Collections.list(nif.getInetAddresses())) {
                    if(ip instanceof java.net.Inet4Address && !ip.isLoopbackAddress() && !ip.isLinkLocalAddress()) {
                        if(name.startsWith("eth") || name.startsWith("wlan")) return ip.getHostAddress();
                        if(fallback==null) fallback=ip.getHostAddress();
                    }
                }
            }
            return fallback;
        } catch(IOException | RuntimeException ignored) {
            return null;
        }
    }

    private java.util.List<String> resolveAllLanIpv4s() {
        java.util.LinkedHashSet<String> ips = new java.util.LinkedHashSet<>();
        String primary = resolveLanIpv4();
        if (primary != null) ips.add(primary);
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp() || nif.isLoopback()) continue;
                for (InetAddress ip : Collections.list(nif.getInetAddresses())) {
                    if (ip instanceof java.net.Inet4Address && !ip.isLoopbackAddress() && !ip.isLinkLocalAddress()) {
                        ips.add(ip.getHostAddress());
                    }
                }
            }
        } catch (IOException | RuntimeException ignored) { }
        return new java.util.ArrayList<>(ips);
    }

    private void refresh(long version,int attempt) {
        if(closed || version!=refreshVersion.get()) return;
        if(invalidateOnRefresh.getAndSet(false)) closeServer();
        try {
            java.util.List<String> allIps = resolveAllLanIpv4s();
            if(allIps.isEmpty()) {
                closeServer(); status("Waiting for network · HTTP management starts automatically");
                retryIfCurrent(version,attempt); return;
            }
            String bindingKey = String.join(",", allIps);
            if(bindingKey.equals(activeBinding)) return;
            closeServer();
            InetAddress address = InetAddress.getByName("0.0.0.0");
            PasswordAccount account = SimpleWebAccount.read(context);
            ensurePorts();
            File sessionFile = new File(context.getNoBackupFilesDir(), "http-browser-sessions");
            LanHttpServer bound = null;
            int boundPort = V1LanConfig.PORT;
            int[] candidatePorts = new int[]{V1LanConfig.PORT, V1LanConfig.FALLBACK_PORT};
            IOException lastIo = null;
            for (int port : candidatePorts) {
                java.util.LinkedHashSet<String> origins = new java.util.LinkedHashSet<>();
                for (String ip : allIps) {
                    if (port == 80) {
                        origins.add("http://" + ip);
                        origins.add("http://" + ip + ":80");
                    } else {
                        origins.add("http://" + ip + ":" + port);
                    }
                }
                Routes.Config routes = new Routes.Config(origins, peer -> true,
                    account, V1LanConfig.MAX_UPLOAD_BYTES, 1, 60L*60*1000, "*");
                try {
                    bound = new LanHttpServer(new Routes(ports, routes, sessionFile), address, port, 4,
                        10_000, 300_000, javax.net.ServerSocketFactory.getDefault());
                    boundPort = port;
                    break;
                } catch (IOException | SecurityException e) {
                    if (e instanceof IOException) lastIo = (IOException) e;
                    android.util.Log.w("V1HttpHost", "Port " + port + " unavailable (" + e.getMessage() + "), trying fallback");
                }
            }
            if (bound == null) {
                throw lastIo != null ? lastIo : new IOException("No management HTTP port available");
            }
            String primaryOrigin = boundPort == 80
                ? ("http://" + allIps.get(0))
                : ("http://" + allIps.get(0) + ":" + boundPort);
            synchronized(serverLock) {
                if(closed || version!=refreshVersion.get()) { bound.close(); return; }
                server = bound;
                activeBinding = bindingKey;
            }
            status("Web control: " + primaryOrigin);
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
            V1PlaybackPorts created=new V1PlaybackPorts(context,store,playback,preview,imageValidator,displayGate);
            if(scalableLutObserver!=null) created.setScalableLutListener(scalableLutObserver);
            if(projectionMaskObserver!=null) created.setProjectionMaskListener(projectionMaskObserver);
            if(sourcePreSlicedObserver!=null) created.setSourcePreSlicedListener(sourcePreSlicedObserver);
            if(glFpsSupplier!=null) created.setGlFpsSupplier(glFpsSupplier);
            if(projectionObserver!=null) created.setProjectionListener(projectionObserver);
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
            case "/assets/media-slicer.js": file="media-slicer.js"; mime="text/javascript; charset=UTF-8"; break;
            case "/assets/control.css": file="control.css"; mime="text/css; charset=UTF-8"; break;
            default: return null;
        }
        try(InputStream in=context.getAssets().open(file); ByteArrayOutputStream out=new ByteArrayOutputStream()) {
            byte[] buffer=new byte[8192];
            for(int n; (n=in.read(buffer))!=-1;) {
                if(out.size()+n>524_288) return null;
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






