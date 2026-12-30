package io.github.linghanliu.player;

import android.util.Log;
import android.view.Surface;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Pure-Java Wi-Fi Display (Miracast) RTSP M1-M7 Sink + zero-copy RTP/MPEG-TS hardware video decoder.
 * Connects to the Android/Windows WFD RTSP server (TCP port 7236), negotiates 1080p60 H.264,
 * strips 12-byte RTP headers, and feeds 188-byte MPEG-TS packets directly into MiracastTsDecoder.
 */
final class MiracastRtspSink implements AutoCloseable {
    private static final String TAG = "AmpMiracastRtsp";
    static final int LOCAL_RTP_PORT = 19000;
    private static final byte[] RTP_DISCONTINUITY = new byte[0];

    interface Callback {
        void onStreamReady();
        void onVideoSize(int width, int height);
        Surface acquireSurface();
        void onSessionEnded(String reason);
    }

    private final String sourceIp;
    private final int sourcePort;
    private final Callback callback;
    private final Object rtspWriteLock = new Object();
    private volatile boolean running;
    private volatile boolean teardownRequested;
    private Socket rtspSocket;
    private volatile OutputStream rtspOut;
    private DatagramSocket rtpSocket;
    private MiracastTsDecoder decoder;
    private final ArrayBlockingQueue<byte[]> tsQueue = new ArrayBlockingQueue<>(1024);
    private Thread rtspThread;
    private Thread rtpThread;
    private Thread decThread;
    private int cseq = 1;
    private String presentationUrl = "rtsp://localhost/wfd1.0/streamid=0";
    private String sessionId = "";
    private volatile boolean playSent;
    private volatile long lastIdrReqMs = 0L;

    MiracastRtspSink(String sourceIp, int sourcePort, Callback callback) {
        this.sourceIp = sourceIp;
        this.sourcePort = sourcePort > 0 ? sourcePort : 7236;
        this.callback = callback;
    }

    void start() {
        if (running) return;
        running = true;
        decoder = new MiracastTsDecoder(new MiracastTsDecoder.SurfaceProvider() {
            @Override public Surface acquireSurface() { return callback.acquireSurface(); }
            @Override public void onVideoSize(int width, int height) { callback.onVideoSize(width, height); }
            @Override public void onPacketLoss() { requestIdrIfNeeded(1); }
        });
        decThread = new Thread(this::runDecoderLoop, "AMP-wfd-dec");
        decThread.setPriority(Thread.MAX_PRIORITY - 1);
        decThread.setDaemon(true);
        decThread.start();
        rtpThread = new Thread(this::runRtpBridge, "AMP-wfd-rtp");
        rtpThread.setPriority(Thread.MAX_PRIORITY);
        rtpThread.setDaemon(true);
        rtpThread.start();
        rtspThread = new Thread(this::runRtsp, "AMP-wfd-rtsp");
        rtspThread.setDaemon(true);
        rtspThread.start();
    }

    void attachSurface(Surface surface) {
        MiracastTsDecoder dec = decoder;
        if (dec != null) {
            dec.attachSurface(surface);
        }
        if (surface != null && surface.isValid() && running && playSent) {
            Thread idrKick = new Thread(() -> {
                lastIdrReqMs = 0L;
                requestIdrIfNeeded(0);
            }, "AMP-wfd-idr-swap");
            idrKick.setDaemon(true);
            idrKick.start();
        }
    }

    void stop() {
        running = false;
        rtspOut = null;
        tsQueue.clear();
        closeQuietly(rtspSocket);
        closeQuietly(rtpSocket);
        closeQuietly(decoder);
        rtspSocket = null;
        rtpSocket = null;
        decoder = null;
    }

    @Override public void close() { stop(); }

    private void runRtpBridge() {
        try {
            DatagramSocket inSock = new DatagramSocket(null);
            inSock.setReuseAddress(true);
            inSock.setReceiveBufferSize(4 * 1024 * 1024);
            inSock.bind(new InetSocketAddress(LOCAL_RTP_PORT));
            rtpSocket = inSock;

            byte[] buf = new byte[4096];
            DatagramPacket pkt = new DatagramPacket(buf, buf.length);
            long packets = 0;
            int lastRtpSeq = -1;
            while (running) {
                inSock.receive(pkt);
                int len = pkt.getLength();
                if (len <= 12) continue;
                int rtpSeq = ((buf[2] & 0xFF) << 8) | (buf[3] & 0xFF);
                if (lastRtpSeq >= 0) {
                    int delta = (rtpSeq - lastRtpSeq) & 0xFFFF;
                    if (delta == 0 || delta > 32768) {
                        // Duplicate or out-of-order RTP packet: drop so we never corrupt TS/PES
                        continue;
                    }
                    if (delta > 1) {
                        // Inject exact in-stream discontinuity sentinel (immune to TS CC mod-16 wrap)
                        if (!tsQueue.offer(RTP_DISCONTINUITY)) {
                            tsQueue.poll();
                            tsQueue.offer(RTP_DISCONTINUITY);
                        }
                        requestIdrIfNeeded(delta - 1);
                    }
                }
                lastRtpSeq = rtpSeq;
                int cc = buf[0] & 0x0F;
                boolean ext = (buf[0] & 0x10) != 0;
                int offset = 12 + cc * 4;
                if (ext && offset + 4 <= len) {
                    int extWords = ((buf[offset + 2] & 0xFF) << 8) | (buf[offset + 3] & 0xFF);
                    offset += 4 + extWords * 4;
                }
                if (offset >= len) continue;
                while (offset < len && buf[offset] != 0x47) offset++;
                int tsLen = len - offset;
                if (tsLen >= 188) {
                    byte[] copy = new byte[tsLen];
                    System.arraycopy(buf, offset, copy, 0, tsLen);
                    if (!tsQueue.offer(copy)) {
                        tsQueue.poll();
                        tsQueue.offer(copy);
                    }
                    packets++;
                    if (packets == 1) {
                        Log.i(TAG, "First Miracast RTP/MPEG-TS packet received (" + tsLen + "B)");
                    }
                }
            }
        } catch (IOException e) {
            if (running) Log.w(TAG, "RTP receiver stopped: " + e.getMessage());
        }
    }

    private void runDecoderLoop() {
        try {
            while (running) {
                byte[] pkt = tsQueue.poll(100, TimeUnit.MILLISECONDS);
                if (pkt == null) continue;
                MiracastTsDecoder dec = decoder;
                if (dec != null) {
                    if (pkt.length == 0) {
                        dec.onDiscontinuity();
                    } else {
                        dec.feedTs(pkt, 0, pkt.length);
                    }
                }
            }
        } catch (InterruptedException ignored) {
        }
    }

    private void runRtsp() {
        String endReason = "Disconnected";
        try {
            Socket sock = null;
            IOException lastErr = null;
            for (int attempt = 0; attempt < 10 && running; attempt++) {
                try {
                    Socket candidate = new Socket();
                    candidate.connect(new InetSocketAddress(sourceIp, sourcePort), 2500);
                    candidate.setTcpNoDelay(true);
                    candidate.setSoTimeout(70_000);
                    sock = candidate;
                    break;
                } catch (IOException e) {
                    lastErr = e;
                    try { Thread.sleep(400L); } catch (InterruptedException ie) { return; }
                }
            }
            if (sock == null) {
                throw lastErr != null ? lastErr : new IOException("Could not connect to WFD source " + sourceIp + ":" + sourcePort);
            }
            rtspSocket = sock;
            Log.i(TAG, "Connected to Miracast Source RTSP " + sourceIp + ":" + sourcePort);

            BufferedInputStream in = new BufferedInputStream(sock.getInputStream());
            OutputStream out = sock.getOutputStream();
            rtspOut = out;

            while (running) {
                RtspMessage msg = readMessage(in);
                if (msg == null) {
                    endReason = "Source closed RTSP connection";
                    break;
                }
                Log.d(TAG, "RTSP << " + msg.startLine);
                if (msg.startLine.startsWith("RTSP/1.0")) {
                    handleResponse(msg, out);
                } else {
                    handleRequest(msg, out);
                }
            }
        } catch (IOException e) {
            endReason = e.getMessage() != null ? e.getMessage() : "RTSP error";
            if (running) Log.w(TAG, "Miracast RTSP ended: " + endReason);
        } finally {
            boolean shouldNotify = running || teardownRequested;
            String reason = teardownRequested ? "Source TEARDOWN" : endReason;
            stop();
            if (shouldNotify) callback.onSessionEnded(reason);
        }
    }

    private void handleRequest(RtspMessage req, OutputStream out) throws IOException {
        String[] parts = req.startLine.split(" ");
        String method = parts.length > 0 ? parts[0] : "";
        String reqCseq = req.header("CSeq");
        if (reqCseq == null) reqCseq = "1";

        if ("OPTIONS".equals(method)) {
            // M1 response -> immediately send M2 OPTIONS to source
            sendRaw(out, "RTSP/1.0 200 OK\r\n"
                + "CSeq: " + reqCseq + "\r\n"
                + "Public: org.wfa.wfd1.0, SETUP, TEARDOWN, PLAY, PAUSE, GET_PARAMETER, SET_PARAMETER\r\n\r\n");
            sendRaw(out, "OPTIONS * RTSP/1.0\r\n"
                + "CSeq: " + (cseq++) + "\r\n"
                + "Require: org.wfa.wfd1.0\r\n\r\n");
        } else if ("GET_PARAMETER".equals(method)) {
            // M3 capability query or M16 keepalive
            StringBuilder body = new StringBuilder();
            String reqBody = req.body == null ? "" : req.body;
            if (!reqBody.trim().isEmpty()) {
                Log.i(TAG, "RTSP M3 GET_PARAMETER req:\n" + reqBody.trim());
            }
            if (reqBody.contains("wfd_video_formats")) {
                // Native 0x38 = CEA bit 7 (1920x1080p60 progressive!), CEA-only 16:9 modes up to 1080p60.
                // Windows sources default to Baseline (01) when offered 03; advertise Constrained High Profile (02)
                // for Windows (detected via microsoft_* M3 keys) to dramatically reduce fast-motion macroblocking.
                String profileHex = reqBody.contains("microsoft_") ? "02" : "03";
                body.append("wfd_video_formats: 38 00 ").append(profileHex)
                    .append(" 08 0001ffff 00000000 00000000 00 0000 0000 00 none none\r\n");
            }
            if (reqBody.contains("wfd_audio_codecs")) {
                body.append("wfd_audio_codecs: LPCM 00000003 00, AAC 00000001 00\r\n");
            }
            if (reqBody.contains("wfd_3d_video_formats")) {
                body.append("wfd_3d_video_formats: none\r\n");
            }
            if (reqBody.contains("wfd_content_protection")) {
                body.append("wfd_content_protection: none\r\n");
            }
            if (reqBody.contains("wfd_display_edid")) {
                body.append("wfd_display_edid: 0001 ").append(build1080p60EdidHex()).append("\r\n");
            }
            if (reqBody.contains("wfd_coupled_sink")) {
                body.append("wfd_coupled_sink: 00 none\r\n");
            }
            if (reqBody.contains("wfd_client_rtp_ports")) {
                body.append("wfd_client_rtp_ports: RTP/AVP/UDP;unicast ").append(LOCAL_RTP_PORT).append(" 0 mode=play\r\n");
            }
            if (reqBody.contains("wfd_connector_type")) {
                body.append("wfd_connector_type: 05\r\n");
            }
            if (reqBody.contains("wfd_uibc_capability")) {
                body.append("wfd_uibc_capability: none\r\n");
            }
            if (reqBody.contains("wfd_standby_resume_capability")) {
                body.append("wfd_standby_resume_capability: none\r\n");
            }
            if (reqBody.contains("wfd_I2C")) {
                body.append("wfd_I2C: none\r\n");
            }
            if (reqBody.contains("wfd_route")) {
                body.append("wfd_route: primary\r\n");
            }
            if (reqBody.contains("wfd_idr_request_capability")) {
                body.append("wfd_idr_request_capability: 1\r\n");
            }
            if (reqBody.contains("microsoft_max_bitrate")) {
                body.append("microsoft_max_bitrate: 30000000\r\n");
            }
            String payload = body.toString();
            if (!payload.isEmpty()) {
                Log.i(TAG, "RTSP M3 GET_PARAMETER resp:\n" + payload.trim());
            }
            sendRaw(out, "RTSP/1.0 200 OK\r\n"
                + "CSeq: " + reqCseq + "\r\n"
                + (payload.isEmpty() ? "" : "Content-Type: text/parameters\r\n")
                + "Content-Length: " + payload.getBytes(StandardCharsets.UTF_8).length + "\r\n\r\n"
                + payload);
        } else if ("SET_PARAMETER".equals(method)) {
            String reqBody = req.body == null ? "" : req.body;
            if (!reqBody.trim().isEmpty()) {
                Log.i(TAG, "RTSP SET_PARAMETER req:\n" + reqBody.trim());
            }
            for (String line : reqBody.split("\r?\n")) {
                String trimmed = line.trim();
                if (trimmed.startsWith("wfd_presentation_URL:")) {
                    String rest = trimmed.substring("wfd_presentation_URL:".length()).trim();
                    String[] urls = rest.split("\\s+");
                    if (urls.length > 0 && urls[0].startsWith("rtsp://")) {
                        presentationUrl = urls[0];
                    }
                }
            }
            sendRaw(out, "RTSP/1.0 200 OK\r\nCSeq: " + reqCseq + "\r\n\r\n");

            if (reqBody.contains("wfd_trigger_method: SETUP")) {
                // M6 SETUP
                sendRaw(out, "SETUP " + presentationUrl + " RTSP/1.0\r\n"
                    + "CSeq: " + (cseq++) + "\r\n"
                    + "Transport: RTP/AVP/UDP;unicast;client_port=" + LOCAL_RTP_PORT + "\r\n\r\n");
            } else if (reqBody.contains("wfd_trigger_method: TEARDOWN")) {
                if (sessionId != null && !sessionId.isEmpty()) {
                    try {
                        sendRaw(out, "TEARDOWN " + presentationUrl + " RTSP/1.0\r\n"
                            + "CSeq: " + (cseq++) + "\r\n"
                            + "Session: " + sessionId + "\r\n\r\n");
                    } catch (IOException ignored) { }
                }
                teardownRequested = true;
                running = false;
            }
        } else {
            sendRaw(out, "RTSP/1.0 200 OK\r\nCSeq: " + reqCseq + "\r\n\r\n");
        }
    }

    private void handleResponse(RtspMessage resp, OutputStream out) throws IOException {
        String sess = resp.header("Session");
        if (sess != null && !sess.isEmpty()) {
            int semi = sess.indexOf(';');
            sessionId = (semi >= 0 ? sess.substring(0, semi) : sess).trim();
            if (!playSent) {
                playSent = true;
                // M7 PLAY
                sendRaw(out, "PLAY " + presentationUrl + " RTSP/1.0\r\n"
                    + "CSeq: " + (cseq++) + "\r\n"
                    + "Session: " + sessionId + "\r\n\r\n");
                Log.i(TAG, "Miracast PLAY sent, waiting for RTP MPEG-TS stream");
                callback.onStreamReady();
                Thread idrKick = new Thread(() -> {
                    try { Thread.sleep(120L); } catch (InterruptedException ignored) { return; }
                    requestIdrIfNeeded(0);
                }, "AMP-wfd-idr-kick");
                idrKick.setDaemon(true);
                idrKick.start();
            }
        }
    }

    private void requestIdrIfNeeded(int lostPackets) {
        if (!running || !playSent) return;
        OutputStream out = rtspOut;
        if (out == null) return;
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastIdrReqMs < 400L) return;
        lastIdrReqMs = now;
        try {
            String body = "wfd_idr_request\r\n";
            int seq;
            synchronized (rtspWriteLock) {
                seq = cseq++;
                String msg = "SET_PARAMETER " + presentationUrl + " RTSP/1.0\r\n"
                    + "CSeq: " + seq + "\r\n"
                    + (sessionId != null && !sessionId.isEmpty() ? ("Session: " + sessionId + "\r\n") : "")
                    + "Content-Type: text/parameters\r\n"
                    + "Content-Length: " + body.length() + "\r\n\r\n"
                    + body;
                out.write(msg.getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
            Log.i(TAG, "Miracast RTP lost " + lostPackets + " pkt(s); sent wfd_idr_request (CSeq=" + seq + ")");
        } catch (IOException ignored) { }
    }

    private void sendRaw(OutputStream out, String msg) throws IOException {
        synchronized (rtspWriteLock) {
            out.write(msg.getBytes(StandardCharsets.UTF_8));
            out.flush();
        }
    }

    private static RtspMessage readMessage(BufferedInputStream in) throws IOException {
        StringBuilder hdr = new StringBuilder();
        int b;
        while ((b = in.read()) != -1) {
            hdr.append((char) b);
            int len = hdr.length();
            if (len >= 4 && hdr.charAt(len - 4) == '\r' && hdr.charAt(len - 3) == '\n'
                    && hdr.charAt(len - 2) == '\r' && hdr.charAt(len - 1) == '\n') {
                break;
            }
            if (len > 32768) throw new IOException("RTSP header too large");
        }
        if (hdr.length() == 0) return null;
        String rawHdr = hdr.toString();
        String[] lines = rawHdr.split("\r\n");
        if (lines.length == 0) return null;
        int contentLen = 0;
        for (int i = 1; i < lines.length; i++) {
            if (lines[i].toLowerCase(Locale.ROOT).startsWith("content-length:")) {
                try { contentLen = Integer.parseInt(lines[i].substring(15).trim()); }
                catch (NumberFormatException ignored) { }
            }
        }
        String body = "";
        if (contentLen > 0 && contentLen < 65536) {
            byte[] buf = new byte[contentLen];
            int off = 0;
            while (off < contentLen) {
                int n = in.read(buf, off, contentLen - off);
                if (n == -1) break;
                off += n;
            }
            body = new String(buf, 0, off, StandardCharsets.UTF_8);
        }
        return new RtspMessage(lines[0], lines, body);
    }

    private static String build1080p60EdidHex() {
        byte[] e = new byte[128];
        // EDID 1.3 header
        e[0] = 0x00; e[1] = (byte) 0xFF; e[2] = (byte) 0xFF; e[3] = (byte) 0xFF;
        e[4] = (byte) 0xFF; e[5] = (byte) 0xFF; e[6] = (byte) 0xFF; e[7] = 0x00;
        // Manufacturer "ZBS", product 0x1080, year 2026
        e[8] = 0x68; e[9] = 0x53; e[10] = (byte) 0x80; e[11] = 0x10;
        e[16] = 0x01; e[17] = 0x24;
        // EDID 1.3
        e[18] = 0x01; e[19] = 0x03;
        // Digital input, 16:9 120cm x 68cm, gamma 2.2, RGB preferred timing
        e[20] = (byte) 0x80; e[21] = 0x78; e[22] = 0x44; e[23] = 0x78; e[24] = 0x0A;
        // Standard chromaticity (sRGB)
        e[25] = (byte) 0xEE; e[26] = (byte) 0x91; e[27] = (byte) 0xA3; e[28] = 0x54; e[29] = 0x4C;
        e[30] = (byte) 0x99; e[31] = 0x26; e[32] = 0x0F; e[33] = 0x50; e[34] = 0x54;
        // Standard timing 1: 1920x1080@60 (16:9) -> (1920/8)-31=209=0xD1, aspect 16:9 + 60Hz = 0xC0
        e[38] = (byte) 0xD1; e[39] = (byte) 0xC0;
        // Standard timing 2: 1280x720@60 (16:9) -> (1280/8)-31=129=0x81, 0xC0
        e[40] = (byte) 0x81; e[41] = (byte) 0xC0;
        for (int i = 42; i < 54; i += 2) { e[i] = 0x01; e[i + 1] = 0x01; }
        // DTD 1 (bytes 54..71): 1920x1080 @ 60Hz (148.50 MHz pixel clock)
        e[54] = 0x02; e[55] = 0x3A; // 148.50 MHz (14850 = 0x3A02 LE)
        e[56] = (byte) 0x80; e[57] = 0x18; e[58] = 0x71; // HActive=1920, HBlank=280
        e[59] = 0x38; e[60] = 0x2D; e[61] = 0x40; // VActive=1080, VBlank=45
        e[62] = 0x58; e[63] = 0x2C; e[64] = 0x45; e[65] = 0x00; // H/V sync
        e[66] = 0x00; e[67] = 0x00; e[68] = 0x00; // image size
        e[69] = 0x00; e[70] = 0x00; e[71] = 0x1E; // progressive, separate sync
        // Monitor name descriptor (bytes 72..89): "ZhiBo Display"
        e[75] = (byte) 0xFC;
        byte[] name = "ZhiBo Display".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(name, 0, e, 77, name.length);
        // Dummy descriptors (bytes 90..125)
        e[93] = 0x10; e[111] = 0x10;
        int sum = 0;
        for (int i = 0; i < 127; i++) sum += (e[i] & 0xFF);
        e[127] = (byte) ((256 - (sum & 0xFF)) & 0xFF);
        StringBuilder sb = new StringBuilder(256);
        for (byte b : e) sb.append(String.format(Locale.ROOT, "%02x", b & 0xFF));
        return sb.toString();
    }

    private static void closeQuietly(AutoCloseable c) {
        if (c != null) try { c.close(); } catch (Exception ignored) { }
    }

    private static final class RtspMessage {
        final String startLine;
        final String[] lines;
        final String body;
        RtspMessage(String startLine, String[] lines, String body) {
            this.startLine = startLine;
            this.lines = lines;
            this.body = body;
        }
        String header(String name) {
            String prefix = name.toLowerCase(Locale.ROOT) + ":";
            for (int i = 1; i < lines.length; i++) {
                if (lines[i].toLowerCase(Locale.ROOT).startsWith(prefix)) {
                    return lines[i].substring(prefix.length()).trim();
                }
            }
            return null;
        }
    }
}
