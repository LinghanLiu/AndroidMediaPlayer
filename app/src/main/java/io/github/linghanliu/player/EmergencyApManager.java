package io.github.linghanliu.player;

import android.content.Context;
import android.os.SystemClock;
import android.util.Log;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Offline Emergency SoftAP fallback manager.
 * Monitors eth0/wlan0 connectivity; if the box has no LAN/Wi-Fi IPv4 for offlineTimeoutSec,
 * automatically starts a local WPA2 hotspot so an operator's phone can connect to the Web Console
 * and provision Wi-Fi or upload media without external network infrastructure.
 */
final class EmergencyApManager implements AutoCloseable {
    private static final String TAG = "AmpAp";
    private static final long DEFAULT_OFFLINE_TIMEOUT_MS = 45_000L;

    private final Context appContext;
    private final File configFile;
    private volatile String ssid;
    private volatile String password = "12345678";
    private volatile boolean autoEnabled = true;
    private volatile boolean apActive = false;
    private volatile String apIp = "";
    private volatile long offlineSinceMs = 0L;
    private ScheduledExecutorService monitor;
    private volatile boolean closed;

    EmergencyApManager(Context context) {
        this.appContext = context.getApplicationContext();
        this.configFile = new File(this.appContext.getFilesDir(), "emergency_ap_config.json");
        String seed = this.appContext.getPackageName() + "-" + android.os.Build.MODEL;
        String suffix = UUID.nameUUIDFromBytes(seed.getBytes(StandardCharsets.UTF_8))
                .toString().substring(0, 4).toUpperCase(Locale.ROOT);
        this.ssid = "ZhiBo-" + suffix;
        loadConfig();
    }

    synchronized void start() {
        if (closed || monitor != null) return;
        monitor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "AMP-ap-monitor");
            t.setDaemon(true);
            return t;
        });
        monitor.scheduleWithFixedDelay(this::checkConnectivity, 15_000L, 10_000L, TimeUnit.MILLISECONDS);
    }

    private void checkConnectivity() {
        if (closed) return;
        NetworkSetupManager.NetSummary sum = NetworkSetupManager.currentSummary(appContext);
        boolean hasLan = !sum.ethIp.isEmpty() || (!sum.wifiIp.isEmpty() && !apActive);
        if (hasLan) {
            offlineSinceMs = 0L;
            return;
        }
        if (apActive) {
            String cur = detectApIp();
            if (!cur.isEmpty()) apIp = cur;
            return;
        }
        if (!autoEnabled) {
            offlineSinceMs = 0L;
            return;
        }
        long now = SystemClock.uptimeMillis();
        if (offlineSinceMs == 0L) {
            offlineSinceMs = now;
            return;
        }
        if (now - offlineSinceMs >= DEFAULT_OFFLINE_TIMEOUT_MS) {
            Log.i(TAG, "No eth0/wlan0 IPv4 for " + (DEFAULT_OFFLINE_TIMEOUT_MS / 1000) + "s; starting emergency AP " + ssid);
            startAp();
        }
    }

    synchronized boolean startAp() {
        String s = ssid;
        String p = password;
        if (s == null || s.trim().isEmpty()) s = "ZhiBo-AP";
        if (p == null || p.length() < 8) p = "12345678";
        boolean nativeStarted = startApNative(s, p);
        if (!nativeStarted) {
            String out = runShell("cmd wifi start-softap " + shQuote(s) + " wpa2 " + shQuote(p) + " -b 2");
            Log.i(TAG, "start-softap shell fallback (" + s + "): " + out);
        }
        apActive = true;
        offlineSinceMs = 0L;
        for (int i = 0; i < 8; i++) {
            String ip = detectApIp();
            if (!ip.isEmpty()) {
                apIp = ip;
                break;
            }
            try { Thread.sleep(350L); } catch (InterruptedException e) { break; }
        }
        return apActive;
    }

    synchronized void stopAp() {
        boolean nativeStopped = stopApNative();
        if (!nativeStopped) {
            String out = runShell("cmd wifi stop-softap");
            if (apActive) Log.i(TAG, "stop-softap shell fallback: " + out);
        }
        apActive = false;
        apIp = "";
        offlineSinceMs = 0L;
    }

    private boolean startApNative(String apSsid, String apPass) {
        try {
            android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager) appContext.getSystemService(Context.WIFI_SERVICE);
            if (wm == null) return false;
            Class<?> cfgClass = Class.forName("android.net.wifi.SoftApConfiguration");
            Class<?> builderClass = Class.forName("android.net.wifi.SoftApConfiguration$Builder");
            Object builder = builderClass.getDeclaredConstructor().newInstance();
            builderClass.getMethod("setSsid", String.class).invoke(builder, apSsid);
            // SECURITY_TYPE_WPA2_PSK = 1
            builderClass.getMethod("setPassphrase", String.class, int.class).invoke(builder, apPass, 1);
            // BAND_2GHZ = 1
            try { builderClass.getMethod("setBand", int.class).invoke(builder, 1); } catch (Throwable ignored) { }
            Object cfg = builderClass.getMethod("build").invoke(builder);
            try {
                wm.getClass().getMethod("setSoftApConfiguration", cfgClass).invoke(wm, cfg);
            } catch (Throwable ignored) { }
            Boolean ok = (Boolean) wm.getClass().getMethod("startTetheredHotspot", cfgClass).invoke(wm, cfg);
            if (Boolean.TRUE.equals(ok)) {
                Log.i(TAG, "Native platform SoftAP started: ssid=" + apSsid);
                return true;
            }
            Log.w(TAG, "Native startTetheredHotspot returned false, falling back to cmd wifi");
        } catch (Throwable e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            Log.w(TAG, "Native SoftAP unavailable (" + cause.getClass().getSimpleName() + ": " + cause.getMessage() + "), using fallback");
        }
        return false;
    }

    private boolean stopApNative() {
        try {
            android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager) appContext.getSystemService(Context.WIFI_SERVICE);
            if (wm == null) return false;
            Boolean ok = (Boolean) wm.getClass().getMethod("stopSoftAp").invoke(wm);
            if (Boolean.TRUE.equals(ok)) {
                if (apActive) Log.i(TAG, "Native platform SoftAP stopped");
                return true;
            }
        } catch (Throwable ignored) { }
        return false;
    }

    boolean isApActive() { return apActive; }
    boolean isAutoEnabled() { return autoEnabled; }
    String getSsid() { return ssid; }
    String getPassword() { return password; }
    String getApIp() {
        if (!apActive) return "";
        String live = detectApIp();
        if (!live.isEmpty()) apIp = live;
        return apIp;
    }

    synchronized JsonObject statusJson() {
        NetworkSetupManager.NetSummary sum = NetworkSetupManager.currentSummary(appContext);
        JsonObject o = new JsonObject();
        o.addProperty("ethIp", sum.ethIp);
        o.addProperty("wifiIp", sum.wifiIp);
        o.addProperty("wifiSsid", sum.wifiSsid);
        o.addProperty("wifiEnabled", sum.wifiEnabled);
        o.addProperty("apActive", apActive);
        o.addProperty("apAutoEnabled", autoEnabled);
        o.addProperty("apSsid", ssid);
        o.addProperty("apPassword", password);
        String ip = getApIp();
        o.addProperty("apIp", ip);
        o.addProperty("apUrl", ip.isEmpty() ? "" : (V1LanConfig.PORT == 80 ? ("http://" + ip + "/") : ("http://" + ip + ":" + V1LanConfig.PORT + "/")));
        return o;
    }

    synchronized JsonObject updateAp(Boolean enabled, Boolean auto, String newSsid, String newPassword) throws IOException {
        boolean credsChanged = false;
        if (newSsid != null) {
            String clean = newSsid.trim();
            if (clean.length() >= 2 && clean.length() <= 32 && !clean.equals(ssid)) {
                ssid = clean;
                credsChanged = true;
            }
        }
        if (newPassword != null) {
            String clean = newPassword.trim();
            if (clean.length() >= 8 && clean.length() <= 63 && !clean.equals(password)) {
                password = clean;
                credsChanged = true;
            }
        }
        if (auto != null) autoEnabled = auto;
        saveConfig();

        if (enabled != null) {
            if (enabled) {
                if (apActive && credsChanged) stopAp();
                startAp();
            } else {
                stopAp();
            }
        } else if (credsChanged && apActive) {
            stopAp();
            startAp();
        }
        return statusJson();
    }

    private static String detectApIp() {
        try {
            // Typical Android SoftAP interface names: ap0, swlan0, wlan1, softap0, or wlan0 when in AP mode.
            String fallbackWlan = "";
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp() || nif.isLoopback()) continue;
                String name = nif.getName() == null ? "" : nif.getName().toLowerCase(Locale.ROOT);
                for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                    if (!(addr instanceof Inet4Address) || addr.isLoopbackAddress()) continue;
                    String ip = addr.getHostAddress();
                    if (ip == null || ip.startsWith("169.254.")) continue;
                    if (name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("softap") || name.equals("wlan1")) {
                        return ip;
                    }
                    if (name.equals("wlan0")) fallbackWlan = ip;
                }
            }
            return fallbackWlan;
        } catch (Exception ignored) { }
        return "";
    }

    private void loadConfig() {
        if (!configFile.isFile()) return;
        try {
            String raw = new String(Files.readAllBytes(configFile.toPath()), StandardCharsets.UTF_8);
            JsonObject o = JsonParser.parseString(raw).getAsJsonObject();
            if (o.has("ssid") && o.get("ssid").isJsonPrimitive()) {
                String s = o.get("ssid").getAsString().trim();
                if (!s.isEmpty()) ssid = s;
            }
            if (o.has("password") && o.get("password").isJsonPrimitive()) {
                String p = o.get("password").getAsString().trim();
                if (p.length() >= 8) password = p;
            }
            if (o.has("autoEnabled") && o.get("autoEnabled").isJsonPrimitive()) {
                autoEnabled = o.get("autoEnabled").getAsBoolean();
            }
        } catch (IOException | RuntimeException ignored) { }
    }

    private void saveConfig() throws IOException {
        JsonObject o = new JsonObject();
        o.addProperty("ssid", ssid);
        o.addProperty("password", password);
        o.addProperty("autoEnabled", autoEnabled);
        Files.write(configFile.toPath(), o.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static String shQuote(String s) {
        return "'" + s.replace("'", "'\"'\"'") + "'";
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

    @Override public synchronized void close() {
        closed = true;
        if (monitor != null) {
            monitor.shutdownNow();
            monitor = null;
        }
    }
}
