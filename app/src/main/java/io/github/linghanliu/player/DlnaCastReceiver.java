package io.github.linghanliu.player;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.util.Log;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jupnp.UpnpService;
import org.jupnp.UpnpServiceImpl;
import org.jupnp.android.AndroidUpnpServiceConfiguration;
import org.jupnp.binding.annotations.AnnotationLocalServiceBinder;
import org.jupnp.model.DefaultServiceManager;
import org.jupnp.model.ModelUtil;
import org.jupnp.model.meta.DeviceDetails;
import org.jupnp.model.meta.DeviceIdentity;
import org.jupnp.model.meta.LocalDevice;
import org.jupnp.model.meta.LocalService;
import org.jupnp.model.meta.ManufacturerDetails;
import org.jupnp.model.meta.ModelDetails;
import org.jupnp.model.types.DLNADoc;
import org.jupnp.model.types.DeviceType;
import org.jupnp.model.types.ErrorCode;
import org.jupnp.model.types.UDADeviceType;
import org.jupnp.model.types.UDN;
import org.jupnp.model.types.UnsignedIntegerFourBytes;
import org.jupnp.model.types.UnsignedIntegerTwoBytes;
import org.jupnp.support.avtransport.AVTransportErrorCode;
import org.jupnp.support.avtransport.AVTransportException;
import org.jupnp.support.avtransport.AbstractAVTransportService;
import org.jupnp.support.avtransport.lastchange.AVTransportLastChangeParser;
import org.jupnp.support.avtransport.lastchange.AVTransportVariable;
import org.jupnp.support.connectionmanager.ConnectionManagerService;
import org.jupnp.support.lastchange.LastChangeAwareServiceManager;
import org.jupnp.support.model.Channel;
import org.jupnp.support.model.DeviceCapabilities;
import org.jupnp.support.model.MediaInfo;
import org.jupnp.support.model.PositionInfo;
import org.jupnp.support.model.ProtocolInfo;
import org.jupnp.support.model.ProtocolInfos;
import org.jupnp.support.model.SeekMode;
import org.jupnp.support.model.StorageMedium;
import org.jupnp.support.model.TransportAction;
import org.jupnp.support.model.TransportInfo;
import org.jupnp.support.model.TransportSettings;
import org.jupnp.support.model.TransportState;
import org.jupnp.support.model.TransportStatus;
import org.jupnp.support.renderingcontrol.AbstractAudioRenderingControl;
import org.jupnp.support.renderingcontrol.RenderingControlErrorCode;
import org.jupnp.support.renderingcontrol.RenderingControlException;
import org.jupnp.support.renderingcontrol.lastchange.ChannelMute;
import org.jupnp.support.renderingcontrol.lastchange.ChannelVolume;
import org.jupnp.support.renderingcontrol.lastchange.RenderingControlLastChangeParser;
import org.jupnp.support.renderingcontrol.lastchange.RenderingControlVariable;

/**
 * Standards-compliant UPnP/DLNA MediaRenderer:1 powered by org.jupnp (Cling successor).
 * Supports Windows "Play To Device", Android/iOS video apps, and full GENA LastChange events.
 */
final class DlnaCastReceiver implements AutoCloseable {
    private static final String TAG = "AmpDlna";
    private static final int STREAM_LISTEN_PORT = 49152;
    private static final UnsignedIntegerFourBytes INSTANCE_0 = new UnsignedIntegerFourBytes(0);
    private static final Pattern DC_TITLE_PATTERN = Pattern.compile("<dc:title[^>]*>(.*?)</dc:title>", Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
    private static final Pattern RES_DURATION_PATTERN = Pattern.compile("\\bduration\\s*=\\s*\"([^\"]+)\"", Pattern.CASE_INSENSITIVE);

    interface Host {
        void onDlnaPlayUrl(String url, String title);
        default void onDlnaPlayUrl(String url, String title, String thumbnailUrl) {
            onDlnaPlayUrl(url, title);
        }
        void onDlnaPause();
        void onDlnaResume();
        void onDlnaStop();
        void onDlnaSeek(long positionMs);
        void onDlnaVolume(int percent);
        long dlnaPositionMs();
        long dlnaDurationMs();
        String dlnaTransportState();
    }

    private final Context appContext;
    private final Host host;
    private final UDN udn;
    private volatile String friendlyName = "智播系统";
    private volatile boolean running;
    private WifiManager.MulticastLock multicastLock;
    private UpnpService upnpService;
    private LastChangeAwareServiceManager<ZhiBoAVTransportService> avTransportManager;
    private LastChangeAwareServiceManager<ZhiBoRenderingControlService> renderingControlManager;
    private ZhiBoAVTransportService avTransportService;
    private ScheduledExecutorService eventPoller;

    // Tracked DLNA session state
    private volatile String currentUri = "";
    private volatile String startedUri = "";
    private volatile String currentMetaData = "";
    private volatile String currentTitle = "";
    private volatile long metaDurationMs = 0L;
    private volatile long pendingSeekTargetMs = -1L;
    private volatile long pendingSeekUntilMs = 0L;
    private volatile long playRequestedUntilMs = 0L;
    private volatile int currentVolume = 100;
    private volatile boolean currentMuted = false;
    private volatile String lastPublishedState = "";
    private volatile long lastPublishedDurationSec = -1L;
    private volatile String boundNetSig = "";
    private volatile boolean restarting = false;
    private int netCheckTicks = 0;

    DlnaCastReceiver(Context context, Host host, String stableSeed) {
        this.appContext = context.getApplicationContext();
        this.host = host;
        UUID uuid = UUID.nameUUIDFromBytes(("zhibo-dlna-" + stableSeed).getBytes(StandardCharsets.UTF_8));
        this.udn = new UDN(uuid.toString());
    }

    boolean isRunning() { return running; }

    synchronized void start(String name) {
        if (name != null && !name.trim().isEmpty()) friendlyName = name.trim();
        if (running) return;
        running = true;
        Thread starter = new Thread(this::startUpnpStack, "AMP-jupnp-start");
        starter.setDaemon(true);
        starter.start();
    }

    private void startUpnpStack() {
        try {
            java.util.logging.Logger.getLogger("org.jupnp").setLevel(java.util.logging.Level.WARNING);
            java.util.logging.Logger.getLogger("org.eclipse.jetty").setLevel(java.util.logging.Level.WARNING);
            acquireMulticastLock();
            AndroidUpnpServiceConfiguration config = new AndroidUpnpServiceConfiguration(STREAM_LISTEN_PORT, 0);
            UpnpService service = new UpnpServiceImpl(config);
            service.startup();

            LocalDevice device = buildMediaRendererDevice();
            service.getRegistry().addDevice(device);

            String netSig = currentNetworkSignature();
            synchronized (this) {
                if (!running) {
                    service.shutdown();
                    releaseMulticastLock();
                    return;
                }
                this.upnpService = service;
                this.boundNetSig = netSig;
                this.restarting = false;
                if (this.eventPoller == null || this.eventPoller.isShutdown()) {
                    this.eventPoller = Executors.newSingleThreadScheduledExecutor(r -> {
                        Thread t = new Thread(r, "AMP-jupnp-events");
                        t.setDaemon(true);
                        return t;
                    });
                    this.eventPoller.scheduleWithFixedDelay(this::syncAndFireLastChange, 500, 500, TimeUnit.MILLISECONDS);
                }
            }
            Log.i(TAG, "jUPnP DLNA MediaRenderer started: name=" + friendlyName + " udn=" + udn
                    + " port=" + STREAM_LISTEN_PORT + " net=" + netSig);
        } catch (Throwable t) {
            Log.e(TAG, "Failed to start jUPnP DLNA MediaRenderer", t);
            restarting = false;
            running = false;
            releaseMulticastLock();
        }
    }

    synchronized void stop() {
        running = false;
        if (eventPoller != null) {
            eventPoller.shutdownNow();
            eventPoller = null;
        }
        final UpnpService svc = upnpService;
        upnpService = null;
        avTransportManager = null;
        renderingControlManager = null;
        avTransportService = null;
        if (svc != null) {
            Thread stopper = new Thread(() -> {
                try { svc.shutdown(); } catch (Throwable ignored) { }
            }, "AMP-jupnp-stop");
            stopper.setDaemon(true);
            stopper.start();
        }
        releaseMulticastLock();
        Log.i(TAG, "jUPnP DLNA MediaRenderer stopped");
    }

    @Override public void close() { stop(); }

    void notifyStateChanged() {
        if (!running) return;
        ScheduledExecutorService poller = eventPoller;
        if (poller != null && !poller.isShutdown()) {
            try { poller.execute(this::syncAndFireLastChange); } catch (RuntimeException ignored) { }
        }
    }

    private void syncAndFireLastChange() {
        if (!running) return;
        if (++netCheckTicks >= 6) {
            netCheckTicks = 0;
            checkNetworkChange();
        }
        LastChangeAwareServiceManager<ZhiBoAVTransportService> mgr = avTransportManager;
        ZhiBoAVTransportService svc = avTransportService;
        if (mgr == null || svc == null) return;
        try {
            String rawState = safeHostState();
            long durSec = Math.max(0L, Math.round(effectiveDurationMs() / 1000.0));
            boolean stateChanged = !rawState.equals(lastPublishedState);
            boolean durChanged = durSec != lastPublishedDurationSec && durSec > 0;
            if (stateChanged || durChanged) {
                lastPublishedState = rawState;
                if (durSec > 0) lastPublishedDurationSec = durSec;
                TransportState ts = mapTransportState(rawState);
                String durStr = formatTime(durSec);
                svc.getLastChange().setEventedValue(
                    INSTANCE_0,
                    new AVTransportVariable.TransportState(ts),
                    new AVTransportVariable.TransportStatus(TransportStatus.OK),
                    new AVTransportVariable.CurrentTrackDuration(durStr),
                    new AVTransportVariable.CurrentMediaDuration(durStr),
                    new AVTransportVariable.CurrentTransportActions(actionsForState(ts))
                );
                mgr.fireLastChange();
            }
        } catch (Throwable ignored) { }
    }

    private void checkNetworkChange() {
        if (!running || restarting) return;
        String sig = currentNetworkSignature();
        if (sig.isEmpty() || sig.equals(boundNetSig)) return;
        final String oldSig = boundNetSig;
        restarting = true;
        Log.i(TAG, "DLNA network changed (" + oldSig + " -> " + sig + "), rebinding jUPnP MediaRenderer");
        Thread rebind = new Thread(() -> {
            UpnpService oldSvc;
            synchronized (DlnaCastReceiver.this) {
                if (!running) { restarting = false; return; }
                oldSvc = upnpService;
                upnpService = null;
                avTransportManager = null;
                renderingControlManager = null;
                avTransportService = null;
            }
            if (oldSvc != null) {
                try { oldSvc.shutdown(); } catch (Throwable ignored) { }
            }
            try { Thread.sleep(350L); } catch (InterruptedException ignored) { }
            if (running) {
                startUpnpStack();
            } else {
                restarting = false;
            }
        }, "AMP-jupnp-rebind");
        rebind.setDaemon(true);
        rebind.start();
    }

    private static String currentNetworkSignature() {
        java.util.List<String> items = new java.util.ArrayList<>();
        try {
            java.util.Enumeration<java.net.NetworkInterface> nifs = java.net.NetworkInterface.getNetworkInterfaces();
            if (nifs != null) {
                for (java.net.NetworkInterface nif : java.util.Collections.list(nifs)) {
                    if (!nif.isUp() || nif.isLoopback()) continue;
                    String name = nif.getName() == null ? "" : nif.getName();
                    if (name.startsWith("p2p") || name.startsWith("dummy")) continue;
                    for (java.net.InetAddress addr : java.util.Collections.list(nif.getInetAddresses())) {
                        if (addr instanceof java.net.Inet4Address && !addr.isLoopbackAddress()) {
                            String ip = addr.getHostAddress();
                            if (ip != null && !ip.startsWith("169.254.")) {
                                items.add(name + "=" + ip);
                            }
                        }
                    }
                }
            }
        } catch (Exception ignored) { }
        java.util.Collections.sort(items);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(items.get(i));
        }
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private LocalDevice buildMediaRendererDevice() throws Exception {
        DeviceIdentity identity = new DeviceIdentity(udn, 1800);
        DeviceType type = new UDADeviceType("MediaRenderer", 1);
        DeviceDetails details = new DeviceDetails(
            friendlyName,
            new ManufacturerDetails("ZhiBo"),
            new ModelDetails("ZhiBo Media Renderer", "ZhiBo DLNA Media Renderer", "1.0"),
            new DLNADoc[]{ new DLNADoc("DMR", DLNADoc.Version.V1_5) },
            null
        );

        AnnotationLocalServiceBinder binder = new AnnotationLocalServiceBinder();

        // 1. ConnectionManager
        LocalService<ConnectionManagerService> cmService = binder.read(ConnectionManagerService.class);
        ProtocolInfos sinkProtocols = new ProtocolInfos(
            new ProtocolInfo("http-get:*:video/mp4:*"),
            new ProtocolInfo("http-get:*:video/x-m4v:*"),
            new ProtocolInfo("http-get:*:video/x-matroska:*"),
            new ProtocolInfo("http-get:*:video/mpeg:*"),
            new ProtocolInfo("http-get:*:video/mp2t:*"),
            new ProtocolInfo("http-get:*:video/quicktime:*"),
            new ProtocolInfo("http-get:*:video/webm:*"),
            new ProtocolInfo("http-get:*:video/avi:*"),
            new ProtocolInfo("http-get:*:video/x-msvideo:*"),
            new ProtocolInfo("http-get:*:video/x-ms-wmv:*"),
            new ProtocolInfo("http-get:*:video/x-flv:*"),
            new ProtocolInfo("http-get:*:application/x-mpegURL:*"),
            new ProtocolInfo("http-get:*:audio/mpeg:*"),
            new ProtocolInfo("http-get:*:audio/mp4:*"),
            new ProtocolInfo("http-get:*:audio/aac:*"),
            new ProtocolInfo("http-get:*:audio/flac:*"),
            new ProtocolInfo("http-get:*:audio/wav:*"),
            new ProtocolInfo("http-get:*:image/jpeg:*"),
            new ProtocolInfo("http-get:*:image/png:*"),
            new ProtocolInfo("http-get:*:*:*")
        );
        cmService.setManager(new DefaultServiceManager<ConnectionManagerService>(cmService, ConnectionManagerService.class) {
            @Override protected ConnectionManagerService createServiceInstance() {
                return new ConnectionManagerService(new ProtocolInfos(), sinkProtocols);
            }
        });

        // 2. AVTransport
        LocalService<ZhiBoAVTransportService> avtService = binder.read(ZhiBoAVTransportService.class);
        final ZhiBoAVTransportService avtImpl = new ZhiBoAVTransportService();
        this.avTransportService = avtImpl;
        this.avTransportManager = new LastChangeAwareServiceManager<ZhiBoAVTransportService>(
            avtService, new AVTransportLastChangeParser()
        ) {
            @Override protected ZhiBoAVTransportService createServiceInstance() {
                return avtImpl;
            }
            @Override protected int getLockTimeoutMillis() { return 5000; }
        };
        avtService.setManager(avTransportManager);

        // 3. RenderingControl
        LocalService<ZhiBoRenderingControlService> rcService = binder.read(ZhiBoRenderingControlService.class);
        final ZhiBoRenderingControlService rcImpl = new ZhiBoRenderingControlService();
        this.renderingControlManager = new LastChangeAwareServiceManager<ZhiBoRenderingControlService>(
            rcService, new RenderingControlLastChangeParser()
        ) {
            @Override protected ZhiBoRenderingControlService createServiceInstance() {
                return rcImpl;
            }
            @Override protected int getLockTimeoutMillis() { return 5000; }
        };
        rcService.setManager(renderingControlManager);

        return new LocalDevice(identity, type, details, new LocalService[]{ cmService, avtService, rcService });
    }

    private void acquireMulticastLock() {
        try {
            WifiManager wm = (WifiManager) appContext.getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                multicastLock = wm.createMulticastLock("ZhiBoDlnaMulticast");
                multicastLock.setReferenceCounted(false);
                multicastLock.acquire();
            }
        } catch (Throwable ignored) { }
    }

    private void releaseMulticastLock() {
        try {
            if (multicastLock != null && multicastLock.isHeld()) multicastLock.release();
        } catch (Throwable ignored) { }
        multicastLock = null;
    }

    private String safeHostState() {
        String s = host.dlnaTransportState();
        if (s == null || s.isEmpty()) s = currentUri.isEmpty() ? "NO_MEDIA_PRESENT" : "STOPPED";
        if ("STOPPED".equals(s)) {
            if (!currentUri.isEmpty() && android.os.SystemClock.uptimeMillis() < playRequestedUntilMs) {
                return "TRANSITIONING";
            }
            if (currentUri.isEmpty()) return "NO_MEDIA_PRESENT";
        }
        return s;
    }

    private TransportState mapTransportState(String raw) {
        if ("PLAYING".equals(raw)) return TransportState.PLAYING;
        if ("PAUSED_PLAYBACK".equals(raw)) return TransportState.PAUSED_PLAYBACK;
        if ("TRANSITIONING".equals(raw)) return TransportState.TRANSITIONING;
        if ("NO_MEDIA_PRESENT".equals(raw)) return TransportState.NO_MEDIA_PRESENT;
        return TransportState.STOPPED;
    }

    private TransportAction[] actionsForState(TransportState ts) {
        if (ts == TransportState.PLAYING || ts == TransportState.TRANSITIONING) {
            return new TransportAction[]{ TransportAction.Pause, TransportAction.Stop, TransportAction.Seek };
        }
        if (ts == TransportState.PAUSED_PLAYBACK) {
            return new TransportAction[]{ TransportAction.Play, TransportAction.Stop, TransportAction.Seek };
        }
        if (!currentUri.isEmpty()) {
            return new TransportAction[]{ TransportAction.Play, TransportAction.Stop, TransportAction.Seek };
        }
        return new TransportAction[0];
    }

    private static String formatTime(long seconds) {
        if (seconds < 0) seconds = 0;
        return ModelUtil.toTimeString(seconds);
    }

    private static long parseTimeToMs(String target) {
        if (target == null) return -1L;
        String clean = target.trim();
        int dot = clean.indexOf('.');
        long millis = 0L;
        if (dot >= 0) {
            String frac = clean.substring(dot + 1);
            clean = clean.substring(0, dot);
            if (!frac.isEmpty()) {
                try {
                    if (frac.length() == 1) millis = Long.parseLong(frac) * 100L;
                    else if (frac.length() == 2) millis = Long.parseLong(frac) * 10L;
                    else millis = Long.parseLong(frac.substring(0, 3));
                } catch (NumberFormatException ignored) { }
            }
        }
        try {
            long sec = ModelUtil.fromTimeString(clean);
            return sec * 1000L + millis;
        } catch (RuntimeException e) {
            return -1L;
        }
    }

    private long effectiveDurationMs() {
        long d = host.dlnaDurationMs();
        return d > 0L ? d : metaDurationMs;
    }

    private long effectivePositionMs() {
        long now = android.os.SystemClock.uptimeMillis();
        long target = pendingSeekTargetMs;
        if (target >= 0L && now < pendingSeekUntilMs) {
            return target;
        }
        return Math.max(0L, host.dlnaPositionMs());
    }

    private static long extractMetaDurationMs(String metaData) {
        if (metaData == null || metaData.isEmpty()) return 0L;
        Matcher m = RES_DURATION_PATTERN.matcher(metaData);
        if (m.find()) {
            long ms = parseTimeToMs(m.group(1));
            if (ms > 0L) return ms;
        }
        return 0L;
    }

    private static String extractThumbnailUrl(String meta, String mainUri) {
        if (meta == null || meta.isEmpty()) return null;
        String lower = meta.toLowerCase(java.util.Locale.ROOT);
        int s = lower.indexOf("albumarturi");
        if (s >= 0) {
            int gt = meta.indexOf('>', s);
            int end = gt >= 0 ? lower.indexOf("</", gt + 1) : -1;
            if (gt >= 0 && end > gt + 1) {
                String candidate = meta.substring(gt + 1, end).trim()
                        .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">");
                if ((candidate.startsWith("http://") || candidate.startsWith("https://"))
                        && !candidate.equals(mainUri)) {
                    return candidate;
                }
            }
        }
        return null;
    }

    private static String extractTitle(String metaData, String fallbackUri) {
        if (metaData != null && !metaData.isEmpty()) {
            Matcher m = DC_TITLE_PATTERN.matcher(metaData);
            if (m.find()) {
                String t = m.group(1).trim();
                if (!t.isEmpty()) {
                    return t.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"");
                }
            }
        }
        if (fallbackUri != null && !fallbackUri.isEmpty()) {
            int slash = fallbackUri.lastIndexOf('/');
            if (slash >= 0 && slash + 1 < fallbackUri.length()) {
                String tail = fallbackUri.substring(slash + 1);
                int q = tail.indexOf('?');
                if (q > 0) tail = tail.substring(0, q);
                if (!tail.isEmpty()) return tail;
            }
        }
        return "DLNA 投屏";
    }

    private static URI safeUri(String s) {
        if (s == null || s.isEmpty()) return URI.create("");
        try { return URI.create(s); } catch (IllegalArgumentException e) { return URI.create(""); }
    }

    public final class ZhiBoAVTransportService extends AbstractAVTransportService {
        @Override
        public void setAVTransportURI(UnsignedIntegerFourBytes instanceId, String uri, String metaData)
                throws AVTransportException {
            if (uri == null || uri.trim().isEmpty()) {
                currentUri = "";
                startedUri = "";
                currentMetaData = "";
                currentTitle = "";
                metaDurationMs = 0L;
                pendingSeekTargetMs = -1L;
                host.onDlnaStop();
                lastPublishedState = "NO_MEDIA_PRESENT";
                lastPublishedDurationSec = 0L;
                getLastChange().setEventedValue(
                    INSTANCE_0,
                    new AVTransportVariable.AVTransportURI(URI.create("")),
                    new AVTransportVariable.AVTransportURIMetaData(""),
                    new AVTransportVariable.CurrentTrackURI(URI.create("")),
                    new AVTransportVariable.CurrentTrackMetaData(""),
                    new AVTransportVariable.NumberOfTracks(new UnsignedIntegerFourBytes(0)),
                    new AVTransportVariable.CurrentTrack(new UnsignedIntegerFourBytes(0)),
                    new AVTransportVariable.TransportState(TransportState.NO_MEDIA_PRESENT),
                    new AVTransportVariable.CurrentTransportActions(new TransportAction[0])
                );
                if (avTransportManager != null) avTransportManager.fireLastChange();
                return;
            }
            String cleanUri = uri.trim();
            String cleanMeta = metaData == null ? "" : metaData;
            String title = extractTitle(cleanMeta, cleanUri);

            String prev = host.dlnaTransportState();
            if (cleanUri.equals(currentUri) && cleanUri.equals(startedUri)
                    && ("PLAYING".equals(prev) || "TRANSITIONING".equals(prev))) {
                Log.d(TAG, "Ignoring duplicate SetAVTransportURI for active URI: " + cleanUri);
                return;
            }

            currentUri = cleanUri;
            startedUri = "";
            currentMetaData = cleanMeta;
            currentTitle = title;
            metaDurationMs = extractMetaDurationMs(cleanMeta);
            pendingSeekTargetMs = -1L;
            String initDurStr = formatTime(Math.round(metaDurationMs / 1000.0));
            boolean isImageHint = cleanMeta.contains("imageItem")
                    || cleanMeta.contains("image/")
                    || cleanUri.contains("/images/")
                    || cleanUri.contains("%2Fimages%2F");
            Log.i(TAG, "SetAVTransportURI (imgHint=" + isImageHint + "): " + cleanUri);
            if (isImageHint) {
                // Start fetching & displaying the photo immediately on SetAVTransportURI without
                // waiting for the phone's delayed Play SOAP call.
                startedUri = cleanUri;
                playRequestedUntilMs = android.os.SystemClock.uptimeMillis() + 2000L;
                host.onDlnaPlayUrl(cleanUri, currentTitle, extractThumbnailUrl(cleanMeta, cleanUri));
            }
            lastPublishedState = isImageHint ? "TRANSITIONING" : "STOPPED";
            lastPublishedDurationSec = Math.round(metaDurationMs / 1000.0);

            URI parsedUri = safeUri(cleanUri);
            getLastChange().setEventedValue(
                INSTANCE_0,
                new AVTransportVariable.AVTransportURI(parsedUri),
                new AVTransportVariable.AVTransportURIMetaData(cleanMeta),
                new AVTransportVariable.CurrentTrackURI(parsedUri),
                new AVTransportVariable.CurrentTrackMetaData(cleanMeta),
                new AVTransportVariable.NumberOfTracks(new UnsignedIntegerFourBytes(1)),
                new AVTransportVariable.CurrentTrack(new UnsignedIntegerFourBytes(1)),
                new AVTransportVariable.CurrentTrackDuration(initDurStr),
                new AVTransportVariable.CurrentMediaDuration(initDurStr),
                new AVTransportVariable.TransportState(isImageHint ? TransportState.TRANSITIONING : TransportState.STOPPED),
                new AVTransportVariable.TransportStatus(TransportStatus.OK),
                new AVTransportVariable.CurrentTransportActions(new TransportAction[]{ TransportAction.Play, TransportAction.Stop, TransportAction.Seek })
            );
            if (avTransportManager != null) avTransportManager.fireLastChange();
        }

        @Override
        public void setNextAVTransportURI(UnsignedIntegerFourBytes instanceId, String nextURI, String nextURIMetaData) {
            // Optional next-track queuing; accept silently.
        }

        @Override
        public MediaInfo getMediaInfo(UnsignedIntegerFourBytes instanceId) {
            long durSec = Math.max(0L, Math.round(effectiveDurationMs() / 1000.0));
            return new MediaInfo(
                currentUri,
                currentMetaData,
                new UnsignedIntegerFourBytes(currentUri.isEmpty() ? 0 : 1),
                formatTime(durSec),
                currentUri.isEmpty() ? StorageMedium.NONE : StorageMedium.NETWORK
            );
        }

        @Override
        public TransportInfo getTransportInfo(UnsignedIntegerFourBytes instanceId) {
            return new TransportInfo(mapTransportState(safeHostState()), TransportStatus.OK, "1");
        }

        @Override
        public PositionInfo getPositionInfo(UnsignedIntegerFourBytes instanceId) {
            long posSec = Math.max(0L, Math.round(effectivePositionMs() / 1000.0));
            long durSec = Math.max(0L, Math.round(effectiveDurationMs() / 1000.0));
            if (durSec > 0 && posSec > durSec) posSec = durSec;
            String posStr = formatTime(posSec);
            String durStr = formatTime(durSec);
            return new PositionInfo(
                currentUri.isEmpty() ? 0L : 1L,
                durStr,
                currentMetaData,
                currentUri,
                posStr,
                posStr,
                Integer.MAX_VALUE,
                Integer.MAX_VALUE
            );
        }

        @Override
        public DeviceCapabilities getDeviceCapabilities(UnsignedIntegerFourBytes instanceId) {
            return new DeviceCapabilities(new StorageMedium[]{ StorageMedium.NETWORK });
        }

        @Override
        public TransportSettings getTransportSettings(UnsignedIntegerFourBytes instanceId) {
            return new TransportSettings();
        }

        @Override
        public void play(UnsignedIntegerFourBytes instanceId, String speed) throws AVTransportException {
            if (currentUri.isEmpty()) {
                throw new AVTransportException(AVTransportErrorCode.TRANSITION_NOT_AVAILABLE, "No media URI set");
            }
            String st = host.dlnaTransportState();
            Log.i(TAG, "Play (state=" + st + "): " + currentUri);
            if (currentUri.equals(startedUri)) {
                if ("PAUSED_PLAYBACK".equals(st)) {
                    host.onDlnaResume();
                } else if ("PLAYING".equals(st) || "TRANSITIONING".equals(st)) {
                    Log.d(TAG, "Ignoring duplicate Play for active URI (" + st + "): " + currentUri);
                    return;
                } else {
                    // Covers Stop -> Play and Completed -> Replay for the same URI.
                    playRequestedUntilMs = android.os.SystemClock.uptimeMillis() + 2000L;
                    host.onDlnaPlayUrl(currentUri, currentTitle, extractThumbnailUrl(currentMetaData, currentUri));
                }
            } else {
                // Fresh SetAVTransportURI -> Play.
                startedUri = currentUri;
                playRequestedUntilMs = android.os.SystemClock.uptimeMillis() + 2000L;
                host.onDlnaPlayUrl(currentUri, currentTitle, extractThumbnailUrl(currentMetaData, currentUri));
            }
            lastPublishedState = "TRANSITIONING";
            getLastChange().setEventedValue(
                INSTANCE_0,
                new AVTransportVariable.TransportState(TransportState.TRANSITIONING),
                new AVTransportVariable.TransportPlaySpeed("1"),
                new AVTransportVariable.CurrentTransportActions(actionsForState(TransportState.PLAYING))
            );
            if (avTransportManager != null) avTransportManager.fireLastChange();
        }

        @Override
        public void pause(UnsignedIntegerFourBytes instanceId) {
            host.onDlnaPause();
            lastPublishedState = "PAUSED_PLAYBACK";
            getLastChange().setEventedValue(
                INSTANCE_0,
                new AVTransportVariable.TransportState(TransportState.PAUSED_PLAYBACK),
                new AVTransportVariable.CurrentTransportActions(actionsForState(TransportState.PAUSED_PLAYBACK))
            );
            if (avTransportManager != null) avTransportManager.fireLastChange();
        }

        @Override
        public void stop(UnsignedIntegerFourBytes instanceId) {
            startedUri = "";
            playRequestedUntilMs = 0L;
            pendingSeekTargetMs = -1L;
            host.onDlnaStop();
            lastPublishedState = "STOPPED";
            getLastChange().setEventedValue(
                INSTANCE_0,
                new AVTransportVariable.TransportState(TransportState.STOPPED),
                new AVTransportVariable.CurrentTransportActions(actionsForState(TransportState.STOPPED))
            );
            if (avTransportManager != null) avTransportManager.fireLastChange();
        }

        @Override
        public void seek(UnsignedIntegerFourBytes instanceId, String unit, String target) throws AVTransportException {
            SeekMode mode;
            try {
                mode = SeekMode.valueOrExceptionOf(unit);
            } catch (IllegalArgumentException e) {
                throw new AVTransportException(AVTransportErrorCode.SEEKMODE_NOT_SUPPORTED, "Unsupported seek mode: " + unit);
            }
            if (mode != SeekMode.REL_TIME && mode != SeekMode.ABS_TIME) {
                throw new AVTransportException(AVTransportErrorCode.SEEKMODE_NOT_SUPPORTED, "Unsupported seek mode: " + unit);
            }
            long ms = parseTimeToMs(target);
            if (ms < 0L) {
                throw new AVTransportException(AVTransportErrorCode.ILLEGAL_SEEK_TARGET, "Invalid seek target: " + target);
            }
            pendingSeekTargetMs = ms;
            pendingSeekUntilMs = android.os.SystemClock.uptimeMillis() + 800L;
            host.onDlnaSeek(ms);
        }

        @Override public void record(UnsignedIntegerFourBytes instanceId) throws AVTransportException {
            throw new AVTransportException(ErrorCode.ACTION_NOT_AUTHORIZED, "Record not supported");
        }
        @Override public void next(UnsignedIntegerFourBytes instanceId) { }
        @Override public void previous(UnsignedIntegerFourBytes instanceId) { }
        @Override public void setPlayMode(UnsignedIntegerFourBytes instanceId, String newPlayMode) { }
        @Override public void setRecordQualityMode(UnsignedIntegerFourBytes instanceId, String newRecordQualityMode) { }

        @Override
        protected TransportAction[] getCurrentTransportActions(UnsignedIntegerFourBytes instanceId) {
            return actionsForState(mapTransportState(safeHostState()));
        }

        @Override
        public UnsignedIntegerFourBytes[] getCurrentInstanceIds() {
            return new UnsignedIntegerFourBytes[]{ INSTANCE_0 };
        }
    }

    public final class ZhiBoRenderingControlService extends AbstractAudioRenderingControl {
        @Override
        public boolean getMute(UnsignedIntegerFourBytes instanceId, String channelName) throws RenderingControlException {
            getChannel(channelName);
            return currentMuted;
        }

        @Override
        public void setMute(UnsignedIntegerFourBytes instanceId, String channelName, boolean desiredMute)
                throws RenderingControlException {
            Channel ch = getChannel(channelName);
            currentMuted = desiredMute;
            host.onDlnaVolume(desiredMute ? 0 : currentVolume);
            getLastChange().setEventedValue(INSTANCE_0, new RenderingControlVariable.Mute(new ChannelMute(ch, desiredMute)));
            if (renderingControlManager != null) renderingControlManager.fireLastChange();
        }

        @Override
        public UnsignedIntegerTwoBytes getVolume(UnsignedIntegerFourBytes instanceId, String channelName)
                throws RenderingControlException {
            getChannel(channelName);
            return new UnsignedIntegerTwoBytes(currentVolume);
        }

        @Override
        public void setVolume(UnsignedIntegerFourBytes instanceId, String channelName, UnsignedIntegerTwoBytes desiredVolume)
                throws RenderingControlException {
            Channel ch = getChannel(channelName);
            int vol = desiredVolume == null ? 100 : (int) Math.max(0, Math.min(100, desiredVolume.getValue()));
            currentVolume = vol;
            if (!currentMuted) host.onDlnaVolume(vol);
            getLastChange().setEventedValue(INSTANCE_0, new RenderingControlVariable.Volume(new ChannelVolume(ch, vol)));
            if (renderingControlManager != null) renderingControlManager.fireLastChange();
        }

        @Override
        protected Channel[] getCurrentChannels() {
            return new Channel[]{ Channel.Master };
        }

        @Override
        public UnsignedIntegerFourBytes[] getCurrentInstanceIds() {
            return new UnsignedIntegerFourBytes[]{ INSTANCE_0 };
        }
    }
}
