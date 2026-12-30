package io.github.linghanliu.player;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.util.Log;
import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import tv.danmaku.ijk.media.player.misc.IMediaDataSource;

/**
 * Full-featured HTTP/HTTPS/HLS IMediaDataSource for IjkMediaPlayer.
 * Enables our minimal file-only libijkffmpeg.so build to play DLNA & AirPlay remote URLs:
 * - Cross-protocol HTTP <-> HTTPS 301/302/303/307/308 redirects (up to 6 hops)
 * - Random-access Range seeking for MP4 / MKV / FLV / TS
 * - Transparent HLS (.m3u8 master & media playlists, VOD & live) stitched into a continuous MPEG-TS stream
 *   with a 256KB initial probe cache so FFmpeg's avformat_find_stream_info seeks work seamlessly
 * - Automatic secondary-NIC routing (e.g. eth0 when wlan0 is default)
 */
final class HttpIjkDataSource implements IMediaDataSource {
    private static final String TAG = "AmpHttpIjk";
    private static final String USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36";
    private static final int BUFFER_BYTES = 262144;
    private static final long MAX_FORWARD_SKIP_BYTES = 262144L;
    private static final int PROBE_CACHE_LIMIT = 262144;

    private final Context appContext;
    private final String originalUrl;
    private String resolvedUrl;
    private Network preferredNetwork;
    private HttpURLConnection connection;
    private InputStream inputStream;
    private long streamPos = -1L;
    private long totalSize = -1L;
    private boolean initialized = false;
    private volatile boolean closed = false;

    // HLS (.m3u8) streaming state
    private boolean hlsMode = false;
    private String hlsPlaylistUrl = null;
    private boolean hlsEnded = false;
    private final List<String> hlsSegments = new ArrayList<>();
    private final Set<String> hlsSeen = new HashSet<>();
    private int hlsSegIdx = 0;
    private long hlsVirtualPos = 0L;
    private final ByteArrayOutputStream probeCache = new ByteArrayOutputStream(65536);

    HttpIjkDataSource(Context context, String urlString) {
        this.appContext = context.getApplicationContext();
        this.originalUrl = urlString;
        this.resolvedUrl = urlString;
        this.preferredNetwork = findMatchingSecondaryNetwork(this.appContext, urlString);
    }

    @Override
    public synchronized long getSize() throws IOException {
        if (closed) return -1L;
        ensureInitialized();
        return hlsMode ? -1L : totalSize;
    }

    @Override
    public synchronized int readAt(long position, byte[] buffer, int offset, int size) throws IOException {
        if (closed) return -1;
        if (size <= 0) return 0;
        if (position < 0L) return -1;
        ensureInitialized();
        if (hlsMode) {
            return readHlsAt(position, buffer, offset, size);
        }
        return readDirectAt(position, buffer, offset, size);
    }

    @Override
    public synchronized void close() {
        closed = true;
        closeCurrentStream();
    }

    static final class RemoteImageBytes {
        final byte[] bytes;
        final String mime;
        final boolean fromCache;
        final long downloadMs;
        RemoteImageBytes(byte[] bytes, String mime, boolean fromCache, long downloadMs) {
            this.bytes = bytes;
            this.mime = mime;
            this.fromCache = fromCache;
            this.downloadMs = downloadMs;
        }
    }

    private static final int IMAGE_CACHE_MAX_ENTRIES = 4;
    private static final long IMAGE_CACHE_MAX_BYTES = 16L * 1024L * 1024L;
    private static final LinkedHashMap<String, RemoteImageBytes> IMAGE_CACHE =
            new LinkedHashMap<>(8, 0.75f, true);
    private static long imageCacheBytes = 0L;

    private static synchronized RemoteImageBytes getCachedImage(String url) {
        RemoteImageBytes hit = IMAGE_CACHE.get(url);
        return hit == null ? null : new RemoteImageBytes(hit.bytes, hit.mime, true, 0L);
    }

    private static synchronized void putCachedImage(String url, byte[] bytes, String mime) {
        if (bytes == null || bytes.length == 0 || bytes.length > 12 * 1024 * 1024) return;
        RemoteImageBytes prev = IMAGE_CACHE.remove(url);
        if (prev != null) imageCacheBytes -= prev.bytes.length;
        while ((IMAGE_CACHE.size() >= IMAGE_CACHE_MAX_ENTRIES || imageCacheBytes + bytes.length > IMAGE_CACHE_MAX_BYTES)
                && !IMAGE_CACHE.isEmpty()) {
            Iterator<Map.Entry<String, RemoteImageBytes>> it = IMAGE_CACHE.entrySet().iterator();
            Map.Entry<String, RemoteImageBytes> oldest = it.next();
            imageCacheBytes -= oldest.getValue().bytes.length;
            it.remove();
        }
        IMAGE_CACHE.put(url, new RemoteImageBytes(bytes, mime, true, 0L));
        imageCacheBytes += bytes.length;
    }

    /**
     * Probes the remote URL; if the server returns an image/* Content-Type (e.g. phone gallery DLNA photo),
     * downloads it directly into RAM (zero disk I/O, 128KB buffer, instant cancellation, LRU cache) and returns it.
     * Returns null for video/audio/HLS or if cancelled.
     */
    static RemoteImageBytes downloadImageBytes(Context context, String urlString,
            AtomicReference<HttpURLConnection> activeConn, BooleanSupplier cancelled) {
        RemoteImageBytes cached = getCachedImage(urlString);
        if (cached != null) {
            return cached;
        }
        if (cancelled != null && cancelled.getAsBoolean()) return null;
        long t0 = android.os.SystemClock.uptimeMillis();
        HttpURLConnection conn = null;
        try {
            HttpIjkDataSource tmp = new HttpIjkDataSource(context, urlString);
            // Zero-waste probe: request first 256KB with Range. If server returns 206, fetch remainder in parallel;
            // if server ignores Range and returns 200, read straight from this connection with zero extra round-trip.
            final int probeBytes = 262144;
            conn = tmp.openRangeWithRedirects(urlString, 0L, probeBytes - 1L);
            if (activeConn != null) activeConn.set(conn);
            if (cancelled != null && cancelled.getAsBoolean()) return null;

            String ct = conn.getContentType();
            String ctLower = ct == null ? "" : ct.toLowerCase(Locale.ROOT);
            int semi = ctLower.indexOf(';');
            if (semi >= 0) ctLower = ctLower.substring(0, semi).trim();
            if (!ctLower.startsWith("image/")) {
                return null;
            }
            int code = conn.getResponseCode();
            long totalLen = parseTotalLengthFromRange(conn);
            if (code == HttpURLConnection.HTTP_PARTIAL && totalLen > probeBytes && totalLen <= 32L * 1024L * 1024L) {
                final int totalInt = (int) totalLen;
                final byte[] out = new byte[totalInt];
                int firstRead = 0;
                try (InputStream in = new BufferedInputStream(conn.getInputStream(), 131072)) {
                    while (firstRead < totalInt) {
                        if (cancelled != null && cancelled.getAsBoolean()) return null;
                        int n = in.read(out, firstRead, totalInt - firstRead);
                        if (n < 0) break;
                        firstRead += n;
                    }
                } finally {
                    if (activeConn != null) activeConn.compareAndSet(conn, null);
                    try { conn.disconnect(); } catch (RuntimeException ignored) { }
                    conn = null;
                }
                if (cancelled != null && cancelled.getAsBoolean()) return null;
                if (firstRead < totalInt) {
                    int remaining = totalInt - firstRead;
                    int threads = Math.min(4, Math.max(1, (remaining + 262143) / 262144));
                    int chunkSize = (remaining + threads - 1) / threads;
                    final String finalUrl = tmp.resolvedUrl != null ? tmp.resolvedUrl : urlString;
                    final java.util.concurrent.atomic.AtomicBoolean failed = new java.util.concurrent.atomic.AtomicBoolean(false);
                    final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(threads);
                    final List<HttpURLConnection> chunkConns = java.util.Collections.synchronizedList(new ArrayList<>(threads));
                    for (int i = 0; i < threads; i++) {
                        final int start = firstRead + i * chunkSize;
                        final int end = Math.min(totalInt - 1, start + chunkSize - 1);
                        if (start > end) { latch.countDown(); continue; }
                        Thread worker = new Thread(() -> {
                            HttpURLConnection cConn = null;
                            try {
                                if (failed.get() || (cancelled != null && cancelled.getAsBoolean())) return;
                                HttpIjkDataSource wTmp = new HttpIjkDataSource(context, finalUrl);
                                cConn = wTmp.openRangeWithRedirects(finalUrl, start, end);
                                chunkConns.add(cConn);
                                if (cConn.getResponseCode() != HttpURLConnection.HTTP_PARTIAL) {
                                    failed.set(true);
                                    return;
                                }
                                int pos = start;
                                int target = end - start + 1;
                                try (InputStream cin = new BufferedInputStream(cConn.getInputStream(), 131072)) {
                                    while (pos - start < target) {
                                        if (failed.get() || (cancelled != null && cancelled.getAsBoolean())) return;
                                        int n = cin.read(out, pos, target - (pos - start));
                                        if (n < 0) break;
                                        pos += n;
                                    }
                                }
                                if (pos - start < target) failed.set(true);
                            } catch (Throwable ignored) {
                                failed.set(true);
                            } finally {
                                if (cConn != null) {
                                    chunkConns.remove(cConn);
                                    try { cConn.disconnect(); } catch (RuntimeException ignored) { }
                                }
                                latch.countDown();
                            }
                        }, "AMP-dlna-chunk-" + i);
                        worker.start();
                    }
                    while (!latch.await(50, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                        if (cancelled != null && cancelled.getAsBoolean()) {
                            failed.set(true);
                            synchronized (chunkConns) {
                                for (HttpURLConnection cc : chunkConns) {
                                    try { cc.disconnect(); } catch (RuntimeException ignored) { }
                                }
                            }
                            return null;
                        }
                    }
                    if (!failed.get() && (cancelled == null || !cancelled.getAsBoolean())) {
                        long dlMs = android.os.SystemClock.uptimeMillis() - t0;
                        Log.i(TAG, "DLNA parallel Range photo download: " + (totalInt / 1024) + "KB in "
                                + dlMs + "ms (" + (threads + 1) + " chunks)");
                        putCachedImage(urlString, out, ctLower);
                        return new RemoteImageBytes(out, ctLower, false, dlMs);
                    }
                    // If parallel chunking failed (server quirk), fall through to single-stream GET below
                    conn = tmp.openWithRedirects(urlString, 0L);
                    if (activeConn != null) activeConn.set(conn);
                } else {
                    long dlMs = android.os.SystemClock.uptimeMillis() - t0;
                    putCachedImage(urlString, out, ctLower);
                    return new RemoteImageBytes(out, ctLower, false, dlMs);
                }
            }
            long cl = conn.getContentLengthLong();
            int initCap = (cl > 0 && cl <= 32L * 1024L * 1024L) ? (int) cl : 262144;
            ByteArrayOutputStream baos = new ByteArrayOutputStream(initCap);
            try (InputStream in = new BufferedInputStream(conn.getInputStream(), 131072)) {
                byte[] buf = new byte[131072];
                long total = 0L;
                int n;
                while ((n = in.read(buf)) != -1) {
                    if (cancelled != null && cancelled.getAsBoolean()) {
                        return null;
                    }
                    total += n;
                    if (total > 32L * 1024L * 1024L) throw new IOException("Remote image too large");
                    baos.write(buf, 0, n);
                }
            }
            if (cancelled != null && cancelled.getAsBoolean()) return null;
            byte[] data = baos.toByteArray();
            if (data.length > 0) {
                long dlMs = android.os.SystemClock.uptimeMillis() - t0;
                putCachedImage(urlString, data, ctLower);
                return new RemoteImageBytes(data, ctLower, false, dlMs);
            }
        } catch (Throwable t) {
            if (cancelled == null || !cancelled.getAsBoolean()) {
                Log.d(TAG, "Remote image probe skipped for " + urlString + ": " + t.getMessage());
            }
        } finally {
            if (activeConn != null && conn != null) activeConn.compareAndSet(conn, null);
            if (conn != null) try { conn.disconnect(); } catch (RuntimeException ignored) { }
        }
        return null;
    }

    private void ensureInitialized() throws IOException {
        if (initialized) return;
        initialized = true;
        Log.i(TAG, "Opening remote URL for IjkPlayer: " + originalUrl);

        HttpURLConnection conn = openWithRedirects(originalUrl, 0L);
        String finalUrl = conn.getURL().toString();
        this.resolvedUrl = finalUrl;
        this.preferredNetwork = findMatchingSecondaryNetwork(appContext, finalUrl);

        String ct = conn.getContentType();
        String ctLower = ct == null ? "" : ct.toLowerCase(Locale.ROOT);
        String urlLower = finalUrl.toLowerCase(Locale.ROOT);
        boolean looksLikeM3u8 = urlLower.contains(".m3u8")
                || ctLower.contains("mpegurl")
                || ctLower.contains("m3u8");

        InputStream rawIn = new BufferedInputStream(conn.getInputStream(), BUFFER_BYTES);
        if (!looksLikeM3u8) {
            rawIn.mark(16);
            byte[] head = new byte[7];
            int r = rawIn.read(head);
            rawIn.reset();
            if (r == 7 && new String(head, StandardCharsets.US_ASCII).equals("#EXTM3U")) {
                looksLikeM3u8 = true;
            }
        }

        if (looksLikeM3u8) {
            String playlistText = readAllText(rawIn);
            try { rawIn.close(); } catch (IOException ignored) { }
            conn.disconnect();
            hlsMode = true;
            totalSize = -1L;
            initHlsPlaylist(finalUrl, playlistText);
            Log.i(TAG, "Initialized HLS (.m3u8) for IjkPlayer: segments=" + hlsSegments.size()
                    + " ended=" + hlsEnded + " url=" + hlsPlaylistUrl);
        } else {
            hlsMode = false;
            parseContentLength(conn, conn.getResponseCode(), 0L);
            this.connection = conn;
            this.inputStream = rawIn;
            this.streamPos = 0L;
            Log.i(TAG, "Initialized direct stream for IjkPlayer: size=" + totalSize
                    + " ct=" + ct + " url=" + finalUrl);
        }
    }

    private int readDirectAt(long position, byte[] buffer, int offset, int size) throws IOException {
        if (totalSize >= 0L && position >= totalSize) return -1;
        if (inputStream == null || position < streamPos || position - streamPos > MAX_FORWARD_SKIP_BYTES) {
            openDirectStreamAt(position);
        } else if (position > streamPos) {
            long toSkip = position - streamPos;
            while (toSkip > 0L && !closed) {
                long skipped = inputStream.skip(toSkip);
                if (skipped <= 0L) {
                    int b = inputStream.read();
                    if (b < 0) {
                        openDirectStreamAt(position);
                        break;
                    }
                    skipped = 1L;
                }
                streamPos += skipped;
                toSkip -= skipped;
            }
        }
        if (closed || inputStream == null) return -1;
        int n = inputStream.read(buffer, offset, size);
        if (n > 0) streamPos += n;
        return n;
    }

    private void openDirectStreamAt(long position) throws IOException {
        closeCurrentStream();
        if (closed) throw new IOException("DataSource closed");
        HttpURLConnection conn = openWithRedirects(resolvedUrl, position);
        int code = conn.getResponseCode();
        parseContentLength(conn, code, position);
        InputStream in = new BufferedInputStream(conn.getInputStream(), BUFFER_BYTES);
        this.connection = conn;
        this.inputStream = in;
        this.streamPos = (code == HttpURLConnection.HTTP_PARTIAL) ? position : 0L;
        if (this.streamPos < position) {
            long toSkip = position - this.streamPos;
            while (toSkip > 0L && !closed) {
                long skipped = in.skip(toSkip);
                if (skipped <= 0L) {
                    if (in.read() < 0) break;
                    skipped = 1L;
                }
                this.streamPos += skipped;
                toSkip -= skipped;
            }
        }
    }

    private void initHlsPlaylist(String baseUrl, String text) throws IOException {
        hlsPlaylistUrl = baseUrl;
        String variantUrl = pickBestVariantUrl(baseUrl, text);
        if (variantUrl != null) {
            HttpURLConnection vConn = openWithRedirects(variantUrl, 0L);
            String vFinal = vConn.getURL().toString();
            String vText;
            try (InputStream vin = vConn.getInputStream()) {
                vText = readAllText(vin);
            } finally {
                vConn.disconnect();
            }
            hlsPlaylistUrl = vFinal;
            parseMediaSegments(vFinal, vText);
        } else {
            parseMediaSegments(baseUrl, text);
        }
        if (hlsSegments.isEmpty()) {
            throw new IOException("Empty HLS playlist: " + hlsPlaylistUrl);
        }
    }

    private static String pickBestVariantUrl(String baseUrl, String text) {
        String bestUrl = null;
        long bestBw = -1L;
        long pendingBw = -1L;
        for (String raw : text.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                pendingBw = 0L;
                int bwIdx = line.indexOf("BANDWIDTH=");
                if (bwIdx >= 0) {
                    int start = bwIdx + 10;
                    int end = start;
                    while (end < line.length() && Character.isDigit(line.charAt(end))) end++;
                    try { pendingBw = Long.parseLong(line.substring(start, end)); } catch (NumberFormatException ignored) { }
                }
            } else if (!line.startsWith("#") && pendingBw >= 0L) {
                try {
                    String resolved = new URL(new URL(baseUrl), line).toString();
                    if (pendingBw > bestBw) {
                        bestBw = pendingBw;
                        bestUrl = resolved;
                    }
                } catch (Exception ignored) { }
                pendingBw = -1L;
            }
        }
        return bestUrl;
    }

    private void parseMediaSegments(String baseUrl, String text) {
        if (text.contains("#EXT-X-ENDLIST")) hlsEnded = true;
        URL base;
        try { base = new URL(baseUrl); } catch (Exception e) { return; }
        for (String raw : text.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            try {
                String segUrl = new URL(base, line).toString();
                if (hlsSeen.add(segUrl)) {
                    hlsSegments.add(segUrl);
                }
            } catch (Exception ignored) { }
        }
    }

    private int readHlsAt(long position, byte[] buffer, int offset, int size) throws IOException {
        byte[] cached = probeCache.toByteArray();
        if (position < cached.length) {
            int avail = (int) Math.min(size, cached.length - position);
            System.arraycopy(cached, (int) position, buffer, offset, avail);
            return avail;
        }
        while (!closed) {
            if (inputStream == null) {
                if (!openNextHlsSegment()) return -1;
            }
            int n = inputStream.read(buffer, offset, size);
            if (n > 0) {
                if (probeCache.size() < PROBE_CACHE_LIMIT && hlsVirtualPos == probeCache.size()) {
                    int toCache = Math.min(n, PROBE_CACHE_LIMIT - probeCache.size());
                    probeCache.write(buffer, offset, toCache);
                }
                hlsVirtualPos += n;
                return n;
            }
            closeCurrentStream();
        }
        return -1;
    }

    private boolean openNextHlsSegment() throws IOException {
        if (hlsSegIdx >= hlsSegments.size()) {
            if (hlsEnded || hlsPlaylistUrl == null) return false;
            // Live HLS playlist refresh
            for (int attempt = 0; attempt < 4 && !closed; attempt++) {
                try { Thread.sleep(attempt == 0 ? 500L : 1000L); } catch (InterruptedException e) { return false; }
                try {
                    HttpURLConnection c = openWithRedirects(hlsPlaylistUrl, 0L);
                    String txt;
                    try (InputStream in = c.getInputStream()) { txt = readAllText(in); }
                    finally { c.disconnect(); }
                    parseMediaSegments(hlsPlaylistUrl, txt);
                    if (hlsSegIdx < hlsSegments.size()) break;
                } catch (IOException ignored) { }
            }
            if (hlsSegIdx >= hlsSegments.size()) return false;
        }
        String segUrl = hlsSegments.get(hlsSegIdx++);
        HttpURLConnection conn = openWithRedirects(segUrl, 0L);
        this.connection = conn;
        this.inputStream = new BufferedInputStream(conn.getInputStream(), BUFFER_BYTES);
        return true;
    }

    private static long parseTotalLengthFromRange(HttpURLConnection conn) {
        String cr = conn.getHeaderField("Content-Range");
        if (cr != null) {
            int slash = cr.lastIndexOf('/');
            if (slash >= 0 && slash + 1 < cr.length()) {
                try {
                    long parsed = Long.parseLong(cr.substring(slash + 1).trim());
                    if (parsed > 0L) return parsed;
                } catch (NumberFormatException ignored) { }
            }
        }
        return -1L;
    }

    private HttpURLConnection openWithRedirects(String startUrl, long rangeStart) throws IOException {
        return openRangeWithRedirects(startUrl, rangeStart, -1L);
    }

    private HttpURLConnection openRangeWithRedirects(String startUrl, long rangeStart, long rangeEnd) throws IOException {
        String current = startUrl;
        for (int hop = 0; hop < 6; hop++) {
            URL url = new URL(current);
            Network net = findMatchingSecondaryNetwork(appContext, current);
            HttpURLConnection conn = (HttpURLConnection) (net != null ? net.openConnection(url) : url.openConnection());
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(15000);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestProperty("User-Agent", USER_AGENT);
            conn.setRequestProperty("Accept-Encoding", "identity");
            if (rangeStart >= 0L && rangeEnd >= rangeStart) {
                conn.setRequestProperty("Range", "bytes=" + rangeStart + "-" + rangeEnd);
            } else if (rangeStart > 0L) {
                conn.setRequestProperty("Range", "bytes=" + rangeStart + "-");
            }
            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_MOVED_PERM
                    || code == HttpURLConnection.HTTP_MOVED_TEMP
                    || code == HttpURLConnection.HTTP_SEE_OTHER
                    || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.isEmpty()) {
                    throw new IOException("HTTP " + code + " without Location for " + current);
                }
                current = new URL(url, loc).toString();
                continue;
            }
            if (code == 416 && rangeStart == 0L && rangeEnd >= 0L) {
                // File is smaller than the initial Range probe window; retry cleanly as a plain GET.
                conn.disconnect();
                rangeEnd = -1L;
                continue;
            }
            if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
                conn.disconnect();
                Log.w(TAG, "HTTP " + code + " for " + current);
                throw new IOException("HTTP " + code + " for " + current);
            }
            this.resolvedUrl = current;
            return conn;
        }
        throw new IOException("Too many redirects for " + startUrl);
    }

    private void parseContentLength(HttpURLConnection conn, int code, long position) {
        if (totalSize >= 0L) return;
        String contentRange = conn.getHeaderField("Content-Range");
        if (contentRange != null) {
            int slash = contentRange.lastIndexOf('/');
            if (slash >= 0 && slash + 1 < contentRange.length()) {
                try {
                    long parsed = Long.parseLong(contentRange.substring(slash + 1).trim());
                    if (parsed > 0L) totalSize = parsed;
                } catch (NumberFormatException ignored) { }
            }
        }
        if (totalSize < 0L) {
            long cl = conn.getContentLengthLong();
            if (cl > 0L) totalSize = (code == HttpURLConnection.HTTP_PARTIAL) ? (position + cl) : cl;
        }
    }

    private static String readAllText(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        String line;
        while ((line = br.readLine()) != null) {
            sb.append(line).append('\n');
        }
        return sb.toString();
    }

    private void closeCurrentStream() {
        final InputStream oldIn = inputStream;
        final HttpURLConnection oldConn = connection;
        inputStream = null;
        connection = null;
        streamPos = -1L;
        if (oldIn != null || oldConn != null) {
            Runnable closer = () -> {
                if (oldConn != null) {
                    try { oldConn.disconnect(); } catch (RuntimeException ignored) { }
                }
                if (oldIn != null) {
                    try { oldIn.close(); } catch (IOException | RuntimeException ignored) { }
                }
            };
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                new Thread(closer, "AMP-http-close").start();
            } else {
                closer.run();
            }
        }
    }

    private static Network findMatchingSecondaryNetwork(Context context, String url) {
        try {
            String host = URI.create(url).getHost();
            if (host == null || host.isEmpty()) return null;
            InetAddress addr = InetAddress.getByName(host);
            if (!(addr instanceof Inet4Address)) return null;
            byte[] targetBytes = addr.getAddress();
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return null;
            Network active = cm.getActiveNetwork();
            if (active != null && matchesSubnet(cm.getLinkProperties(active), targetBytes)) {
                return null;
            }
            for (Network net : cm.getAllNetworks()) {
                if (net.equals(active)) continue;
                LinkProperties lp = cm.getLinkProperties(net);
                if (matchesSubnet(lp, targetBytes)) {
                    return net;
                }
            }
        } catch (Throwable ignored) { }
        return null;
    }

    private static boolean matchesSubnet(LinkProperties lp, byte[] targetIpv4) {
        if (lp == null) return false;
        for (LinkAddress la : lp.getLinkAddresses()) {
            InetAddress a = la.getAddress();
            if (!(a instanceof Inet4Address)) continue;
            byte[] netBytes = a.getAddress();
            int prefix = la.getPrefixLength();
            if (prefix <= 0 || prefix > 32) continue;
            int mask = (int) (0xFFFFFFFFL << (32 - prefix));
            if ((toInt(netBytes) & mask) == (toInt(targetIpv4) & mask)) return true;
        }
        return false;
    }

    private static int toInt(byte[] b) {
        return ((b[0] & 0xFF) << 24) | ((b[1] & 0xFF) << 16) | ((b[2] & 0xFF) << 8) | (b[3] & 0xFF);
    }
}
