package io.github.linghanliu.player;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.URL;
import tv.danmaku.ijk.media.player.misc.IMediaDataSource;

/**
 * Custom HTTP/Range IMediaDataSource for IjkMediaPlayer.
 * Enables IjkMediaPlayer (whose FFmpeg build only includes file://) to stream DLNA/AirPlay HTTP URLs
 * with random-access Range seeking and automatic secondary-NIC routing (e.g. eth0 when wlan0 is default).
 */
final class HttpIjkDataSource implements IMediaDataSource {
    private static final int BUFFER_BYTES = 65536;
    private static final long MAX_FORWARD_SKIP_BYTES = 131072L;

    private final Context appContext;
    private final String urlString;
    private final Network preferredNetwork;
    private HttpURLConnection connection;
    private InputStream inputStream;
    private long streamPos = -1L;
    private long totalSize = -1L;
    private volatile boolean closed;

    HttpIjkDataSource(Context context, String urlString) {
        this.appContext = context.getApplicationContext();
        this.urlString = urlString;
        this.preferredNetwork = findMatchingSecondaryNetwork(this.appContext, urlString);
    }

    @Override
    public synchronized long getSize() throws IOException {
        if (closed) return -1L;
        if (totalSize < 0L) {
            openStreamAt(0L);
        }
        return totalSize;
    }

    @Override
    public synchronized int readAt(long position, byte[] buffer, int offset, int size) throws IOException {
        if (closed) return -1;
        if (size <= 0) return 0;
        if (position < 0L) return -1;
        if (totalSize >= 0L && position >= totalSize) return -1;

        if (inputStream == null || position < streamPos || position - streamPos > MAX_FORWARD_SKIP_BYTES) {
            openStreamAt(position);
        } else if (position > streamPos) {
            long toSkip = position - streamPos;
            while (toSkip > 0L && !closed) {
                long skipped = inputStream.skip(toSkip);
                if (skipped <= 0L) {
                    int b = inputStream.read();
                    if (b < 0) {
                        openStreamAt(position);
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
        if (n > 0) {
            streamPos += n;
        }
        return n;
    }

    @Override
    public synchronized void close() {
        closed = true;
        closeCurrentStream();
    }

    private void openStreamAt(long position) throws IOException {
        closeCurrentStream();
        if (closed) throw new IOException("DataSource closed");
        URL url = new URL(urlString);
        HttpURLConnection conn = (HttpURLConnection) (preferredNetwork != null
                ? preferredNetwork.openConnection(url)
                : url.openConnection());
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(15000);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("Accept-Encoding", "identity");
        if (position > 0L) {
            conn.setRequestProperty("Range", "bytes=" + position + "-");
        }

        int code = conn.getResponseCode();
        if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
            conn.disconnect();
            throw new IOException("HTTP " + code + " for " + urlString);
        }

        if (totalSize < 0L) {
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

        InputStream in = new BufferedInputStream(conn.getInputStream(), BUFFER_BYTES);
        this.connection = conn;
        this.inputStream = in;
        this.streamPos = (code == HttpURLConnection.HTTP_PARTIAL) ? position : 0L;

        // If server ignored Range and returned 200 OK from byte 0, fast-forward to requested position.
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

    private void closeCurrentStream() {
        if (inputStream != null) {
            try { inputStream.close(); } catch (IOException ignored) { }
            inputStream = null;
        }
        if (connection != null) {
            try { connection.disconnect(); } catch (RuntimeException ignored) { }
            connection = null;
        }
        streamPos = -1L;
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
