package io.github.linghanliu.player;

import android.content.Context;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/** Unified Screen Cast manager coordinating built-in Apple AirPlay, Android Miracast, and DLNA. */
final class ScreenCastManager implements AutoCloseable {
    private final Context context;
    private final File configFile;
    private final AirPlayReceiver airPlay;
    private final MiracastSinkManager miracast;
    private final DlnaCastReceiver dlna;
    private volatile String deviceName = "智播系统";
    private volatile boolean airplayEnabled = true;
    private volatile boolean miracastEnabled = true;
    private volatile boolean dlnaEnabled = true;
    private final java.util.concurrent.ScheduledExecutorService castCoord =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "AMP-cast-coord");
                t.setDaemon(true);
                return t;
            });
    private java.util.concurrent.ScheduledFuture<?> resumeMiracastTask;

    ScreenCastManager(Context context, AirPlayReceiver.Host airplayHost,
                      MiracastSinkManager.Host miracastHost, DlnaCastReceiver.Host dlnaHost) {
        this.context = context.getApplicationContext();
        this.configFile = new File(this.context.getFilesDir(), "cast_config.json");
        this.airPlay = new AirPlayReceiver(this.context, airplayHost);
        this.miracast = new MiracastSinkManager(this.context, miracastHost);
        this.dlna = new DlnaCastReceiver(this.context, dlnaHost, this.context.getPackageName());
        loadConfig();
    }

    void startConfigured(int displayW, int displayH) {
        if (airplayEnabled && airPlay.isAvailable()) {
            airPlay.start(deviceName, displayW, displayH);
        }
        if (miracastEnabled && miracast.isAvailable()) {
            miracast.start(deviceName);
        }
        if (dlnaEnabled) {
            dlna.start(deviceName);
        }
    }

    boolean disconnectActiveMirroring() {
        boolean a = airPlay.disconnectActiveSession();
        boolean m = miracast.disconnectActiveSession();
        return a || m;
    }

    void attachMirrorSurface(android.view.Surface surface) {
        airPlay.attachSurface(surface);
        miracast.attachSurface(surface);
    }

    synchronized void setExternalCastActive(boolean active) {
        if (resumeMiracastTask != null) {
            resumeMiracastTask.cancel(false);
            resumeMiracastTask = null;
        }
        if (active) {
            miracast.pauseListeningForExternalCast();
        } else if (miracastEnabled && !castCoord.isShutdown()) {
            resumeMiracastTask = castCoord.schedule(
                    miracast::resumeListeningAfterExternalCast,
                    20L, java.util.concurrent.TimeUnit.SECONDS);
        }
    }

    void notifyDlnaStateChanged() {
        dlna.notifyStateChanged();
    }

    String deviceName() {
        return deviceName;
    }

    synchronized JsonObject statusJson() {
        JsonObject o = new JsonObject();
        o.addProperty("deviceName", deviceName);
        o.addProperty("airplayAvailable", airPlay.isAvailable());
        o.addProperty("airplayEnabled", airplayEnabled);
        o.addProperty("airplayRunning", airPlay.isStarted());
        o.addProperty("airplayMirroring", airPlay.isMirroring());
        o.addProperty("airplayPort", airPlay.getPort());
        o.addProperty("miracastAvailable", miracast.isAvailable());
        o.addProperty("miracastEnabled", miracastEnabled);
        o.addProperty("miracastRunning", miracast.isStarted());
        o.addProperty("miracastMirroring", miracast.isMirroring());
        o.addProperty("dlnaEnabled", dlnaEnabled);
        o.addProperty("dlnaRunning", dlna.isRunning());
        return o;
    }

    synchronized JsonObject updateConfig(String name, Boolean enableAirplay, Boolean enableMiracast,
                                         Boolean enableDlna, int displayW, int displayH) throws IOException {
        boolean nameChanged = false;
        if (name != null) {
            String clean = name.trim();
            if (!clean.isEmpty() && clean.length() <= 40 && !clean.equals(deviceName)) {
                deviceName = clean;
                nameChanged = true;
            }
        }
        if (enableAirplay != null) airplayEnabled = enableAirplay;
        if (enableMiracast != null) miracastEnabled = enableMiracast;
        if (enableDlna != null) dlnaEnabled = enableDlna;
        saveConfig();

        if (airplayEnabled && airPlay.isAvailable()) {
            if (nameChanged || !airPlay.isStarted()) {
                airPlay.stop();
                airPlay.start(deviceName, displayW, displayH);
            }
        } else {
            airPlay.stop();
        }

        if (miracastEnabled && miracast.isAvailable()) {
            if (nameChanged || !miracast.isStarted()) {
                miracast.stop();
                miracast.start(deviceName);
            }
        } else {
            miracast.stop();
        }

        if (dlnaEnabled) {
            if (nameChanged || !dlna.isRunning()) {
                dlna.stop();
                dlna.start(deviceName);
            }
        } else {
            dlna.stop();
        }
        return statusJson();
    }

    @Override public void close() {
        castCoord.shutdownNow();
        airPlay.close();
        miracast.close();
        dlna.close();
    }

    private void loadConfig() {
        if (!configFile.isFile()) return;
        try {
            String raw = new String(Files.readAllBytes(configFile.toPath()), StandardCharsets.UTF_8);
            JsonObject o = JsonParser.parseString(raw).getAsJsonObject();
            if (o.has("deviceName") && o.get("deviceName").isJsonPrimitive()) {
                String n = o.get("deviceName").getAsString().trim();
                if (!n.isEmpty()) deviceName = n;
            }
            if (o.has("airplayEnabled") && o.get("airplayEnabled").isJsonPrimitive()) {
                airplayEnabled = o.get("airplayEnabled").getAsBoolean();
            }
            if (o.has("miracastEnabled") && o.get("miracastEnabled").isJsonPrimitive()) {
                miracastEnabled = o.get("miracastEnabled").getAsBoolean();
            }
            if (o.has("dlnaEnabled") && o.get("dlnaEnabled").isJsonPrimitive()) {
                dlnaEnabled = o.get("dlnaEnabled").getAsBoolean();
            }
        } catch (IOException | RuntimeException ignored) { }
    }

    private void saveConfig() throws IOException {
        JsonObject o = new JsonObject();
        o.addProperty("deviceName", deviceName);
        o.addProperty("airplayEnabled", airplayEnabled);
        o.addProperty("miracastEnabled", miracastEnabled);
        o.addProperty("dlnaEnabled", dlnaEnabled);
        Files.write(configFile.toPath(), o.toString().getBytes(StandardCharsets.UTF_8));
    }
}
