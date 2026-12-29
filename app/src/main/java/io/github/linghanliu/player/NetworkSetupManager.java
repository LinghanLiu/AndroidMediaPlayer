package io.github.linghanliu.player;

import android.content.Context;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiNetworkSuggestion;
import android.os.Build;
import android.util.Log;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Privileged network inspection and Wi-Fi provisioning helper for the TV remote OSD.
 * Uses Android WifiManager for scanning and privileged `cmd wifi connect-network` (with
 * WifiNetworkSuggestion fallback) so users can configure Wi-Fi directly from the remote OSD.
 */
final class NetworkSetupManager {
    private static final String TAG = "AmpNetSetup";

    static final class WifiEntry {
        final String ssid;
        final int rssi;
        final String security; // "WPA", "OPEN"
        final boolean connected;

        WifiEntry(String ssid, int rssi, String security, boolean connected) {
            this.ssid = ssid;
            this.rssi = rssi;
            this.security = security;
            this.connected = connected;
        }

        int signalBars() {
            return WifiManager.calculateSignalLevel(rssi, 5);
        }
    }

    static final class NetSummary {
        final String ethIp;
        final String wifiIp;
        final String wifiSsid;
        final boolean wifiEnabled;

        NetSummary(String ethIp, String wifiIp, String wifiSsid, boolean wifiEnabled) {
            this.ethIp = ethIp;
            this.wifiIp = wifiIp;
            this.wifiSsid = wifiSsid;
            this.wifiEnabled = wifiEnabled;
        }
    }

    static NetSummary currentSummary(Context context) {
        String ethIp = interfaceIpv4("eth");
        String wifiIp = interfaceIpv4("wlan");
        String ssid = "";
        boolean wifiEnabled = false;
        try {
            WifiManager wm = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                wifiEnabled = wm.isWifiEnabled();
                WifiInfo info = wm.getConnectionInfo();
                if (info != null && info.getSSID() != null) {
                    String raw = info.getSSID();
                    if (raw.startsWith("\"") && raw.endsWith("\"") && raw.length() >= 2) {
                        raw = raw.substring(1, raw.length() - 1);
                    }
                    if (!"<unknown ssid>".equalsIgnoreCase(raw)) ssid = raw;
                }
            }
        } catch (RuntimeException ignored) { }
        return new NetSummary(ethIp, wifiIp, ssid, wifiEnabled);
    }

    static List<WifiEntry> scanWifi(Context context, boolean triggerNewScan) {
        List<WifiEntry> out = new ArrayList<>();
        try {
            WifiManager wm = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm == null) return out;
            if (!wm.isWifiEnabled()) {
                boolean enabledNative = false;
                try { enabledNative = wm.setWifiEnabled(true); } catch (RuntimeException ignored) { }
                if (!enabledNative) runShell("cmd wifi set-wifi-enabled enabled");
            }
            if (triggerNewScan) {
                try { wm.startScan(); } catch (RuntimeException ignored) { }
            }
            String currentSsid = currentSummary(context).wifiSsid;
            List<ScanResult> results = wm.getScanResults();
            if (results == null) return out;
            Map<String, ScanResult> bestBySsid = new LinkedHashMap<>();
            for (ScanResult sr : results) {
                if (sr == null || sr.SSID == null) continue;
                String s = sr.SSID.trim();
                if (s.isEmpty()) continue;
                ScanResult prev = bestBySsid.get(s);
                if (prev == null || sr.level > prev.level) {
                    bestBySsid.put(s, sr);
                }
            }
            for (Map.Entry<String, ScanResult> e : bestBySsid.entrySet()) {
                String s = e.getKey();
                ScanResult sr = e.getValue();
                String caps = sr.capabilities == null ? "" : sr.capabilities.toUpperCase(Locale.ROOT);
                String sec = (caps.contains("WPA") || caps.contains("WEP") || caps.contains("SAE")) ? "WPA" : "OPEN";
                boolean conn = !currentSsid.isEmpty() && currentSsid.equals(s);
                out.add(new WifiEntry(s, sr.level, sec, conn));
            }
            out.sort(Comparator.comparing((WifiEntry w) -> !w.connected).thenComparingInt(w -> -w.rssi));
        } catch (RuntimeException e) {
            Log.w(TAG, "Wi-Fi scan error: " + e.getMessage());
        }
        return out;
    }

    /**
     * Connects to a Wi-Fi network from a background thread. Returns a human-readable status message.
     */
    static String connectWifi(Context context, String ssid, String security, String password) {
        if (ssid == null || ssid.trim().isEmpty()) return "Wi-Fi 名称不能为空";
        String cleanSsid = ssid.trim();
        boolean isOpen = "OPEN".equalsIgnoreCase(security) || password == null || password.isEmpty();

        // 1. Primary path on privileged RK3528 Android 13 box: `cmd wifi connect-network` persists & connects immediately.
        String cmd;
        if (isOpen) {
            cmd = "cmd wifi set-wifi-enabled enabled; cmd wifi connect-network " + shQuote(cleanSsid) + " open";
        } else {
            cmd = "cmd wifi set-wifi-enabled enabled; cmd wifi connect-network " + shQuote(cleanSsid)
                    + " wpa2 " + shQuote(password);
        }
        String res = runShell(cmd);
        Log.i(TAG, "connectWifi cmd result for " + cleanSsid + ": " + res);

        // Wait up to 8 seconds for IP assignment on wlan0.
        for (int i = 0; i < 16; i++) {
            try { Thread.sleep(500L); } catch (InterruptedException e) { break; }
            NetSummary sum = currentSummary(context);
            if (cleanSsid.equals(sum.wifiSsid) && !sum.wifiIp.isEmpty()) {
                return "已连接 " + cleanSsid + " (" + sum.wifiIp + ")";
            }
        }

        // 2. Fallback for standard Android 10+ devices without root shell: WifiNetworkSuggestion.
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                WifiManager wm = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    WifiNetworkSuggestion.Builder b = new WifiNetworkSuggestion.Builder().setSsid(cleanSsid);
                    if (!isOpen) b.setWpa2Passphrase(password);
                    wm.addNetworkSuggestions(Collections.singletonList(b.build()));
                }
            } catch (RuntimeException ignored) { }
        }

        NetSummary after = currentSummary(context);
        if (cleanSsid.equals(after.wifiSsid)) {
            return "已连接 " + cleanSsid + (after.wifiIp.isEmpty() ? "（正在获取 IP…）" : " (" + after.wifiIp + ")");
        }
        return "已发送连接请求到 " + cleanSsid + "，请稍候查看 IP（若密码错误请重试）";
    }

    private static String interfaceIpv4(String prefix) {
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp() || nif.isLoopback()) continue;
                String name = nif.getName() == null ? "" : nif.getName().toLowerCase(Locale.ROOT);
                if (!name.startsWith(prefix)) continue;
                for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        String ip = addr.getHostAddress();
                        if (ip != null && !ip.startsWith("169.254.")) return ip;
                    }
                }
            }
        } catch (Exception ignored) { }
        return "";
    }

    private static String shQuote(String s) {
        return "'" + s.replace("'", "'\"'\"'") + "'";
    }

    /**
     * Ensures directly-connected IPv4 subnets on eth0 and wlan0 are always routed via their own
     * interface routing table (pref 15000/15001), even when Android netd selects the other NIC as
     * default. Prevents outbound NDI, cluster sync, and DLNA traffic over wired Ethernet from being
     * misrouted through wlan0's gateway.
     */
    static void ensureDualNicLocalRoutesAsync() {
        new Thread(() -> {
            String[][] ifaces = { { "eth0", "15000" }, { "wlan0", "15001" } };
            String existingRules = runShell("ip rule show");
            for (String[] pair : ifaces) {
                String iface = pair[0];
                String pref = pair[1];
                String routes = runShell("ip -4 route show table " + iface);
                for (String line : routes.split("\\r?\\n")) {
                    if (!line.contains("scope link")) continue;
                    String[] parts = line.trim().split("\\s+");
                    if (parts.length < 1 || !parts[0].contains("/")) continue;
                    String cidr = parts[0];
                    if (!existingRules.contains("to " + cidr + " lookup " + iface)) {
                        String res = runShell("ip rule add to " + cidr + " lookup " + iface + " pref " + pref);
                        Log.i(TAG, "Added dual-NIC local route: to " + cidr + " lookup " + iface + " pref " + pref
                                + (res.isEmpty() ? "" : " (" + res + ")"));
                    }
                }
            }
        }, "AMP-dual-nic-route").start();
    }

    private static String runShell(String cmd) {
        try {
            Process p = new ProcessBuilder("su", "0", "sh", "-c", cmd).redirectErrorStream(true).start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(line);
                }
            }
            p.waitFor();
            return sb.toString().trim();
        } catch (Exception e) {
            return "err:" + e.getMessage();
        }
    }
}
