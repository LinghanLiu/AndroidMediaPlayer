package io.github.linghanliu.player;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.MacAddress;
import android.net.NetworkInfo;
import android.net.wifi.p2p.WifiP2pConfig;
import android.net.wifi.p2p.WifiP2pDevice;
import android.net.wifi.p2p.WifiP2pDeviceList;
import android.net.wifi.p2p.WifiP2pGroup;
import android.net.wifi.p2p.WifiP2pInfo;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.Build;
import android.os.Looper;
import android.util.Log;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Built-in Android Miracast (Wi-Fi Display) Sink inside 智播系统.
 * Advertises WFD Primary Sink over Wi-Fi P2P, auto-accepts incoming P2P invitations without a TV remote,
 * runs WFD RTSP M1-M7 via MiracastRtspSink, and plays the live MPEG-TS stream directly on 智播系统's SurfaceView.
 */
final class MiracastSinkManager implements AutoCloseable {
    private static final String TAG = "AmpMiracast";

    interface Host {
        void onMiracastMirrorStart(String label);
        void onMiracastVideoSize(int width, int height);
        android.view.Surface acquireMirrorSurface();
        void onMiracastStopped();
    }

    private final Context context;
    private final Host host;
    private WifiP2pManager p2pManager;
    private WifiP2pManager.Channel channel;
    private BroadcastReceiver receiver;
    private ScheduledExecutorService scheduler;
    private MiracastRtspSink rtspSink;
    private volatile boolean started;
    private volatile boolean mirroring;
    private volatile boolean negotiating;
    private volatile boolean externalCastPaused;
    private volatile long negotiationSeq;
    private volatile String deviceName = "智播系统";
    private volatile int peerControlPort = 7236;
    private final File wfdWantFile;
    private final File wfdPeerIpFile;
    private final Set<String> registeredApprovers = Collections.synchronizedSet(new HashSet<>());

    MiracastSinkManager(Context context, Host host) {
        this.context = context.getApplicationContext();
        this.host = host;
        this.wfdWantFile = new File(this.context.getFilesDir(), "wfd_want");
        this.wfdPeerIpFile = new File(this.context.getFilesDir(), "wfd_peer_ip");
    }

    boolean isAvailable() {
        return context.getPackageManager().hasSystemFeature("android.hardware.wifi.direct");
    }

    boolean isStarted() { return started; }
    boolean isMirroring() { return mirroring; }

    synchronized boolean start(String name) {
        if (!isAvailable()) return false;
        if (name != null && !name.trim().isEmpty()) deviceName = name.trim();
        if (started) return true;

        try {
            p2pManager = (WifiP2pManager) context.getSystemService(Context.WIFI_P2P_SERVICE);
            if (p2pManager == null) return false;
            channel = p2pManager.initialize(context, Looper.getMainLooper(), () -> Log.w(TAG, "P2P channel disconnected"));
            if (channel == null) return false;

            // Request root watchdog service (/product/bin/zhibo_watchdog.sh) to maintain WFD IE on p2p-dev-wlan0.
            // Incoming P2P connections are silently approved via Android 13 WifiP2pManager.addExternalApprover().
            writeWfdWant(true);

            // Register P2P receiver
            IntentFilter filter = new IntentFilter();
            filter.addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION);
            filter.addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION);
            filter.addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION);
            receiver = new BroadcastReceiver() {
                @Override public void onReceive(Context ctx, Intent intent) {
                    handleP2pBroadcast(intent);
                }
            };
            context.registerReceiver(receiver, filter);

            started = true;
            negotiating = false;
            registerExternalApprover(MacAddress.BROADCAST_ADDRESS);

            scheduler = Executors.newSingleThreadScheduledExecutor();
            // Short startup delay avoids racing WifiP2pService DISABLE_P2P during hot APK reinstall
            scheduler.schedule(this::configureWfdAndDiscover, 1500L, TimeUnit.MILLISECONDS);
            // Gentle keep-alive (120s) only when truly idle; never interrupts active negotiation or mirroring
            scheduler.scheduleAtFixedRate(this::refreshDiscoveryIfIdle, 120_000L, 120_000L, TimeUnit.MILLISECONDS);
            Log.i(TAG, "Built-in Miracast Sink started: name=" + deviceName);
            return true;
        } catch (RuntimeException e) {
            Log.w(TAG, "Miracast start failed", e);
            stop();
            return false;
        }
    }

    synchronized boolean disconnectActiveSession() {
        if (!mirroring && rtspSink == null) return false;
        mirroring = false;
        stopRtsp();
        if (p2pManager != null && channel != null) {
            try { p2pManager.removeGroup(channel, null); } catch (RuntimeException ignored) { }
        }
        Log.i(TAG, "Disconnected active Miracast session");
        return true;
    }

    synchronized void stop() {
        started = false;
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
        stopRtsp();
        if (receiver != null) {
            try { context.unregisterReceiver(receiver); } catch (RuntimeException ignored) { }
            receiver = null;
        }
        if (p2pManager != null && channel != null) {
            clearExternalApprovers();
            if (Build.VERSION.SDK_INT >= 33) {
                try { p2pManager.stopListening(channel, null); } catch (RuntimeException ignored) { }
            }
            try { p2pManager.stopPeerDiscovery(channel, null); } catch (RuntimeException ignored) { }
            setNativeWfdInfo(false);
            try { p2pManager.removeGroup(channel, null); } catch (RuntimeException ignored) { }
            channel = null;
        }
        writeWfdWant(false);
        boolean wasMirroring = mirroring;
        mirroring = false;
        if (wasMirroring) host.onMiracastStopped();
        Log.i(TAG, "Built-in Miracast Sink stopped");
    }

    @Override public void close() { stop(); }

    private void writeWfdWant(boolean enable) {
        String safeName = deviceName.replace("'", "").replace("\"", "").replace("\n", "").replace("|", "");
        String content = enable ? ("1|" + safeName + "\n") : "0\n";
        try (FileOutputStream out = new FileOutputStream(wfdWantFile, false)) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
            out.flush();
            wfdWantFile.setReadable(true, false);
        } catch (Exception e) {
            Log.w(TAG, "Failed writing wfd_want: " + e.getMessage());
        }
    }

    private void registerExternalApprover(MacAddress mac) {
        if (Build.VERSION.SDK_INT < 33 || p2pManager == null || channel == null || mac == null) return;
        String key = mac.toString().toLowerCase();
        if (!registeredApprovers.add(key)) return;
        try {
            p2pManager.addExternalApprover(channel, mac, new WifiP2pManager.ExternalApproverRequestListener() {
                @Override public void onAttached(MacAddress deviceAddress) {
                    Log.i(TAG, "ExternalApprover attached for " + deviceAddress);
                }
                @Override public void onDetached(MacAddress deviceAddress, int reason) {
                    registeredApprovers.remove(deviceAddress.toString().toLowerCase());
                    Log.d(TAG, "ExternalApprover detached for " + deviceAddress + " reason=" + reason);
                }
                @Override public void onConnectionRequested(int requestType, WifiP2pConfig config, WifiP2pDevice device) {
                    if (!started || p2pManager == null || channel == null || device == null || device.deviceAddress == null) return;
                    try {
                        MacAddress peerMac = MacAddress.fromString(device.deviceAddress);
                        negotiating = true;
                        final long seq = ++negotiationSeq;
                        Log.i(TAG, "Auto-approving Miracast P2P connection via ExternalApprover: name="
                            + device.deviceName + " mac=" + peerMac + " type=" + requestType);
                        p2pManager.setConnectionRequestResult(
                            channel, peerMac, WifiP2pManager.CONNECTION_REQUEST_ACCEPT,
                            new WifiP2pManager.ActionListener() {
                                @Override public void onSuccess() {
                                    Log.i(TAG, "ExternalApprover ACCEPT delivered for " + peerMac);
                                }
                                @Override public void onFailure(int reason) {
                                    Log.w(TAG, "ExternalApprover ACCEPT failed: " + reason);
                                }
                            });
                        ScheduledExecutorService exec = scheduler;
                        if (exec != null && !exec.isShutdown()) {
                            exec.schedule(() -> recoverStuckNegotiation(seq), 20_000L, TimeUnit.MILLISECONDS);
                        }
                    } catch (RuntimeException e) {
                        Log.w(TAG, "ExternalApprover accept error: " + e.getMessage());
                    }
                }
                @Override public void onPinGenerated(MacAddress deviceAddress, String pin) {
                    Log.i(TAG, "ExternalApprover PIN generated for " + deviceAddress + ": " + pin);
                }
            });
        } catch (SecurityException e) {
            registeredApprovers.remove(key);
            Log.w(TAG, "addExternalApprover requires privileged permission: " + e.getMessage());
        } catch (RuntimeException e) {
            registeredApprovers.remove(key);
            Log.w(TAG, "addExternalApprover failed for " + mac + ": " + e.getMessage());
        }
    }

    private void clearExternalApprovers() {
        if (Build.VERSION.SDK_INT < 33 || p2pManager == null || channel == null) {
            registeredApprovers.clear();
            return;
        }
        String[] copy;
        synchronized (registeredApprovers) {
            copy = registeredApprovers.toArray(new String[0]);
            registeredApprovers.clear();
        }
        for (String addr : copy) {
            try { p2pManager.removeExternalApprover(channel, MacAddress.fromString(addr), null); }
            catch (RuntimeException ignored) { }
        }
    }

    private void setNativeDeviceName(String name) {
        if (p2pManager == null || channel == null || name == null || name.isEmpty()) return;
        try {
            java.lang.reflect.Method m = p2pManager.getClass().getMethod(
                    "setDeviceName", WifiP2pManager.Channel.class, String.class, WifiP2pManager.ActionListener.class);
            m.invoke(p2pManager, channel, name, new WifiP2pManager.ActionListener() {
                @Override public void onSuccess() { Log.i(TAG, "WifiP2pManager.setDeviceName OK: " + name); }
                @Override public void onFailure(int reason) { Log.w(TAG, "WifiP2pManager.setDeviceName failed: " + reason); }
            });
        } catch (Throwable e) {
            Log.w(TAG, "setDeviceName reflection warning: " + e.getMessage());
        }
    }

    private void setNativeWfdInfo(boolean enabled) {
        if (p2pManager == null || channel == null) return;
        try {
            android.net.wifi.p2p.WifiP2pWfdInfo wfd = new android.net.wifi.p2p.WifiP2pWfdInfo();
            wfd.setEnabled(enabled);
            if (enabled) {
                wfd.setDeviceType(android.net.wifi.p2p.WifiP2pWfdInfo.DEVICE_TYPE_PRIMARY_SINK);
                wfd.setSessionAvailable(true);
                wfd.setControlPort(7236);
                wfd.setMaxThroughput(50);
            }
            java.lang.reflect.Method m = p2pManager.getClass().getMethod(
                    "setWfdInfo", WifiP2pManager.Channel.class,
                    android.net.wifi.p2p.WifiP2pWfdInfo.class, WifiP2pManager.ActionListener.class);
            m.invoke(p2pManager, channel, wfd, new WifiP2pManager.ActionListener() {
                @Override public void onSuccess() { Log.i(TAG, "WifiP2pManager.setWfdInfo OK (enabled=" + enabled + ")"); }
                @Override public void onFailure(int reason) { Log.w(TAG, "WifiP2pManager.setWfdInfo failed: " + reason); }
            });
        } catch (Throwable e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            Log.w(TAG, "setWfdInfo error: " + cause.getClass().getSimpleName() + ": " + cause.getMessage());
        }
    }

    void pauseListeningForExternalCast() {
        externalCastPaused = true;
        if (!started || p2pManager == null || channel == null || mirroring || negotiating) return;
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                p2pManager.stopListening(channel, new WifiP2pManager.ActionListener() {
                    @Override public void onSuccess() { Log.i(TAG, "Paused P2P Listen for active DLNA/AirPlay cast"); }
                    @Override public void onFailure(int reason) { Log.d(TAG, "stopListening for external cast: " + reason); }
                });
            } catch (RuntimeException ignored) { }
        }
    }

    void resumeListeningAfterExternalCast() {
        if (!externalCastPaused) return;
        externalCastPaused = false;
        if (started && !mirroring && !negotiating && rtspSink == null) {
            scheduleListenResume(1500L);
        }
    }

    private void configureWfdAndDiscover() {
        if (!started || externalCastPaused || p2pManager == null || channel == null) return;
        writeWfdWant(true);
        setNativeDeviceName(deviceName);
        setNativeWfdInfo(true);
        try {
            WifiP2pManager.ActionListener listener = new WifiP2pManager.ActionListener() {
                @Override public void onSuccess() {
                    Log.i(TAG, "Native P2P Listen active (single control plane)");
                }
                @Override public void onFailure(int reason) {
                    Log.w(TAG, "P2P startListening failed: " + reason);
                }
            };
            if (Build.VERSION.SDK_INT >= 33) {
                p2pManager.startListening(channel, listener);
            } else {
                p2pManager.discoverPeers(channel, listener);
            }
        } catch (SecurityException e) {
            Log.w(TAG, "P2P startListening permission denied: " + e.getMessage());
        }
    }

    private void recoverStuckNegotiation(long seq) {
        if (!started || !negotiating || mirroring || rtspSink != null || negotiationSeq != seq) return;
        Log.w(TAG, "P2P negotiation timed out after 20s; canceling and resuming listen");
        negotiating = false;
        if (p2pManager != null && channel != null) {
            try { p2pManager.cancelConnect(channel, null); } catch (RuntimeException ignored) { }
        }
        scheduleListenResume(1500L);
    }

    private void scheduleListenResume(long delayMs) {
        ScheduledExecutorService exec = scheduler;
        if (exec != null && !exec.isShutdown()) {
            exec.schedule(() -> {
                if (started && !externalCastPaused && !mirroring && !negotiating && rtspSink == null) {
                    configureWfdAndDiscover();
                }
            }, delayMs, TimeUnit.MILLISECONDS);
        } else if (started && !externalCastPaused && !mirroring && !negotiating && rtspSink == null) {
            configureWfdAndDiscover();
        }
    }

    private void refreshDiscoveryIfIdle() {
        if (!started || externalCastPaused || mirroring || negotiating || rtspSink != null) return;
        configureWfdAndDiscover();
    }

    private void handleP2pBroadcast(Intent intent) {
        if (!started || intent == null) return;
        String action = intent.getAction();
        if (WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION.equals(action)) {
            int state = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1);
            if (state == WifiP2pManager.WIFI_P2P_STATE_ENABLED && !externalCastPaused && !mirroring && !negotiating) {
                scheduleListenResume(1000L);
            }
            return;
        }
        if (WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION.equals(action)) {
            try {
                p2pManager.requestPeers(channel, (WifiP2pDeviceList peers) -> {
                    if (peers == null) return;
                    for (WifiP2pDevice d : peers.getDeviceList()) {
                        if (d.deviceAddress != null && !d.deviceAddress.isEmpty()) {
                            try { registerExternalApprover(MacAddress.fromString(d.deviceAddress)); }
                            catch (IllegalArgumentException ignored) { }
                        }
                        try {
                            Object wfdInfo = d.getClass().getMethod("getWfdInfo").invoke(d);
                            if (wfdInfo != null) {
                                int port = (Integer) wfdInfo.getClass().getMethod("getControlPort").invoke(wfdInfo);
                                if (port > 0) peerControlPort = port;
                            }
                        } catch (Exception ignored) { }
                    }
                });
            } catch (SecurityException ignored) { }
        } else if (WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION.equals(action)) {
            NetworkInfo ni = intent.getParcelableExtra(WifiP2pManager.EXTRA_NETWORK_INFO);
            if (ni != null && ni.isConnected()) {
                negotiating = false;
                if (Build.VERSION.SDK_INT >= 33) {
                    try {
                        p2pManager.stopListening(channel, new WifiP2pManager.ActionListener() {
                            @Override public void onSuccess() { Log.i(TAG, "Paused P2P Listen during active Miracast session"); }
                            @Override public void onFailure(int reason) { Log.w(TAG, "stopListening failed: " + reason); }
                        });
                    } catch (RuntimeException ignored) { }
                }
                p2pManager.requestConnectionInfo(channel, (WifiP2pInfo info) -> {
                    if (!started || info == null || !info.groupFormed) return;
                    if (info.isGroupOwner) {
                        try {
                            p2pManager.requestGroupInfo(channel, (WifiP2pGroup group) -> {
                                if (!started || group == null) return;
                                boolean hasClient = group.getClientList() != null && !group.getClientList().isEmpty();
                                Log.i(TAG, "P2P GO group info: iface=" + group.getInterface() + " clients=" + (hasClient ? group.getClientList().size() : 0));
                                if (hasClient) {
                                    for (WifiP2pDevice d : group.getClientList()) {
                                        try {
                                            Object wfdInfo = d.getClass().getMethod("getWfdInfo").invoke(d);
                                            if (wfdInfo != null) {
                                                int port = (Integer) wfdInfo.getClass().getMethod("getControlPort").invoke(wfdInfo);
                                                if (port > 0) peerControlPort = port;
                                            }
                                        } catch (Exception ignored) { }
                                    }
                                    if (rtspSink == null) {
                                        new Thread(() -> onP2pConnected(info), "AMP-wfd-connect").start();
                                    }
                                } else if (rtspSink != null || mirroring) {
                                    boolean was = mirroring;
                                    stopRtsp();
                                    mirroring = false;
                                    if (was) host.onMiracastStopped();
                                }
                            });
                        } catch (SecurityException ignored) { }
                    } else {
                        new Thread(() -> onP2pConnected(info), "AMP-wfd-connect").start();
                    }
                });
            } else {
                negotiating = false;
                boolean was = mirroring;
                stopRtsp();
                mirroring = false;
                if (was) host.onMiracastStopped();
                if (started) scheduleListenResume(1500L);
            }
        }
    }

    private void onP2pConnected(WifiP2pInfo info) {
        String peerIp = null;
        if (!info.isGroupOwner && info.groupOwnerAddress != null) {
            peerIp = info.groupOwnerAddress.getHostAddress();
        } else {
            for (int tries = 0; tries < 15 && started && peerIp == null; tries++) {
                peerIp = findP2pPeerIpFromArp();
                if (peerIp == null) {
                    try { Thread.sleep(300L); } catch (InterruptedException e) { return; }
                }
            }
        }
        if (peerIp == null || peerIp.isEmpty()) {
            Log.w(TAG, "P2P connected but could not resolve phone IP");
            return;
        }
        Log.i(TAG, "P2P connected! Phone IP=" + peerIp + " port=" + peerControlPort);
        startRtsp(peerIp, peerControlPort);
    }

    private synchronized void startRtsp(String ip, int port) {
        stopRtsp();
        if (!started) return;
        MiracastRtspSink sink = new MiracastRtspSink(ip, port, new MiracastRtspSink.Callback() {
            @Override public void onStreamReady() {
                mirroring = true;
                host.onMiracastMirrorStart("Miracast 投屏");
            }
            @Override public void onVideoSize(int width, int height) {
                host.onMiracastVideoSize(width, height);
            }
            @Override public android.view.Surface acquireSurface() {
                return host.acquireMirrorSurface();
            }
            @Override public void onSessionEnded(String reason) {
                Log.i(TAG, "Miracast RTSP session ended: " + reason);
                boolean was = mirroring;
                mirroring = false;
                if (was) host.onMiracastStopped();
                if (started && p2pManager != null && channel != null) {
                    negotiating = false;
                    try { p2pManager.removeGroup(channel, null); } catch (RuntimeException ignored) { }
                    scheduleListenResume(1500L);
                }
            }
        });
        rtspSink = sink;
        sink.start();
    }

    void attachSurface(android.view.Surface surface) {
        MiracastRtspSink sink = rtspSink;
        if (sink != null) sink.attachSurface(surface);
    }

    private synchronized void stopRtsp() {
        if (rtspSink != null) {
            rtspSink.stop();
            rtspSink = null;
        }
    }

    private String findP2pPeerIpFromArp() {
        if (!wfdPeerIpFile.exists()) return null;
        try (FileInputStream in = new FileInputStream(wfdPeerIpFile)) {
            byte[] buf = new byte[128];
            int n = in.read(buf);
            if (n > 0) {
                String ip = new String(buf, 0, n, StandardCharsets.UTF_8).trim();
                if (ip.matches("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}")) return ip;
            }
        } catch (Exception ignored) { }
        return null;
    }
}
