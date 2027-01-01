package io.github.linghanliu.player;

import android.util.Log;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Lightweight LAN box-to-box TCP channel (port 48903) for multi-projector synchronized
 * calibration & blending orchestration (and future camera-based structured-light auto-blending).
 *
 * Frame format:
 *   int32 magic (0x5A425052 "ZBPR")
 *   utf   cmd ("GET" | "PUT" | "RESET" | "SCALABLE_PUT" | "SCALABLE_DEL")
 *   utf   meta (JSON patch or filename)
 *   int32 payloadLen (0 for JSON commands, >0 for raw Scalable file bytes)
 *   byte[payloadLen] payload
 * Response:
 *   int32 status (200 or error code)
 *   utf   bodyJson
 */
final class ClusterProjectionChannel implements AutoCloseable {
    private static final String TAG = "AmpProjCluster";
    static final int PORT = 48903;
    private static final int MAGIC = 0x5A425052; // "ZBPR"
    private static final int MAGIC_STREAM = 0x5A425053; // "ZBPS" (64-bit length streaming)
    private static final int MAX_PAYLOAD = 160 * 1024 * 1024;
    private static final long MAX_STREAM_PAYLOAD = 8L * 1024L * 1024L * 1024L; // 8 GB

    interface Handler {
        JsonObject onGet() throws Exception;
        JsonObject onPut(JsonObject patch) throws Exception;
        JsonObject onReset() throws Exception;
        JsonObject onUploadScalable(String filename, byte[] data) throws Exception;
        JsonObject onClearScalable() throws Exception;
        JsonObject onUploadMask(String filename, byte[] data) throws Exception;
        JsonObject onClearMask() throws Exception;
        JsonObject onSetSync(JsonObject spec) throws Exception;
        default JsonObject onMediaList() throws Exception { return new JsonObject(); }
        default JsonObject onImportMediaStream(JsonObject meta, InputStream body, long length) throws Exception {
            throw new IOException("Media sync unsupported");
        }
        default JsonObject onSyncPlaylist(JsonObject spec) throws Exception {
            throw new IOException("Playlist sync unsupported");
        }
        default JsonObject onGcUnusedMedia(JsonObject spec) throws Exception {
            return new JsonObject();
        }
        default JsonObject onHealth() throws Exception {
            return new JsonObject();
        }
    }

    private final Handler handler;
    private final ExecutorService workers = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "AMP-proj-cluster");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean closed;
    private ServerSocket serverSocket;

    ClusterProjectionChannel(Handler handler) {
        this.handler = handler;
    }

    void start() {
        Thread acceptThread = new Thread(this::acceptLoop, "AMP-proj-cluster-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    private void acceptLoop() {
        try {
            ServerSocket ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress(PORT));
            this.serverSocket = ss;
            Log.i(TAG, "Cluster projection channel listening on TCP " + PORT);
            while (!closed) {
                Socket s = ss.accept();
                workers.execute(() -> handleClient(s));
            }
        } catch (IOException e) {
            if (!closed) Log.w(TAG, "Cluster projection listener stopped: " + e.getMessage());
        }
    }

    private void handleClient(Socket sock) {
        try (Socket s = sock) {
            InetAddress remote = s.getInetAddress();
            if (!isPrivateLan(remote)) {
                Log.w(TAG, "Rejected non-LAN projection peer: " + remote);
                return;
            }
            s.setSoTimeout(30_000);
            DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 65536));
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream(), 8192));

            int magic = in.readInt();
            if (magic == MAGIC_STREAM) {
                s.setSoTimeout(120_000);
                String cmd = in.readUTF();
                String meta = in.readUTF();
                long streamLen = in.readLong();
                if (!"MEDIA_PUT_STREAM".equals(cmd) || streamLen < 0 || streamLen > MAX_STREAM_PAYLOAD) {
                    writeResponse(out, 400, errorJson("Invalid stream request."));
                    return;
                }
                try {
                    JsonObject metaObj = JsonParser.parseString(meta).getAsJsonObject();
                    BoundedInputStream bounded = new BoundedInputStream(in, streamLen);
                    JsonObject res = handler.onImportMediaStream(metaObj, bounded, streamLen);
                    bounded.drainRemainder();
                    writeResponse(out, 200, res != null ? res.toString() : "{}");
                } catch (Exception ex) {
                    writeResponse(out, 500, errorJson(ex.getMessage() != null ? ex.getMessage() : "Stream import error"));
                }
                return;
            }
            if (magic != MAGIC) return;
            String cmd = in.readUTF();
            String meta = in.readUTF();
            int payloadLen = in.readInt();
            if (payloadLen < 0 || payloadLen > MAX_PAYLOAD) {
                writeResponse(out, 413, errorJson("Payload too large."));
                return;
            }
            byte[] payload = null;
            if (payloadLen > 0) {
                payload = new byte[payloadLen];
                in.readFully(payload);
            }

            try {
                JsonObject res;
                switch (cmd) {
                    case "GET":
                        res = handler.onGet();
                        break;
                    case "PUT":
                        JsonObject patch = JsonParser.parseString(meta).getAsJsonObject();
                        res = handler.onPut(patch);
                        break;
                    case "RESET":
                        res = handler.onReset();
                        break;
                    case "SCALABLE_PUT":
                        res = handler.onUploadScalable(meta, payload != null ? payload : new byte[0]);
                        break;
                    case "SCALABLE_DEL":
                        res = handler.onClearScalable();
                        break;
                    case "MASK_PUT":
                        res = handler.onUploadMask(meta, payload != null ? payload : new byte[0]);
                        break;
                    case "MASK_DEL":
                        res = handler.onClearMask();
                        break;
                    case "SYNC_SET":
                        JsonObject spec = JsonParser.parseString(meta).getAsJsonObject();
                        res = handler.onSetSync(spec);
                        break;
                    case "MEDIA_LIST":
                        res = handler.onMediaList();
                        break;
                    case "PLAYLIST_SYNC":
                        JsonObject plSpec = JsonParser.parseString(meta).getAsJsonObject();
                        res = handler.onSyncPlaylist(plSpec);
                        break;
                    case "MEDIA_GC":
                        JsonObject gcSpec = (meta != null && !meta.isEmpty())
                                ? JsonParser.parseString(meta).getAsJsonObject() : new JsonObject();
                        res = handler.onGcUnusedMedia(gcSpec);
                        break;
                    case "HEALTH":
                        res = handler.onHealth();
                        break;
                    default:
                        writeResponse(out, 400, errorJson("Unknown command: " + cmd));
                        return;
                }
                writeResponse(out, 200, res != null ? res.toString() : "{}");
            } catch (Exception ex) {
                writeResponse(out, 500, errorJson(ex.getMessage() != null ? ex.getMessage() : "Peer error"));
            }
        } catch (IOException ignored) { }
    }

    static JsonObject callPeer(String host, String cmd, String meta, byte[] payload, int timeoutMs) throws IOException {
        if (host == null || host.trim().isEmpty()) throw new IOException("Missing peer host.");
        InetAddress addr = InetAddress.getByName(host.trim());
        if (!isPrivateLan(addr)) throw new IOException("Host is not on local private LAN: " + host);
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(addr, PORT), Math.min(timeoutMs, 3500));
            s.setSoTimeout(timeoutMs);
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream(), 65536));
            out.writeInt(MAGIC);
            out.writeUTF(cmd);
            out.writeUTF(meta != null ? meta : "");
            int len = payload != null ? payload.length : 0;
            out.writeInt(len);
            if (len > 0) out.write(payload);
            out.flush();

            DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 8192));
            int status = in.readInt();
            String body = in.readUTF();
            JsonObject json = JsonParser.parseString(body).getAsJsonObject();
            if (status < 200 || status >= 300) {
                String msg = json.has("message") ? json.get("message").getAsString() : ("Peer HTTP " + status);
                throw new IOException(msg);
            }
            return json;
        }
    }

    static JsonObject streamMediaToPeer(String host, JsonObject meta, InputStream body, long length, int timeoutMs) throws IOException {
        if (host == null || host.trim().isEmpty()) throw new IOException("Missing peer host.");
        if (length < 0 || length > MAX_STREAM_PAYLOAD) throw new IOException("Media size out of range.");
        InetAddress addr = InetAddress.getByName(host.trim());
        if (!isPrivateLan(addr)) throw new IOException("Host is not on local private LAN: " + host);
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(addr, PORT), Math.min(timeoutMs, 4000));
            s.setSoTimeout(Math.max(timeoutMs, 60_000));
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream(), 65536));
            out.writeInt(MAGIC_STREAM);
            out.writeUTF("MEDIA_PUT_STREAM");
            out.writeUTF(meta != null ? meta.toString() : "{}");
            out.writeLong(length);
            byte[] buf = new byte[65536];
            long remaining = length;
            while (remaining > 0) {
                int want = (int) Math.min(buf.length, remaining);
                int n = body.read(buf, 0, want);
                if (n < 0) throw new IOException("Unexpected EOF while streaming media to peer");
                out.write(buf, 0, n);
                remaining -= n;
            }
            out.flush();

            DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 8192));
            int status = in.readInt();
            String respBody = in.readUTF();
            JsonObject json = JsonParser.parseString(respBody).getAsJsonObject();
            if (status < 200 || status >= 300) {
                String msg = json.has("message") ? json.get("message").getAsString() : ("Peer HTTP " + status);
                throw new IOException(msg);
            }
            return json;
        }
    }

    private static final class BoundedInputStream extends InputStream {
        private final InputStream in;
        private long remaining;
        BoundedInputStream(InputStream in, long limit) { this.in = in; this.remaining = limit; }
        @Override public int read() throws IOException {
            if (remaining <= 0) return -1;
            int b = in.read();
            if (b >= 0) remaining--;
            return b;
        }
        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (remaining <= 0) return -1;
            int n = in.read(b, off, (int) Math.min(len, remaining));
            if (n > 0) remaining -= n;
            return n;
        }
        void drainRemainder() throws IOException {
            byte[] skipBuf = new byte[8192];
            while (remaining > 0) {
                int n = read(skipBuf, 0, skipBuf.length);
                if (n < 0) break;
            }
        }
    }

    static byte[] readStreamBounded(InputStream in, long maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(65536);
        byte[] buf = new byte[65536];
        long total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > maxBytes) throw new IOException("融合文件超过上限");
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static void writeResponse(DataOutputStream out, int status, String body) throws IOException {
        out.writeInt(status);
        out.writeUTF(body != null ? body : "{}");
        out.flush();
    }

    private static String errorJson(String msg) {
        JsonObject o = new JsonObject();
        o.addProperty("error", true);
        o.addProperty("message", msg);
        return o.toString();
    }

    private static boolean isPrivateLan(InetAddress addr) {
        if (!(addr instanceof Inet4Address)) return false;
        if (addr.isLoopbackAddress() || addr.isSiteLocalAddress() || addr.isLinkLocalAddress()) return true;
        byte[] b = addr.getAddress();
        int b0 = b[0] & 0xFF, b1 = b[1] & 0xFF;
        return b0 == 10 || (b0 == 172 && b1 >= 16 && b1 <= 31) || (b0 == 192 && b1 == 168);
    }

    @Override public void close() {
        closed = true;
        if (serverSocket != null) {
            try { serverSocket.close(); } catch (IOException ignored) { }
            serverSocket = null;
        }
        workers.shutdownNow();
    }
}
