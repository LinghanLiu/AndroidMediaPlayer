package io.github.linghanliu.player;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.os.SystemClock;
import android.util.Log;
import com.bumptech.glide.Glide;
import com.bumptech.glide.load.DecodeFormat;
import com.bumptech.glide.load.engine.DiskCacheStrategy;
import com.bumptech.glide.request.FutureTarget;
import java.io.IOException;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import okhttp3.Call;
import okhttp3.ConnectionPool;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Production remote image fetcher & decoder for DLNA/AirPlay photo casting.
 * Combines OkHttp (Keep-Alive connection pooling, dual-NIC socket binding, 4-thread Range
 * parallel chunking for large photos, instant call cancellation) with Glide (broad format
 * support JPEG/PNG/16-bit/WebP/HEIC, EXIF orientation, bounded ARGB_8888 decoding).
 */
final class RemoteImageLoader {
    private static final String TAG = "AmpRemoteImg";
    private static final String USER_AGENT = "ZhiBoPlayer/1.0 (Android; DLNA)";
    private static final int MAX_IMAGE_BYTES = 32 * 1024 * 1024;
    private static final int PROBE_CHUNK_BYTES = 262144; // 256 KB
    private static final int MAX_DECODE_SIDE = 2048;

    private static final OkHttpClient BASE_CLIENT = new OkHttpClient.Builder()
            .connectionPool(new ConnectionPool(8, 60, TimeUnit.SECONDS))
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build();

    private RemoteImageLoader() { }

    static final class LoadedPhoto {
        final Bitmap bitmap;
        final int bytesLength;
        final long downloadMs;
        final long decodeMs;

        LoadedPhoto(Bitmap bitmap, int bytesLength, long downloadMs, long decodeMs) {
            this.bitmap = bitmap;
            this.bytesLength = bytesLength;
            this.downloadMs = downloadMs;
            this.decodeMs = decodeMs;
        }
    }

    /** Cancels all in-flight OkHttp calls associated with the given probe tag (or all tags if null). */
    static void cancelTag(Object tag) {
        try {
            cancelCallsIn(BASE_CLIENT.dispatcher().queuedCalls(), tag);
            cancelCallsIn(BASE_CLIENT.dispatcher().runningCalls(), tag);
        } catch (RuntimeException ignored) { }
    }

    private static void cancelCallsIn(List<Call> calls, Object tag) {
        for (Call c : calls) {
            if (tag == null || tag.equals(c.request().tag())) {
                c.cancel();
            }
        }
    }

    /**
     * Fetches and decodes a remote DLNA/AirPlay image URL.
     * Returns null if the URL is not an image (e.g. video/mp4 or HLS), if cancelled, or on error.
     */
    static LoadedPhoto loadImage(Context context, String url, Object tag, BooleanSupplier cancelled) {
        if (url == null || url.isEmpty()) return null;
        if (cancelled != null && cancelled.getAsBoolean()) return null;

        long dlStart = SystemClock.uptimeMillis();
        byte[] data = fetchImageBytesOkHttp(context, url, tag, cancelled);
        if (data == null || data.length == 0 || (cancelled != null && cancelled.getAsBoolean())) {
            return null;
        }
        long dlMs = SystemClock.uptimeMillis() - dlStart;

        long decStart = SystemClock.uptimeMillis();
        Bitmap bmp = decodeFast(context, data);
        long decMs = SystemClock.uptimeMillis() - decStart;
        if (bmp == null) return null;
        if (cancelled != null && cancelled.getAsBoolean()) {
            bmp.recycle();
            return null;
        }
        return new LoadedPhoto(bmp, data.length, dlMs, decMs);
    }

    private static byte[] fetchImageBytesOkHttp(Context context, String url, Object tag, BooleanSupplier cancelled) {
        OkHttpClient client = clientForUrl(context, url);

        // Zero-waste probe: ask for first 256 KB with Range.
        // - If 206 Partial Content & total > 256 KB -> fetch remainder with 4 parallel OkHttp Range calls.
        // - If 416 (file < 256 KB) -> immediately retry plain GET on the same Keep-Alive pool.
        // - If 200 OK -> read straight from this response with zero extra round-trip.
        Request probeReq = new Request.Builder()
                .url(url)
                .tag(tag)
                .header("User-Agent", USER_AGENT)
                .header("Accept-Encoding", "identity")
                .header("Range", "bytes=0-" + (PROBE_CHUNK_BYTES - 1))
                .get()
                .build();

        try (Response resp = client.newCall(probeReq).execute()) {
            if (cancelled != null && cancelled.getAsBoolean()) return null;
            int code = resp.code();
            if (code == 416) {
                return fetchSingleStream(client, url, tag, cancelled);
            }
            if (code != 200 && code != 206) {
                Log.w(TAG, "OkHttp probe HTTP " + code + " for " + url);
                return null;
            }
            if (!isImageContentType(resp.header("Content-Type"))) {
                return null;
            }
            ResponseBody body = resp.body();
            if (body == null) return null;

            long totalLen = parseTotalFromContentRange(resp.header("Content-Range"));
            if (code == 206 && totalLen > PROBE_CHUNK_BYTES && totalLen <= MAX_IMAGE_BYTES) {
                final int totalInt = (int) totalLen;
                final byte[] out = new byte[totalInt];
                int firstRead = readInto(body.byteStream(), out, 0, totalInt, cancelled);
                if (firstRead < 0 || (cancelled != null && cancelled.getAsBoolean())) return null;
                if (firstRead >= totalInt) return out;

                String resolvedUrl = resp.request().url().toString();
                if (fetchRemainingChunksParallel(client, resolvedUrl, tag, out, firstRead, totalInt, cancelled)) {
                    return out;
                }
                if (cancelled != null && cancelled.getAsBoolean()) return null;
                // Fallback to single stream if server rejected concurrent Range requests
                return fetchSingleStream(client, resolvedUrl, tag, cancelled);
            }

            long cl = body.contentLength();
            if (cl > MAX_IMAGE_BYTES) return null;
            return readAllBounded(body.byteStream(), cl > 0 ? (int) cl : 262144, cancelled);
        } catch (IOException e) {
            if (cancelled == null || !cancelled.getAsBoolean()) {
                Log.d(TAG, "OkHttp image fetch aborted/failed for " + url + ": " + e.getMessage());
            }
            return null;
        }
    }

    private static byte[] fetchSingleStream(OkHttpClient client, String url, Object tag, BooleanSupplier cancelled) {
        Request req = new Request.Builder()
                .url(url)
                .tag(tag)
                .header("User-Agent", USER_AGENT)
                .header("Accept-Encoding", "identity")
                .get()
                .build();
        try (Response resp = client.newCall(req).execute()) {
            if (cancelled != null && cancelled.getAsBoolean()) return null;
            if (!resp.isSuccessful() || !isImageContentType(resp.header("Content-Type"))) return null;
            ResponseBody body = resp.body();
            if (body == null) return null;
            long cl = body.contentLength();
            if (cl > MAX_IMAGE_BYTES) return null;
            return readAllBounded(body.byteStream(), cl > 0 ? (int) cl : 262144, cancelled);
        } catch (IOException e) {
            return null;
        }
    }

    private static boolean fetchRemainingChunksParallel(
            OkHttpClient client, String url, Object tag, byte[] out,
            int firstRead, int totalInt, BooleanSupplier cancelled) {
        int remaining = totalInt - firstRead;
        int threads = Math.min(4, Math.max(1, (remaining + PROBE_CHUNK_BYTES - 1) / PROBE_CHUNK_BYTES));
        int chunkSize = (remaining + threads - 1) / threads;
        AtomicBoolean failed = new AtomicBoolean(false);
        CountDownLatch latch = new CountDownLatch(threads);

        for (int i = 0; i < threads; i++) {
            final int start = firstRead + i * chunkSize;
            final int end = Math.min(totalInt - 1, start + chunkSize - 1);
            if (start > end) {
                latch.countDown();
                continue;
            }
            Thread worker = new Thread(() -> {
                try {
                    if (failed.get() || (cancelled != null && cancelled.getAsBoolean())) return;
                    Request req = new Request.Builder()
                            .url(url)
                            .tag(tag)
                            .header("User-Agent", USER_AGENT)
                            .header("Accept-Encoding", "identity")
                            .header("Range", "bytes=" + start + "-" + end)
                            .get()
                            .build();
                    try (Response resp = client.newCall(req).execute()) {
                        if (resp.code() != 206 || resp.body() == null) {
                            failed.set(true);
                            return;
                        }
                        int target = end - start + 1;
                        int got = readInto(resp.body().byteStream(), out, start, target,
                                () -> failed.get() || (cancelled != null && cancelled.getAsBoolean()));
                        if (got < target) failed.set(true);
                    }
                } catch (Throwable ignored) {
                    failed.set(true);
                } finally {
                    latch.countDown();
                }
            }, "AMP-okhttp-chunk-" + i);
            worker.start();
        }

        try {
            while (!latch.await(40, TimeUnit.MILLISECONDS)) {
                if (cancelled != null && cancelled.getAsBoolean()) {
                    failed.set(true);
                    cancelTag(tag);
                    return false;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            failed.set(true);
            cancelTag(tag);
            return false;
        }
        return !failed.get();
    }

    private static Bitmap decodeFast(Context context, byte[] data) {
        try {
            Bitmap b = AndroidStillImageDecoder.decodeBytes(data, null);
            if (b != null) return b;
        } catch (Throwable ignored) { }
        return decodeWithGlide(context, data);
    }

    private static Bitmap decodeWithGlide(Context context, byte[] data) {
        FutureTarget<Bitmap> future = null;
        try {
            future = Glide.with(context.getApplicationContext())
                    .asBitmap()
                    .load(data)
                    .format(DecodeFormat.PREFER_ARGB_8888)
                    .override(MAX_DECODE_SIDE, MAX_DECODE_SIDE)
                    .fitCenter()
                    .skipMemoryCache(true)
                    .diskCacheStrategy(DiskCacheStrategy.NONE)
                    .submit();
            Bitmap pooled = future.get(10, TimeUnit.SECONDS);
            if (pooled == null || pooled.isRecycled() || pooled.getWidth() <= 0 || pooled.getHeight() <= 0) {
                return null;
            }
            // Detach an owned ARGB_8888 copy so PlaybackController can recycle safely without
            // corrupting Glide's internal BitmapPool, and ensure OpenGL ES 2.0 compatibility.
            Bitmap owned;
            if (pooled.getConfig() == Bitmap.Config.ARGB_8888) {
                owned = pooled.copy(Bitmap.Config.ARGB_8888, false);
            } else {
                owned = Bitmap.createBitmap(pooled.getWidth(), pooled.getHeight(), Bitmap.Config.ARGB_8888);
                new Canvas(owned).drawBitmap(pooled, 0f, 0f, null);
            }
            return owned;
        } catch (Throwable t) {
            Log.w(TAG, "Glide decode failed: " + t.getMessage());
            return null;
        } finally {
            if (future != null) {
                try { Glide.with(context.getApplicationContext()).clear(future); }
                catch (RuntimeException ignored) { }
            }
        }
    }

    private static int readInto(InputStream in, byte[] dst, int offset, int maxLen, BooleanSupplier cancelled)
            throws IOException {
        int total = 0;
        while (total < maxLen) {
            if (cancelled != null && cancelled.getAsBoolean()) return -1;
            int n = in.read(dst, offset + total, maxLen - total);
            if (n < 0) break;
            total += n;
        }
        return total;
    }

    private static byte[] readAllBounded(InputStream in, int initCap, BooleanSupplier cancelled) throws IOException {
        java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream(Math.max(4096, Math.min(initCap, MAX_IMAGE_BYTES)));
        byte[] buf = new byte[131072];
        int total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            if (cancelled != null && cancelled.getAsBoolean()) return null;
            total += n;
            if (total > MAX_IMAGE_BYTES) throw new IOException("Remote image exceeds 32 MB limit");
            baos.write(buf, 0, n);
        }
        return baos.toByteArray();
    }

    private static boolean isImageContentType(String ct) {
        if (ct == null) return false;
        String lower = ct.toLowerCase(Locale.ROOT);
        int semi = lower.indexOf(';');
        if (semi >= 0) lower = lower.substring(0, semi).trim();
        return lower.startsWith("image/");
    }

    private static long parseTotalFromContentRange(String cr) {
        if (cr == null) return -1L;
        int slash = cr.lastIndexOf('/');
        if (slash >= 0 && slash + 1 < cr.length()) {
            try {
                long v = Long.parseLong(cr.substring(slash + 1).trim());
                if (v > 0L) return v;
            } catch (NumberFormatException ignored) { }
        }
        return -1L;
    }

    private static OkHttpClient clientForUrl(Context context, String url) {
        Network secondary = findMatchingSecondaryNetwork(context, url);
        if (secondary == null) return BASE_CLIENT;
        return BASE_CLIENT.newBuilder()
                .socketFactory(secondary.getSocketFactory())
                .build();
    }

    private static Network findMatchingSecondaryNetwork(Context context, String url) {
        try {
            String host = URI.create(url).getHost();
            if (host == null || host.isEmpty()) return null;
            InetAddress addr = InetAddress.getByName(host);
            if (!(addr instanceof Inet4Address)) return null;
            byte[] targetBytes = addr.getAddress();
            ConnectivityManager cm = (ConnectivityManager) context.getApplicationContext()
                    .getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return null;
            Network active = cm.getActiveNetwork();
            if (active != null && matchesSubnet(cm.getLinkProperties(active), targetBytes)) {
                return null;
            }
            for (Network net : cm.getAllNetworks()) {
                if (net.equals(active)) continue;
                if (matchesSubnet(cm.getLinkProperties(net), targetBytes)) {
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
