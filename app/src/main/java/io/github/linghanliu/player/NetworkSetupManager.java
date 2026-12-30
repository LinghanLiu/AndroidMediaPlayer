package io.github.linghanliu.player;

import android.content.Context;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiNetworkSuggestion;
import android.os.Build;
import android.util.Log;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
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
        final int frequency;
        final String security; // "WPA", "OPEN"
        final boolean connected;

        WifiEntry(String ssid, int rssi, int frequency, String security, boolean connected) {
            this.ssid = ssid;
            this.rssi = rssi;
            this.frequency = frequency;
            this.security = security;
            this.connected = connected;
        }

        boolean is5Ghz() {
            return frequency >= 4900;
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
        final boolean ethEnabled;

        NetSummary(String ethIp, String wifiIp, String wifiSsid, boolean wifiEnabled, boolean ethEnabled) {
            this.ethIp = ethIp;
            this.wifiIp = wifiIp;
            this.wifiSsid = wifiSsid;
            this.wifiEnabled = wifiEnabled;
            this.ethEnabled = ethEnabled;
        }
    }

    static NetSummary currentSummary(Context context) {
        String ethIp = interfaceIpv4("eth");
        String wifiIp = interfaceIpv4("wlan");
        boolean ethEnabled = isInterfaceUp("eth");
        String ssid = "";
        boolean wifiEnabled = false;
        try {
            WifiManager wm = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                wifiEnabled = wm.isWifiEnabled();
                if (wifiEnabled) {
                    WifiInfo info = wm.getConnectionInfo();
                    if (info != null && info.getSSID() != null) {
                        String raw = info.getSSID();
                        if (raw.startsWith("\"") && raw.endsWith("\"") && raw.length() >= 2) {
                            raw = raw.substring(1, raw.length() - 1);
                        }
                        if (!"<unknown ssid>".equalsIgnoreCase(raw)) ssid = raw;
                    }
                }
            }
        } catch (RuntimeException ignored) { }
        return new NetSummary(ethIp, wifiIp, ssid, wifiEnabled, ethEnabled);
    }

    static List<WifiEntry> scanWifi(Context context, boolean triggerNewScan) {
        List<WifiEntry> out = new ArrayList<>();
        try {
            WifiManager wm = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm == null || !wm.isWifiEnabled()) return out;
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
                out.add(new WifiEntry(s, sr.level, sr.frequency, sec, conn));
            }
            out.sort(Comparator.comparing((WifiEntry w) -> !w.connected).thenComparingInt(w -> -w.rssi));
        } catch (RuntimeException e) {
            Log.w(TAG, "Wi-Fi scan error: " + e.getMessage());
        }
        return out;
    }

    /**
     * Connects to a Wi-Fi network from a background thread. Returns a human-readable status message.
     * Uses native Android 13 platform-signed WifiManager.connect(WifiConfiguration, ActionListener)
     * (requires NETWORK_SETTINGS + OVERRIDE_WIFI_CONFIG, zero `su` dependency), with shell & suggestion fallbacks.
     */
    @SuppressWarnings("deprecation")
    static String connectWifi(Context context, String ssid, String security, String password) {
        if (ssid == null || ssid.trim().isEmpty()) return "Wi-Fi 名称不能为空";
        String cleanSsid = ssid.trim();
        boolean isOpen = "OPEN".equalsIgnoreCase(security) || password == null || password.isEmpty();
        if (!isOpen && password.length() < 8) return "密码长度不能少于 8 位";

        WifiManager wm = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        boolean nativeTriggered = false;
        if (wm != null) {
            try {
                if (!wm.isWifiEnabled()) wm.setWifiEnabled(true);
            } catch (RuntimeException ignored) { }

            // 1. Primary path for platform-signed system app: WifiManager.connect(WifiConfiguration, ActionListener)
            try {
                WifiConfiguration wc = new WifiConfiguration();
                wc.SSID = "\"" + cleanSsid + "\"";
                if (isOpen) {
                    wc.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE);
                } else {
                    wc.preSharedKey = "\"" + password + "\"";
                    wc.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK);
                }
                Class<?> actionListenerCls = Class.forName("android.net.wifi.WifiManager$ActionListener");
                Method connectMethod = WifiManager.class.getMethod("connect", WifiConfiguration.class, actionListenerCls);
                connectMethod.invoke(wm, wc, null);
                nativeTriggered = true;
                Log.i(TAG, "Native WifiManager.connect(WifiConfiguration) invoked for " + cleanSsid);
            } catch (Throwable t) {
                Log.w(TAG, "Native WifiManager.connect failed: " + t.getMessage());
            }

            // 1b. Secondary native path: addNetwork + enableNetwork + reconnect
            if (!nativeTriggered) {
                try {
                    WifiConfiguration wc = new WifiConfiguration();
                    wc.SSID = "\"" + cleanSsid + "\"";
                    if (isOpen) {
                        wc.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE);
                    } else {
                        wc.preSharedKey = "\"" + password + "\"";
                        wc.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK);
                    }
                    int netId = wm.addNetwork(wc);
                    if (netId >= 0) {
                        wm.disconnect();
                        wm.enableNetwork(netId, true);
                        wm.reconnect();
                        nativeTriggered = true;
                        Log.i(TAG, "Native WifiManager.enableNetwork(" + netId + ") invoked for " + cleanSsid);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "Native addNetwork/enableNetwork failed: " + t.getMessage());
                }
            }
        }

        // 2. Shell fallback only if native privileged API was unavailable
        if (!nativeTriggered) {
            String cmd = isOpen
                    ? ("cmd wifi set-wifi-enabled enabled; cmd wifi connect-network " + shQuote(cleanSsid) + " open")
                    : ("cmd wifi set-wifi-enabled enabled; cmd wifi connect-network " + shQuote(cleanSsid) + " wpa2 " + shQuote(password));
            String res = runShell(cmd);
            Log.i(TAG, "connectWifi shell fallback result for " + cleanSsid + ": " + res);
        }

        // Wait up to 12 seconds for association + DHCP IP assignment on wlan0.
        for (int i = 0; i < 24; i++) {
            try { Thread.sleep(500L); } catch (InterruptedException e) { break; }
            NetSummary sum = currentSummary(context);
            if (cleanSsid.equals(sum.wifiSsid) && !sum.wifiIp.isEmpty()) {
                return "已连接 " + cleanSsid + " (" + sum.wifiIp + ")";
            }
        }

        // 3. Last-resort fallback for standard non-privileged Android 10+: WifiNetworkSuggestion
        if (!nativeTriggered && Build.VERSION.SDK_INT >= 29 && wm != null) {
            try {
                WifiNetworkSuggestion.Builder b = new WifiNetworkSuggestion.Builder().setSsid(cleanSsid);
                if (!isOpen) b.setWpa2Passphrase(password);
                wm.addNetworkSuggestions(Collections.singletonList(b.build()));
            } catch (RuntimeException ignored) { }
        }

        NetSummary after = currentSummary(context);
        if (cleanSsid.equals(after.wifiSsid)) {
            return "已连接 " + cleanSsid + (after.wifiIp.isEmpty() ? "（正在获取 IP…）" : " (" + after.wifiIp + ")");
        }
        return "连接 " + cleanSsid + " 超时，请检查密码或路由器信号后重试";
    }

    /** Enables or disables the Wi-Fi radio using platform-signed WifiManager API. */
    @SuppressWarnings("deprecation")
    static String setWifiEnabled(Context context, boolean enable) {
        WifiManager wm = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        boolean ok = false;
        if (wm != null) {
            try { ok = wm.setWifiEnabled(enable); } catch (RuntimeException ignored) { }
        }
        if (!ok) {
            runShell("cmd wifi set-wifi-enabled " + (enable ? "enabled" : "disabled"));
        }
        for (int i = 0; i < 10; i++) {
            try { Thread.sleep(250L); } catch (InterruptedException e) { break; }
            if (wm != null && wm.isWifiEnabled() == enable) break;
        }
        return enable ? "已开启无线网络 (Wi-Fi)" : "已关闭无线网络 (Wi-Fi)";
    }

    /** Disconnects current Wi-Fi and forgets its saved profile so Android does not auto-reconnect. */
    @SuppressWarnings("deprecation")
    static String disconnectWifi(Context context, boolean forget) {
        WifiManager wm = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wm == null || !wm.isWifiEnabled()) return "Wi-Fi 当前未开启";
        NetSummary before = currentSummary(context);
        int netId = -1;
        try {
            WifiInfo info = wm.getConnectionInfo();
            if (info != null) netId = info.getNetworkId();
        } catch (RuntimeException ignored) { }
        if (forget) {
            if (netId >= 0) {
                try {
                    Class<?> actionListenerCls = Class.forName("android.net.wifi.WifiManager$ActionListener");
                    Method forgetMethod = WifiManager.class.getMethod("forget", int.class, actionListenerCls);
                    forgetMethod.invoke(wm, netId, null);
                } catch (Throwable ignored) { }
                try { wm.disableNetwork(netId); } catch (RuntimeException ignored) { }
                try { wm.removeNetwork(netId); } catch (RuntimeException ignored) { }
            }
            if (!before.wifiSsid.isEmpty()) {
                try {
                    List<WifiConfiguration> saved = wm.getConfiguredNetworks();
                    if (saved != null) {
                        String quoted = "\"" + before.wifiSsid + "\"";
                        for (WifiConfiguration cfg : saved) {
                            if (cfg != null && (quoted.equals(cfg.SSID) || before.wifiSsid.equals(cfg.SSID))) {
                                try { wm.disableNetwork(cfg.networkId); } catch (RuntimeException ignored) { }
                                try { wm.removeNetwork(cfg.networkId); } catch (RuntimeException ignored) { }
                            }
                        }
                    }
                } catch (RuntimeException ignored) { }
            }
        }
        try { wm.disconnect(); } catch (RuntimeException ignored) { }
        for (int i = 0; i < 10; i++) {
            try { Thread.sleep(250L); } catch (InterruptedException e) { break; }
            if (currentSummary(context).wifiIp.isEmpty()) break;
        }
        return before.wifiSsid.isEmpty() ? "已断开 Wi-Fi 连接" : ("已断开 " + before.wifiSsid);
    }

    /** Brings wired Ethernet (eth0) up or down. */
    static String setEthernetEnabled(boolean enable) {
        String iface = findInterfaceName("eth");
        if (iface.isEmpty()) iface = "eth0";
        runShell("ip link set " + iface + (enable ? " up" : " down"));
        try { Thread.sleep(600L); } catch (InterruptedException ignored) { }
        if (enable) ensureDualNicLocalRoutesAsync();
        return enable ? ("已开启有线网络 (" + iface + ")") : ("已关闭有线网络 (" + iface + ")");
    }

    private static boolean isInterfaceUp(String prefix) {
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                String name = nif.getName() == null ? "" : nif.getName().toLowerCase(Locale.ROOT);
                if (name.startsWith(prefix)) return nif.isUp();
            }
        } catch (Exception ignored) { }
        return false;
    }

    private static String findInterfaceName(String prefix) {
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                String name = nif.getName() == null ? "" : nif.getName().toLowerCase(Locale.ROOT);
                if (name.startsWith(prefix)) return nif.getName();
            }
        } catch (Exception ignored) { }
        return "";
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
