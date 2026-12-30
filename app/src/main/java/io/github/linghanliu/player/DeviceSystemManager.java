package io.github.linghanliu.player;

import android.app.ActivityManager;
import android.content.Context;
import android.os.Build;
import android.os.StatFs;
import android.os.SystemClock;
import android.util.Log;
import com.google.gson.JsonObject;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;

/**
 * Box-side device health telemetry, APK self-upgrade (OTA), and remote reboot helper.
 */
final class DeviceSystemManager {
    private static final String TAG = "AmpSystem";
    private static final long MAX_APK_BYTES = 256L * 1024L * 1024L;

    static JsonObject healthJson(Context context, int displayW, int displayH) {
        Context app = context.getApplicationContext();
        JsonObject o = new JsonObject();
        o.addProperty("model", Build.MODEL != null ? Build.MODEL : "RK3528");
        o.addProperty("androidVersion", Build.VERSION.RELEASE != null ? Build.VERSION.RELEASE : "13");
        o.addProperty("appVersion", BuildConfig.VERSION_NAME);
        o.addProperty("versionCode", BuildConfig.VERSION_CODE);
        o.addProperty("uptimeSec", SystemClock.elapsedRealtime() / 1000L);
        o.addProperty("cpuCores", Runtime.getRuntime().availableProcessors());
        o.addProperty("loadAvg", readLoadAvg());

        double tempC = readSocTempC();
        if (tempC > 0.0) {
            o.addProperty("socTempC", Math.round(tempC * 10.0) / 10.0);
        }

        ActivityManager am = (ActivityManager) app.getSystemService(Context.ACTIVITY_SERVICE);
        if (am != null) {
            ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            long total = Math.max(1L, mi.totalMem);
            long used = Math.max(0L, total - mi.availMem);
            o.addProperty("memTotalBytes", total);
            o.addProperty("memAvailBytes", mi.availMem);
            o.addProperty("memUsedPercent", (int) Math.round((used * 100.0) / total));
        }

        try {
            StatFs sf = new StatFs(app.getFilesDir().getAbsolutePath());
            long total = Math.max(1L, sf.getTotalBytes());
            long avail = sf.getAvailableBytes();
            long used = Math.max(0L, total - avail);
            o.addProperty("storageTotalBytes", total);
            o.addProperty("storageAvailBytes", avail);
            o.addProperty("storageUsedPercent", (int) Math.round((used * 100.0) / total));
        } catch (RuntimeException ignored) { }

        o.addProperty("displayWidth", displayW);
        o.addProperty("displayHeight", displayH);

        NetworkSetupManager.NetSummary net = NetworkSetupManager.currentSummary(app);
        o.addProperty("ethIp", net.ethIp);
        o.addProperty("wifiIp", net.wifiIp);
        o.addProperty("wifiSsid", net.wifiSsid);
        return o;
    }

    /**
     * Receives an uploaded APK stream, validates its ZIP/APK header, and triggers a detached
     * privileged `pm install -r` + automatic relaunch of PlayerActivity.
     */
    static JsonObject stageAndInstallApk(Context context, long declaredLength, InputStream body) throws IOException {
        if (declaredLength > MAX_APK_BYTES) {
            throw new IOException("APK exceeds maximum allowed size (256 MB).");
        }
        File staging = new File("/data/local/tmp/zhibo_ota_upgrade.apk");
        File fallbackDir = context.getApplicationContext().getCacheDir();
        File target = new File(fallbackDir, "zhibo_ota_upgrade.apk");

        long written = 0L;
        byte[] head = new byte[4];
        int headLen = 0;
        try (FileOutputStream out = new FileOutputStream(target)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = body.read(buf)) != -1) {
                if (headLen < 4) {
                    int take = Math.min(4 - headLen, n);
                    System.arraycopy(buf, 0, head, headLen, take);
                    headLen += take;
                }
                written += n;
                if (written > MAX_APK_BYTES) {
                    throw new IOException("APK exceeds maximum allowed size (256 MB).");
                }
                out.write(buf, 0, n);
            }
            out.getFD().sync();
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            target.delete();
            throw e;
        }

        if (headLen < 4 || head[0] != 0x50 || head[1] != 0x4B || head[2] != 0x03 || head[3] != 0x04) {
            //noinspection ResultOfMethodCallIgnored
            target.delete();
            throw new IOException("Invalid APK file (expected ZIP/APK archive).");
        }

        final Context app = context.getApplicationContext();
        final String pkg = app.getPackageName();
        final String srcPath = target.getAbsolutePath();
        final String tmpPath = staging.getAbsolutePath();
        final long apkBytes = written;
        Log.i(TAG, "Staged OTA APK (" + apkBytes + " bytes), scheduling native PackageInstaller upgrade");

        Thread runner = new Thread(() -> {
            try {
                Thread.sleep(900L);
                if (installApkNative(app, target, apkBytes)) {
                    Log.i(TAG, "Native PackageInstaller session committed cleanly");
                    return;
                }
                Log.w(TAG, "Native PackageInstaller unavailable, falling back to su pm install");
                String cmd = "cp " + shQuote(srcPath) + " " + shQuote(tmpPath)
                        + " && chmod 644 " + shQuote(tmpPath)
                        + " && pm install -r -d " + shQuote(tmpPath)
                        + " && rm -f " + shQuote(tmpPath) + " " + shQuote(srcPath)
                        + " && pm grant " + pkg + " android.permission.NEARBY_WIFI_DEVICES"
                        + " ; pm grant " + pkg + " android.permission.ACCESS_FINE_LOCATION"
                        + " ; sync"
                        + " ; am start -n " + pkg + "/io.github.linghanliu.player.PlayerActivity";
                new ProcessBuilder("su", "0", "sh", "-c", cmd).start();
            } catch (Exception e) {
                Log.e(TAG, "Failed to invoke OTA install", e);
            }
        }, "AMP-ota-install");
        runner.setDaemon(true);
        runner.start();

        JsonObject res = new JsonObject();
        res.addProperty("accepted", true);
        res.addProperty("bytes", written);
        res.addProperty("message", "安装包校验通过，设备正在通过原生系统通道静默升级并自动重启应用（约 10~15 秒）…");
        return res;
    }

    private static boolean installApkNative(Context app, File apkFile, long apkBytes) {
        android.content.pm.PackageInstaller.Session session = null;
        try {
            android.content.pm.PackageInstaller installer = app.getPackageManager().getPackageInstaller();
            android.content.pm.PackageInstaller.SessionParams params =
                    new android.content.pm.PackageInstaller.SessionParams(
                            android.content.pm.PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            params.setAppPackageName(app.getPackageName());
            params.setSize(apkBytes);
            int sessionId = installer.createSession(params);
            session = installer.openSession(sessionId);
            try (java.io.FileInputStream in = new java.io.FileInputStream(apkFile);
                 java.io.OutputStream out = session.openWrite("zhibo_ota.apk", 0, apkBytes)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
                session.fsync(out);
            }
            android.content.Intent cb = new android.content.Intent(app, OtaRelaunchReceiver.class);
            cb.setAction("io.github.linghanliu.player.OTA_COMMIT");
            int flags = android.app.PendingIntent.FLAG_UPDATE_CURRENT | android.app.PendingIntent.FLAG_MUTABLE;
            android.app.PendingIntent pi = android.app.PendingIntent.getBroadcast(app, sessionId, cb, flags);
            session.commit(pi.getIntentSender());
            session.close();
            session = null;
            //noinspection ResultOfMethodCallIgnored
            apkFile.delete();
            return true;
        } catch (Throwable e) {
            Log.w(TAG, "Native PackageInstaller error: " + e.getMessage());
            if (session != null) {
                try { session.abandon(); } catch (RuntimeException ignored) { }
            }
            return false;
        }
    }

    static JsonObject scheduleReboot() {
        return scheduleReboot(null);
    }

    static JsonObject scheduleReboot(Context context) {
        final Context app = context != null ? context.getApplicationContext() : null;
        Log.i(TAG, "Scheduling remote device reboot");
        Thread runner = new Thread(() -> {
            try {
                Thread.sleep(800L);
                if (app != null) {
                    try {
                        android.os.PowerManager pm = (android.os.PowerManager) app.getSystemService(Context.POWER_SERVICE);
                        if (pm != null) {
                            pm.reboot(null);
                            return;
                        }
                    } catch (Throwable e) {
                        Log.w(TAG, "Native PowerManager.reboot failed, using shell fallback: " + e.getMessage());
                    }
                }
                new ProcessBuilder("su", "0", "sh", "-c", "sync; reboot").start();
            } catch (Exception e) {
                Log.e(TAG, "Failed to reboot device", e);
            }
        }, "AMP-reboot");
        runner.setDaemon(true);
        runner.start();

        JsonObject res = new JsonObject();
        res.addProperty("accepted", true);
        res.addProperty("message", "重启指令已发送，盒子正在重启（约 30~45 秒后恢复）…");
        return res;
    }

    private static double readSocTempC() {
        for (int i = 0; i < 6; i++) {
            File f = new File("/sys/class/thermal/thermal_zone" + i + "/temp");
            if (!f.isFile()) continue;
            try (BufferedReader r = new BufferedReader(new FileReader(f))) {
                String line = r.readLine();
                if (line == null) continue;
                double val = Double.parseDouble(line.trim());
                if (val > 1000.0) val /= 1000.0;
                if (val > 5.0 && val < 125.0) return val;
            } catch (Exception ignored) { }
        }
        return -1.0;
    }

    private static String readLoadAvg() {
        try (BufferedReader r = new BufferedReader(new FileReader("/proc/loadavg"))) {
            String line = r.readLine();
            if (line != null) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length >= 3) {
                    return String.format(Locale.US, "%s / %s / %s", parts[0], parts[1], parts[2]);
                }
            }
        } catch (Exception ignored) { }
        return "--";
    }

    private static String shQuote(String s) {
        return "'" + s.replace("'", "'\"'\"'") + "'";
    }
}
