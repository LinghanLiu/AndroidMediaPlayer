package io.github.linghanliu.player;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.util.Log;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * UDP LAN broadcast discovery for 智播系统 devices.
 * Periodically broadcasts device presence across all active IPv4 interfaces and responds to probes
 * so both the TV OSD and the Web Console can discover every online box on the LAN.
 */
final class LanDiscoveryManager implements AutoCloseable {
    private static final String TAG = "AmpDiscover";
    static final int DISCOVERY_PORT = 48901;
    private static final String MAGIC = "ZHIBO_DISCOVER_V1";
    private static final long BEACON_INTERVAL_MS = 4000L;
    private static final long PEER_TIMEOUT_MS = 16000L;

    interface Host {
        String deviceName();
        String playbackPhase();
        int webPort();
        MultiBoxSync.Status syncStatus();
    }

    static final class Peer {
        final String deviceId;
        final String name;
        final String primaryIp;
        final List<String> ips;
        final int webPort;
        final String phase;
        final String syncRole;
        final int syncGroup;
        final boolean self;
        final long lastSeenMs;

        Peer(String deviceId, String name, String primaryIp, List<String> ips, int webPort,
             String phase, String syncRole, int syncGroup, boolean self, long lastSeenMs) {
            this.deviceId = deviceId;
            this.name = name;
            this.primaryIp = primaryIp;
            this.ips = ips;
            this.webPort = webPort;
            this.phase = phase;
            this.syncRole = syncRole;
            this.syncGroup = syncGroup;
            this.self = self;
            this.lastSeenMs = lastSeenMs;
        }

        String webUrl() {
            if (primaryIp == null || primaryIp.isEmpty()) return "";
            return webPort == 80 ? ("http://" + primaryIp + "/") : ("http://" + primaryIp + ":" + webPort + "/");
        }
    }

    private final Context appContext;
    private final Host host;
    private final String deviceId;
    private final ConcurrentHashMap<String, Peer> peers = new ConcurrentHashMap<>();
    private DatagramSocket socket;
    private Thread recvThread;
    private ScheduledExecutorService scheduler;
    private volatile boolean running;

    LanDiscoveryManager(Context context, Host host) {
        this.appContext = context.getApplicationContext();
        this.host = host;
        String seed = context.getPackageName() + "-" + android.os.Build.SERIAL + "-" + android.os.Build.MODEL;
        this.deviceId = UUID.nameUUIDFromBytes(seed.getBytes(StandardCharsets.UTF_8)).toString();
    }

    synchronized void start() {
        if (running) return;
        running = true;
        try {
            DatagramSocket sock = new DatagramSocket(null);
            sock.setReuseAddress(true);
            sock.setBroadcast(true);
            sock.bind(new InetSocketAddress(DISCOVERY_PORT));
            this.socket = sock;

            recvThread = new Thread(this::receiveLoop, "AMP-lan-discover-rx");
            recvThread.setDaemon(true);
            recvThread.start();

            scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "AMP-lan-discover-tx");
                t.setDaemon(true);
                return t;
            });
            scheduler.scheduleWithFixedDelay(this::broadcastBeacon, 300L, BEACON_INTERVAL_MS, TimeUnit.MILLISECONDS);
            scheduler.execute(this::sendProbe);
            Log.i(TAG, "LAN discovery started on UDP " + DISCOVERY_PORT + " id=" + deviceId);
        } catch (IOException e) {
            Log.w(TAG, "Failed to start LAN discovery: " + e.getMessage());
            running = false;
        }
    }

    void probeNow() {
        ScheduledExecutorService s = scheduler;
        if (running && s != null && !s.isShutdown()) {
            try {
                s.execute(() -> {
                    sendProbe();
                    broadcastBeacon();
                });
            } catch (RuntimeException ignored) { }
        }
    }

    List<Peer> listDevices() {
        long now = System.currentTimeMillis();
        List<Peer> out = new ArrayList<>();
        out.add(buildSelfPeer(now));
        for (Map.Entry<String, Peer> e : peers.entrySet()) {
            Peer p = e.getValue();
            if (now - p.lastSeenMs > PEER_TIMEOUT_MS) {
                peers.remove(e.getKey(), p);
                continue;
            }
            out.add(p);
        }
        out.sort(Comparator.comparing((Peer p) -> !p.self).thenComparing(p -> p.name == null ? "" : p.name));
        return out;
    }

    JsonObject devicesJson() {
        List<Peer> list = listDevices();
        JsonObject root = new JsonObject();
        root.addProperty("port", DISCOVERY_PORT);
        root.addProperty("selfId", deviceId);
        JsonArray arr = new JsonArray();
        for (Peer p : list) {
            JsonObject o = new JsonObject();
            o.addProperty("deviceId", p.deviceId);
            o.addProperty("name", p.name);
            o.addProperty("ip", p.primaryIp);
            JsonArray ipArr = new JsonArray();
            for (String ip : p.ips) ipArr.add(ip);
            o.add("ips", ipArr);
            o.addProperty("webPort", p.webPort);
            o.addProperty("url", p.webUrl());
            o.addProperty("phase", p.phase);
            o.addProperty("syncRole", p.syncRole);
            o.addProperty("syncGroup", p.syncGroup);
            o.addProperty("self", p.self);
            arr.add(o);
        }
        root.add("devices", arr);
        return root;
    }

    private Peer buildSelfPeer(long now) {
        List<String> ips = collectLocalIpv4s();
        String primary = ips.isEmpty() ? "" : ips.get(0);
        String name = safeName(host.deviceName());
        String phase = host.playbackPhase() != null ? host.playbackPhase() : "STOPPED";
        int port = host.webPort() > 0 ? host.webPort() : V1LanConfig.PORT;
        MultiBoxSync.Status sync = host.syncStatus();
        String role = sync != null && sync.role != null ? sync.role : "standalone";
        int group = sync != null ? sync.groupId : 1;
        return new Peer(deviceId, name, primary, ips, port, phase, role, group, true, now);
    }

    private void receiveLoop() {
        byte[] buf = new byte[2048];
        while (running) {
            try {
                DatagramSocket s = socket;
                if (s == null || s.isClosed()) break;
                DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                s.receive(pkt);
                String raw = new String(pkt.getData(), pkt.getOffset(), pkt.getLength(), StandardCharsets.UTF_8).trim();
                if (!raw.startsWith("{")) continue;
                JsonObject obj = JsonParser.parseString(raw).getAsJsonObject();
                if (!obj.has("magic") || !MAGIC.equals(obj.get("magic").getAsString())) continue;

                String fromId = obj.has("deviceId") ? obj.get("deviceId").getAsString() : "";
                if (deviceId.equals(fromId)) continue;

                String type = obj.has("type") ? obj.get("type").getAsString() : "beacon";
                if ("probe".equals(type)) {
                    sendBeaconTo(pkt.getAddress(), pkt.getPort());
                    continue;
                }
                if (!"beacon".equals(type) || fromId.isEmpty()) continue;

                String senderIp = pkt.getAddress() != null ? pkt.getAddress().getHostAddress() : "";
                String name = obj.has("name") ? safeName(obj.get("name").getAsString()) : "智播系统";
                int webPort = obj.has("webPort") ? obj.get("webPort").getAsInt() : 80;
                String phase = obj.has("phase") ? obj.get("phase").getAsString() : "STOPPED";
                String syncRole = obj.has("syncRole") ? obj.get("syncRole").getAsString() : "standalone";
                int syncGroup = obj.has("syncGroup") ? obj.get("syncGroup").getAsInt() : 1;
                List<String> ips = new ArrayList<>();
                if (senderIp != null && !senderIp.isEmpty()) ips.add(senderIp);
                if (obj.has("ips") && obj.get("ips").isJsonArray()) {
                    for (JsonElement el : obj.getAsJsonArray("ips")) {
                        String ip = el.getAsString();
                        if (!ip.isEmpty() && !ips.contains(ip)) ips.add(ip);
                    }
                }
                String primary = ips.isEmpty() ? senderIp : ips.get(0);
                peers.put(fromId, new Peer(fromId, name, primary, ips, webPort, phase, syncRole, syncGroup, false, System.currentTimeMillis()));
            } catch (IOException e) {
                if (!running) break;
            } catch (RuntimeException ignored) { }
        }
    }

    private void broadcastBeacon() {
        byte[] payload = buildPacket("beacon").getBytes(StandardCharsets.UTF_8);
        broadcastBytes(payload);
    }

    private void sendProbe() {
        byte[] payload = buildPacket("probe").getBytes(StandardCharsets.UTF_8);
        broadcastBytes(payload);
    }

    private void sendBeaconTo(InetAddress addr, int port) {
        if (!running || addr == null) return;
        byte[] payload = buildPacket("beacon").getBytes(StandardCharsets.UTF_8);
        Network matched = findNetworkForAddress(addr);
        if (matched != null) {
            try (DatagramSocket tx = new DatagramSocket()) {
                matched.bindSocket(tx);
                tx.send(new DatagramPacket(payload, payload.length, addr, port));
                return;
            } catch (IOException ignored) { }
        }
        DatagramSocket s = socket;
        if (s == null || s.isClosed()) return;
        try {
            s.send(new DatagramPacket(payload, payload.length, addr, port));
        } catch (IOException ignored) { }
    }

    private void broadcastBytes(byte[] payload) {
        if (!running) return;
        boolean sentViaNetwork = false;
        try {
            ConnectivityManager cm = (ConnectivityManager) appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                for (Network net : cm.getAllNetworks()) {
                    LinkProperties lp = cm.getLinkProperties(net);
                    if (lp == null) continue;
                    List<InetAddress> targets = broadcastTargetsFor(lp);
                    if (targets.isEmpty()) continue;
                    try (DatagramSocket tx = new DatagramSocket()) {
                        tx.setBroadcast(true);
                        net.bindSocket(tx);
                        for (InetAddress target : targets) {
                            try {
                                tx.send(new DatagramPacket(payload, payload.length, target, DISCOVERY_PORT));
                                sentViaNetwork = true;
                            } catch (IOException ignored) { }
                        }
                    } catch (IOException ignored) { }
                }
            }
        } catch (RuntimeException ignored) { }
        if (sentViaNetwork) return;

        DatagramSocket s = socket;
        if (s == null || s.isClosed()) return;
        try {
            s.send(new DatagramPacket(payload, payload.length, InetAddress.getByName("255.255.255.255"), DISCOVERY_PORT));
        } catch (IOException ignored) { }
    }

    private Network findNetworkForAddress(InetAddress target) {
        if (!(target instanceof Inet4Address)) return null;
        byte[] tgt = target.getAddress();
        try {
            ConnectivityManager cm = (ConnectivityManager) appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return null;
            for (Network net : cm.getAllNetworks()) {
                LinkProperties lp = cm.getLinkProperties(net);
                if (lp == null) continue;
                for (LinkAddress la : lp.getLinkAddresses()) {
                    InetAddress a = la.getAddress();
                    if (!(a instanceof Inet4Address)) continue;
                    int prefix = la.getPrefixLength();
                    if (prefix <= 0 || prefix > 32) continue;
                    int mask = (int) (0xFFFFFFFFL << (32 - prefix));
                    if ((ipv4Int(a.getAddress()) & mask) == (ipv4Int(tgt) & mask)) return net;
                }
            }
        } catch (RuntimeException ignored) { }
        return null;
    }

    private static List<InetAddress> broadcastTargetsFor(LinkProperties lp) {
        List<InetAddress> out = new ArrayList<>();
        for (LinkAddress la : lp.getLinkAddresses()) {
            InetAddress a = la.getAddress();
            if (!(a instanceof Inet4Address) || a.isLoopbackAddress()) continue;
            int prefix = la.getPrefixLength();
            if (prefix <= 0 || prefix > 32) continue;
            int mask = (int) (0xFFFFFFFFL << (32 - prefix));
            int bcast = ipv4Int(a.getAddress()) | ~mask;
            byte[] b = new byte[]{
                (byte) ((bcast >>> 24) & 0xFF),
                (byte) ((bcast >>> 16) & 0xFF),
                (byte) ((bcast >>> 8) & 0xFF),
                (byte) (bcast & 0xFF)
            };
            try { out.add(InetAddress.getByAddress(b)); } catch (IOException ignored) { }
        }
        return out;
    }

    private static int ipv4Int(byte[] b) {
        return ((b[0] & 0xFF) << 24) | ((b[1] & 0xFF) << 16) | ((b[2] & 0xFF) << 8) | (b[3] & 0xFF);
    }

    private String buildPacket(String type) {
        Peer self = buildSelfPeer(System.currentTimeMillis());
        JsonObject o = new JsonObject();
        o.addProperty("magic", MAGIC);
        o.addProperty("type", type);
        o.addProperty("deviceId", self.deviceId);
        o.addProperty("name", self.name);
        o.addProperty("webPort", self.webPort);
        JsonArray ips = new JsonArray();
        for (String ip : self.ips) ips.add(ip);
        o.add("ips", ips);
        o.addProperty("phase", self.phase);
        o.addProperty("syncRole", self.syncRole);
        o.addProperty("syncGroup", self.syncGroup);
        return o.toString();
    }

    private static List<String> collectLocalIpv4s() {
        List<String> eth = new ArrayList<>();
        List<String> wifi = new ArrayList<>();
        List<String> other = new ArrayList<>();
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp() || nif.isLoopback()) continue;
                String name = nif.getName() == null ? "" : nif.getName().toLowerCase(java.util.Locale.ROOT);
                for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                    if (!(addr instanceof Inet4Address) || addr.isLoopbackAddress()) continue;
                    String ip = addr.getHostAddress();
                    if (ip == null || ip.isEmpty() || ip.startsWith("169.254.")) continue;
                    if (name.startsWith("eth")) eth.add(ip);
                    else if (name.startsWith("wlan")) wifi.add(ip);
                    else other.add(ip);
                }
            }
        } catch (Exception ignored) { }
        List<String> out = new ArrayList<>(eth.size() + wifi.size() + other.size());
        out.addAll(eth);
        out.addAll(wifi);
        out.addAll(other);
        return out;
    }

    private static String safeName(String n) {
        return (n == null || n.trim().isEmpty()) ? "智播系统" : n.trim();
    }

    @Override public synchronized void close() {
        running = false;
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
        if (socket != null) {
            try { socket.close(); } catch (RuntimeException ignored) { }
            socket = null;
        }
    }
}
