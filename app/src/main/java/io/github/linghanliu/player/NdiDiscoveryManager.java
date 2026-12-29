package io.github.linghanliu.player;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Automatic LAN NDI source discovery via Android NsdManager (_ndi._tcp.) and persistent source bindings.
 */
final class NdiDiscoveryManager implements AutoCloseable {
    private static final String SERVICE_TYPE = "_ndi._tcp.";

    static final class DiscoveredSource {
        final String ndiName;
        final String host;
        final int port;
        final long lastSeenMs;
        DiscoveredSource(String ndiName, String host, int port, long lastSeenMs) {
            this.ndiName = ndiName;
            this.host = host;
            this.port = port;
            this.lastSeenMs = lastSeenMs;
        }
    }

    static final class BoundSource {
        final String id;
        final String name;
        final String ndiName;
        final String host;
        final int port;
        final long createdAtMs;
        BoundSource(String id, String name, String ndiName, String host, int port, long createdAtMs) {
            this.id = id;
            this.name = name;
            this.ndiName = ndiName;
            this.host = host;
            this.port = port;
            this.createdAtMs = createdAtMs;
        }
    }

    private final Context context;
    private final NsdManager nsdManager;
    private final WifiManager.MulticastLock multicastLock;
    private final File bindingsFile;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Gson gson = new Gson();
    private final Object lock = new Object();
    private final Map<String, DiscoveredSource> discovered = new LinkedHashMap<>();
    private final Map<String, BoundSource> bindings = new LinkedHashMap<>();
    private final boolean sdkAvailable;
    private final java.util.concurrent.ExecutorService nativeScanIo = java.util.concurrent.Executors.newSingleThreadExecutor();

    private NsdManager.DiscoveryListener activeListener;
    private volatile boolean scanning;
    private volatile boolean closed;

    NdiDiscoveryManager(Context context) {
        this.context = context.getApplicationContext();
        this.nsdManager = (NsdManager) this.context.getSystemService(Context.NSD_SERVICE);
        WifiManager wm = (WifiManager) this.context.getSystemService(Context.WIFI_SERVICE);
        WifiManager.MulticastLock ml = null;
        if (wm != null) {
            try {
                ml = wm.createMulticastLock("AMP-ndi-mdns");
                ml.setReferenceCounted(false);
            } catch (RuntimeException ignored) { }
        }
        this.multicastLock = ml;
        this.bindingsFile = new File(this.context.getFilesDir(), "amp-ndi-bindings.json");
        this.sdkAvailable = NdiNative.isAvailable();
        loadBindings();
        startDiscovery();
        triggerNativeScan();
    }

    private void triggerNativeScan() {
        if (closed || !sdkAvailable) return;
        try {
            nativeScanIo.execute(() -> {
                if (closed) return;
                String[] found = NdiNative.discoverSources(1200);
                if (found == null) return;
                long now = SystemClock.elapsedRealtime();
                synchronized (lock) {
                    for (String line : found) {
                        if (line == null || line.isEmpty()) continue;
                        int tab = line.indexOf('\t');
                        String name = (tab >= 0 ? line.substring(0, tab) : line).trim();
                        String url = (tab >= 0 ? line.substring(tab + 1) : "").trim();
                        if (name.isEmpty()) continue;
                        String host = url;
                        int port = 0;
                        int colon = url.lastIndexOf(':');
                        if (colon > 0 && colon < url.length() - 1) {
                            host = url.substring(0, colon);
                            try { port = Integer.parseInt(url.substring(colon + 1)); } catch (NumberFormatException ignored) { }
                        }
                        discovered.put(name, new DiscoveredSource(name, host, port, now));
                    }
                }
            });
        } catch (RuntimeException ignored) { }
    }

    void triggerScan() {
        if (closed) return;
        triggerNativeScan();
        main.post(() -> {
            if (closed) return;
            stopDiscovery();
            main.postDelayed(this::startDiscovery, 200L);
        });
    }

    private void startDiscovery() {
        if (closed || nsdManager == null) return;
        synchronized (lock) {
            if (activeListener != null) return;
            if (multicastLock != null && !multicastLock.isHeld()) {
                try { multicastLock.acquire(); } catch (RuntimeException ignored) { }
            }
            NsdManager.DiscoveryListener listener = new NsdManager.DiscoveryListener() {
                @Override public void onStartDiscoveryFailed(String serviceType, int errorCode) {
                    android.util.Log.w("NdiDiscovery", "Start discovery failed: " + errorCode);
                    synchronized (lock) {
                        if (activeListener == this) activeListener = null;
                        scanning = false;
                    }
                }
                @Override public void onStopDiscoveryFailed(String serviceType, int errorCode) {
                    synchronized (lock) {
                        if (activeListener == this) activeListener = null;
                        scanning = false;
                    }
                }
                @Override public void onDiscoveryStarted(String serviceType) {
                    scanning = true;
                }
                @Override public void onDiscoveryStopped(String serviceType) {
                    scanning = false;
                }
                @Override public void onServiceFound(NsdServiceInfo serviceInfo) {
                    if (closed || serviceInfo == null) return;
                    resolveService(serviceInfo);
                }
                @Override public void onServiceLost(NsdServiceInfo serviceInfo) {
                    if (serviceInfo == null || serviceInfo.getServiceName() == null) return;
                    String name = serviceInfo.getServiceName().trim();
                    synchronized (lock) {
                        discovered.remove(name);
                    }
                }
            };
            try {
                activeListener = listener;
                nsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener);
            } catch (RuntimeException e) {
                android.util.Log.w("NdiDiscovery", "Could not start NDI discovery", e);
                activeListener = null;
                scanning = false;
            }
        }
    }

    private void resolveService(NsdServiceInfo info) {
        if (closed || nsdManager == null) return;
        try {
            nsdManager.resolveService(info, new NsdManager.ResolveListener() {
                @Override public void onResolveFailed(NsdServiceInfo serviceInfo, int errorCode) {
                    // Fallback: keep name even if host resolution raced with another resolve call
                    if (serviceInfo != null && serviceInfo.getServiceName() != null) {
                        String n = serviceInfo.getServiceName().trim();
                        if (!n.isEmpty()) {
                            synchronized (lock) {
                                if (!discovered.containsKey(n)) {
                                    discovered.put(n, new DiscoveredSource(n, "", serviceInfo.getPort(), SystemClock.elapsedRealtime()));
                                }
                            }
                        }
                    }
                }
                @Override public void onServiceResolved(NsdServiceInfo resolved) {
                    if (resolved == null || resolved.getServiceName() == null) return;
                    String name = resolved.getServiceName().trim();
                    if (name.isEmpty()) return;
                    InetAddress addr = resolved.getHost();
                    String ip = "";
                    if (addr != null) {
                        ip = addr instanceof Inet4Address ? addr.getHostAddress() : addr.getHostAddress();
                    }
                    int port = resolved.getPort();
                    synchronized (lock) {
                        discovered.put(name, new DiscoveredSource(name, ip == null ? "" : ip, port, SystemClock.elapsedRealtime()));
                    }
                }
            });
        } catch (RuntimeException ignored) { }
    }

    private void stopDiscovery() {
        NsdManager.DiscoveryListener l;
        synchronized (lock) {
            l = activeListener;
            activeListener = null;
            scanning = false;
        }
        if (l != null && nsdManager != null) {
            try { nsdManager.stopServiceDiscovery(l); } catch (RuntimeException ignored) { }
        }
    }

    JsonObject statusJson() {
        synchronized (lock) {
            JsonObject out = new JsonObject();
            out.addProperty("sdkAvailable", sdkAvailable);
            out.addProperty("scanning", scanning);

            JsonArray discArr = new JsonArray();
            for (DiscoveredSource s : discovered.values()) {
                JsonObject o = new JsonObject();
                o.addProperty("ndiName", s.ndiName);
                o.addProperty("host", s.host);
                o.addProperty("port", s.port);
                o.addProperty("online", true);
                discArr.add(o);
            }
            out.add("discovered", discArr);

            JsonArray bindArr = new JsonArray();
            for (BoundSource b : bindings.values()) {
                DiscoveredSource live = discovered.get(b.ndiName);
                JsonObject o = new JsonObject();
                o.addProperty("id", b.id);
                o.addProperty("name", b.name);
                o.addProperty("ndiName", b.ndiName);
                o.addProperty("host", live != null && !live.host.isEmpty() ? live.host : b.host);
                o.addProperty("port", live != null && live.port > 0 ? live.port : b.port);
                o.addProperty("online", live != null);
                o.addProperty("createdAtMs", b.createdAtMs);
                bindArr.add(o);
            }
            out.add("bindings", bindArr);
            return out;
        }
    }

    JsonObject addBinding(String ndiName, String alias, String host, int port) throws IOException {
        if (ndiName == null || ndiName.trim().isEmpty()) {
            throw new IllegalArgumentException("NDI source name is required");
        }
        String cleanNdi = ndiName.trim();
        String cleanAlias = (alias == null || alias.trim().isEmpty()) ? cleanNdi : alias.trim();
        String cleanHost = host == null ? "" : host.trim();
        int cleanPort = Math.max(0, Math.min(65535, port));
        synchronized (lock) {
            // Avoid duplicate binding for same ndiName; update in-place if already bound
            for (BoundSource existing : bindings.values()) {
                if (existing.ndiName.equals(cleanNdi)) {
                    BoundSource updated = new BoundSource(existing.id, cleanAlias, cleanNdi,
                            cleanHost.isEmpty() ? existing.host : cleanHost,
                            cleanPort > 0 ? cleanPort : existing.port,
                            existing.createdAtMs);
                    bindings.put(existing.id, updated);
                    saveBindingsLocked();
                    return statusJson();
                }
            }
            DiscoveredSource live = discovered.get(cleanNdi);
            String finalHost = !cleanHost.isEmpty() ? cleanHost : (live != null ? live.host : "");
            int finalPort = cleanPort > 0 ? cleanPort : (live != null ? live.port : 5961);
            String id = UUID.randomUUID().toString();
            bindings.put(id, new BoundSource(id, cleanAlias, cleanNdi, finalHost, finalPort, System.currentTimeMillis()));
            saveBindingsLocked();
            return statusJson();
        }
    }

    JsonObject removeBinding(String id) throws IOException {
        synchronized (lock) {
            if (bindings.remove(id) != null) {
                saveBindingsLocked();
            }
            return statusJson();
        }
    }

    private void loadBindings() {
        try {
            if (!bindingsFile.isFile()) return;
            String raw = new String(Files.readAllBytes(bindingsFile.toPath()), StandardCharsets.UTF_8);
            JsonArray arr = JsonParser.parseString(raw).getAsJsonArray();
            synchronized (lock) {
                bindings.clear();
                for (JsonElement el : arr) {
                    if (!el.isJsonObject()) continue;
                    JsonObject o = el.getAsJsonObject();
                    String id = str(o, "id");
                    String ndiName = str(o, "ndiName");
                    if (id.isEmpty() || ndiName.isEmpty()) continue;
                    String name = str(o, "name");
                    if (name.isEmpty()) name = ndiName;
                    String host = str(o, "host");
                    int port = o.has("port") ? o.get("port").getAsInt() : 5961;
                    long created = o.has("createdAtMs") ? o.get("createdAtMs").getAsLong() : 0L;
                    bindings.put(id, new BoundSource(id, name, ndiName, host, port, created));
                }
            }
        } catch (IOException | RuntimeException ignored) { }
    }

    private void saveBindingsLocked() throws IOException {
        JsonArray arr = new JsonArray();
        for (BoundSource b : bindings.values()) {
            JsonObject o = new JsonObject();
            o.addProperty("id", b.id);
            o.addProperty("name", b.name);
            o.addProperty("ndiName", b.ndiName);
            o.addProperty("host", b.host);
            o.addProperty("port", b.port);
            o.addProperty("createdAtMs", b.createdAtMs);
            arr.add(o);
        }
        File tmp = new File(bindingsFile.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(gson.toJson(arr).getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        }
        Files.move(tmp.toPath(), bindingsFile.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    private static String str(JsonObject o, String k) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : "";
    }

    @Override public void close() {
        closed = true;
        stopDiscovery();
        nativeScanIo.shutdownNow();
        if (multicastLock != null && multicastLock.isHeld()) {
            try { multicastLock.release(); } catch (RuntimeException ignored) { }
        }
    }
}
