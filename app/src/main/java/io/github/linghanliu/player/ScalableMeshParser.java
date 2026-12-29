package io.github.linghanliu.player;

import android.util.Log;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Parser & binary LUT builder for Scalable Display Technologies (.ol / .pol / dense pixel .txt/.csv)
 * calibration files.
 *
 * Converts either:
 *  1) Dense per-pixel tables (e.g. 1920x1080 points of `x y u v brightness(0..255)` or `u v brightness`)
 *  2) Standard Scalable Display OPENMESH (.ol / .pol) vertex + face meshes
 * into a compact GPU-ready lookup pair:
 *  - warpRgba: W*H*4 bytes encoding 16-bit U in (R,G) and 16-bit V in (B,A) -> sub-pixel precision on ES 2.0!
 *  - maskLuma: W*H bytes encoding 8-bit Brightness (0..255) per pixel!
 *
 * Persisted as a fast binary cache (`scalable_lut.bin`) so boot load takes <80ms.
 */
final class ScalableMeshParser {
    private static final String TAG = "AmpScalable";
    private static final int LUT_MAGIC = 0x5A424C55; // "ZBLU"
    private static final int MAX_DIM = 4096;

    static final class LutData {
        final int width;
        final int height;
        final byte[] warpRgba; // width * height * 4 (16-bit U in RG, 16-bit V in BA)
        final byte[] maskLuma; // width * height (0..255 brightness)
        final int validPoints;

        LutData(int width, int height, byte[] warpRgba, byte[] maskLuma, int validPoints) {
            this.width = width;
            this.height = height;
            this.warpRgba = warpRgba;
            this.maskLuma = maskLuma;
            this.validPoints = validPoints;
        }
    }

    static LutData parse(InputStream in, int fallbackW, int fallbackH) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8), 65536);
        int declaredW = 0;
        int declaredH = 0;
        boolean isOpenMesh = false;
        int openMeshVerts = 0;
        int openMeshFaces = 0;

        // Pass 1: inspect header & detect format
        List<String> bufferedLines = new ArrayList<>();
        String line;
        int headerInspectLimit = 64;
        while ((line = reader.readLine()) != null) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("#") || t.startsWith("//")) continue;
            String upper = t.toUpperCase(Locale.ROOT);
            if (upper.startsWith("OPENMESH")) {
                isOpenMesh = true;
                continue;
            }
            if (upper.startsWith("NATIVEDISPLAY") || upper.startsWith("ORTHO") || upper.startsWith("PERSPECTIVE")
                    || upper.startsWith("FRUSTUM") || upper.startsWith("DISPLAY")) {
                // Parse optional W H if present
                int[] wh = tryExtractTwoInts(t);
                if (wh != null && wh[0] >= 64 && wh[1] >= 64 && wh[0] <= MAX_DIM && wh[1] <= MAX_DIM) {
                    declaredW = wh[0];
                    declaredH = wh[1];
                }
                continue;
            }
            if (upper.startsWith("WIDTH") || upper.startsWith("RESOLUTION")) {
                int[] wh = tryExtractTwoInts(t);
                if (wh != null && wh[0] >= 2 && wh[1] >= 2 && wh[0] <= MAX_DIM && wh[1] <= MAX_DIM) {
                    declaredW = wh[0];
                    declaredH = wh[1];
                } else {
                    int v = tryExtractSingleInt(t);
                    if (v >= 2 && v <= MAX_DIM) declaredW = v;
                }
                continue;
            }
            if (upper.startsWith("HEIGHT")) {
                int v = tryExtractSingleInt(t);
                if (v >= 2 && v <= MAX_DIM) declaredH = v;
                continue;
            }
            if (isOpenMesh && upper.startsWith("[")) {
                // Scalable .ol mesh section header e.g. [ 4096 8000 ] or vertices/faces count
                int[] vf = tryExtractTwoInts(t);
                if (vf != null && vf[0] > 0) {
                    openMeshVerts = vf[0];
                    openMeshFaces = vf[1];
                }
                continue;
            }
            // Check if first numeric line is simply "W H" (2 integers)
            if (bufferedLines.isEmpty() && declaredW == 0 && declaredH == 0) {
                String[] parts = splitTokens(t);
                if (parts.length == 2) {
                    try {
                        int a = Integer.parseInt(parts[0]);
                        int b = Integer.parseInt(parts[1]);
                        if (a >= 2 && b >= 2 && a <= MAX_DIM && b <= MAX_DIM) {
                            declaredW = a;
                            declaredH = b;
                            continue;
                        }
                    } catch (NumberFormatException ignored) { }
                }
            }
            bufferedLines.add(t);
            if (bufferedLines.size() >= headerInspectLimit) break;
        }

        if (bufferedLines.isEmpty()) {
            throw new IOException("融合配置文件为空或无有效点数据");
        }

        // Decide whether this is an OPENMESH face-indexed mesh or a dense per-pixel point table
        if (isOpenMesh && openMeshVerts > 0 && openMeshFaces > 0) {
            int outW = declaredW > 0 ? declaredW : (fallbackW > 0 ? fallbackW : 1920);
            int outH = declaredH > 0 ? declaredH : (fallbackH > 0 ? fallbackH : 1080);
            return parseOpenMesh(bufferedLines, reader, openMeshVerts, openMeshFaces, outW, outH);
        }

        int outW = declaredW > 0 ? declaredW : (fallbackW > 0 ? fallbackW : 1920);
        int outH = declaredH > 0 ? declaredH : (fallbackH > 0 ? fallbackH : 1080);
        return parseDensePoints(bufferedLines, reader, outW, outH);
    }

    /**
     * Parses dense per-pixel tables:
     *  - 5+ columns: `x y u v brightness` (or `x y brightness u v` auto-detected? Standard: `x y u v brightness`)
     *  - 3 columns:  `u v brightness` (sequential row-major across W x H)
     *  - 4 columns:  `x y u v` (brightness defaults to 255)
     * Supports both pixel coords (0..W-1) and normalized coords (0..1), and brightness in 0..255 or 0.0..1.0.
     */
    private static LutData parseDensePoints(List<String> firstLines, BufferedReader reader, int w, int h) throws IOException {
        byte[] warpRgba = new byte[w * h * 4];
        byte[] maskLuma = new byte[w * h];
        int valid = 0;
        int seqIndex = 0;
        boolean brightnessIsFloat = false;
        boolean detectedBrightnessScale = false;
        boolean coordsNormalized = false;
        boolean detectedCoordScale = false;

        // Quick pre-scan on firstLines to detect 0..1 vs 0..255 brightness and normalized vs pixel coords
        for (String s : firstLines) {
            double[] vals = parseNumbers(s);
            if (vals == null) continue;
            if (vals.length >= 5) {
                if (vals[0] > 1.5 || vals[1] > 1.5) { coordsNormalized = false; detectedCoordScale = true; }
                if (vals[4] > 1.001) { brightnessIsFloat = false; detectedBrightnessScale = true; }
                else if (vals[4] > 0.0 && vals[4] < 1.0) { brightnessIsFloat = true; detectedBrightnessScale = true; }
            } else if (vals.length == 3) {
                if (vals[2] > 1.001) { brightnessIsFloat = false; detectedBrightnessScale = true; }
                else if (vals[2] > 0.0 && vals[2] < 1.0) { brightnessIsFloat = true; detectedBrightnessScale = true; }
            }
        }
        if (!detectedCoordScale) {
            // If all x,y in first 64 lines are <= 1.0, check if any fractional x,y exists
            for (String s : firstLines) {
                double[] vals = parseNumbers(s);
                if (vals != null && vals.length >= 4 && ((vals[0] > 0 && vals[0] < 1) || (vals[1] > 0 && vals[1] < 1))) {
                    coordsNormalized = true;
                    break;
                }
            }
        }
        if (!detectedBrightnessScale) brightnessIsFloat = false;

        int listIdx = 0;
        String line;
        while (true) {
            if (listIdx < firstLines.size()) {
                line = firstLines.get(listIdx++);
            } else {
                line = reader.readLine();
                if (line == null) break;
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#") || line.startsWith("//")) continue;
            }
            double[] vals = parseNumbers(line);
            if (vals == null || vals.length < 3) continue;

            int px, py;
            double u, v, b;
            if (vals.length >= 5) {
                if (coordsNormalized) {
                    px = (int) Math.round(vals[0] * (w - 1));
                    py = (int) Math.round(vals[1] * (h - 1));
                } else {
                    px = (int) Math.round(vals[0]);
                    py = (int) Math.round(vals[1]);
                }
                u = vals[2];
                v = vals[3];
                b = vals[4];
            } else if (vals.length == 4) {
                if (coordsNormalized) {
                    px = (int) Math.round(vals[0] * (w - 1));
                    py = (int) Math.round(vals[1] * (h - 1));
                } else {
                    px = (int) Math.round(vals[0]);
                    py = (int) Math.round(vals[1]);
                }
                u = vals[2];
                v = vals[3];
                b = 255.0;
            } else {
                px = seqIndex % w;
                py = seqIndex / w;
                seqIndex++;
                u = vals[0];
                v = vals[1];
                b = vals[2];
            }

            if (px < 0 || px >= w || py < 0 || py >= h) continue;
            if (u > 1.001) u = u / Math.max(1.0, w - 1.0);
            if (v > 1.001) v = v / Math.max(1.0, h - 1.0);
            int br = brightnessIsFloat ? (int) Math.round(b * 255.0) : (int) Math.round(b);
            br = Math.max(0, Math.min(255, br));

            int idx = py * w + px;
            encodeUv16(warpRgba, idx * 4, (float) u, (float) v);
            maskLuma[idx] = (byte) br;
            valid++;
        }

        if (valid == 0) {
            throw new IOException("未能从文件中解析出有效的 (x, y, u, v, brightness) 点数据");
        }
        Log.i(TAG, "Parsed dense Scalable LUT: " + w + "x" + h + " validPoints=" + valid);
        return new LutData(w, h, warpRgba, maskLuma, valid);
    }

    /** Parses Scalable Display OPENMESH (.ol) vertices + triangles and rasterizes into WxH LUT. */
    private static LutData parseOpenMesh(List<String> firstLines, BufferedReader reader,
                                         int vertCount, int faceCount, int w, int h) throws IOException {
        float[] vx = new float[vertCount];
        float[] vy = new float[vertCount];
        float[] vu = new float[vertCount];
        float[] vv = new float[vertCount];
        float[] vb = new float[vertCount];
        int vRead = 0;
        int fRead = 0;

        byte[] warpRgba = new byte[w * h * 4];
        byte[] maskLuma = new byte[w * h];
        int[] validCounter = new int[]{ 0 };

        int listIdx = 0;
        String line;
        while (true) {
            if (listIdx < firstLines.size()) {
                line = firstLines.get(listIdx++);
            } else {
                line = reader.readLine();
                if (line == null) break;
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#") || line.startsWith("//") || line.startsWith("[")) continue;
            }
            double[] vals = parseNumbers(line);
            if (vals == null) continue;
            if (vRead < vertCount && vals.length >= 4) {
                vx[vRead] = (float) vals[0];
                vy[vRead] = (float) vals[1];
                vu[vRead] = (float) vals[2];
                vv[vRead] = (float) vals[3];
                double br = vals.length >= 5 ? vals[4] : 255.0;
                vb[vRead] = (float) (br <= 1.0 && br >= 0.0 ? br * 255.0 : br);
                vRead++;
            } else if (vRead >= vertCount && fRead < faceCount && vals.length >= 3) {
                int i0 = (int) vals[0];
                int i1 = (int) vals[1];
                int i2 = (int) vals[2];
                if (i0 >= 0 && i0 < vRead && i1 >= 0 && i1 < vRead && i2 >= 0 && i2 < vRead) {
                    rasterizeTriangle(warpRgba, maskLuma, w, h,
                            vx[i0], vy[i0], vu[i0], vv[i0], vb[i0],
                            vx[i1], vy[i1], vu[i1], vv[i1], vb[i1],
                            vx[i2], vy[i2], vu[i2], vv[i2], vb[i2], validCounter);
                }
                fRead++;
            }
        }
        if (validCounter[0] == 0) {
            throw new IOException("OPENMESH 文件解析失败：未生成有效像素映射");
        }
        Log.i(TAG, "Rasterized OPENMESH LUT: " + w + "x" + h + " verts=" + vRead + " faces=" + fRead + " px=" + validCounter[0]);
        return new LutData(w, h, warpRgba, maskLuma, validCounter[0]);
    }

    private static void rasterizeTriangle(byte[] warpRgba, byte[] maskLuma, int w, int h,
                                          float x0, float y0, float u0, float v0, float b0,
                                          float x1, float y1, float u1, float v1, float b1,
                                          float x2, float y2, float u2, float v2, float b2,
                                          int[] validCounter) {
        // Normalize if coords are in 0..1
        if (x0 <= 1.5f && x1 <= 1.5f && x2 <= 1.5f && y0 <= 1.5f && y1 <= 1.5f && y2 <= 1.5f) {
            x0 *= (w - 1); x1 *= (w - 1); x2 *= (w - 1);
            y0 *= (h - 1); y1 *= (h - 1); y2 *= (h - 1);
        }
        int minX = Math.max(0, (int) Math.floor(Math.min(x0, Math.min(x1, x2))));
        int maxX = Math.min(w - 1, (int) Math.ceil(Math.max(x0, Math.max(x1, x2))));
        int minY = Math.max(0, (int) Math.floor(Math.min(y0, Math.min(y1, y2))));
        int maxY = Math.min(h - 1, (int) Math.ceil(Math.max(y0, Math.max(y1, y2))));
        float denom = (y1 - y2) * (x0 - x2) + (x2 - x1) * (y0 - y2);
        if (Math.abs(denom) < 1e-6f) return;
        float invDenom = 1f / denom;

        for (int py = minY; py <= maxY; py++) {
            for (int px = minX; px <= maxX; px++) {
                float w0 = ((y1 - y2) * (px - x2) + (x2 - x1) * (py - y2)) * invDenom;
                float w1 = ((y2 - y0) * (px - x2) + (x0 - x2) * (py - y2)) * invDenom;
                float w2 = 1f - w0 - w1;
                if (w0 < -1e-4f || w1 < -1e-4f || w2 < -1e-4f) continue;
                float u = w0 * u0 + w1 * u1 + w2 * u2;
                float v = w0 * v0 + w1 * v1 + w2 * v2;
                int br = Math.max(0, Math.min(255, Math.round(w0 * b0 + w1 * b1 + w2 * b2)));
                int idx = py * w + px;
                encodeUv16(warpRgba, idx * 4, u, v);
                maskLuma[idx] = (byte) br;
                validCounter[0]++;
            }
        }
    }

    private static void encodeUv16(byte[] dst, int off, float u, float v) {
        float cu = Math.max(0f, Math.min(1f, u));
        float cv = Math.max(0f, Math.min(1f, v));
        int ui = Math.round(cu * 65535f);
        int vi = Math.round(cv * 65535f);
        dst[off]     = (byte) ((ui >>> 8) & 0xFF);
        dst[off + 1] = (byte) (ui & 0xFF);
        dst[off + 2] = (byte) ((vi >>> 8) & 0xFF);
        dst[off + 3] = (byte) (vi & 0xFF);
    }

    static void saveBinary(File file, LutData data) throws IOException {
        try (DataOutputStream dos = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(file), 65536))) {
            dos.writeInt(LUT_MAGIC);
            dos.writeInt(data.width);
            dos.writeInt(data.height);
            dos.writeInt(data.validPoints);
            dos.write(data.warpRgba);
            dos.write(data.maskLuma);
            dos.flush();
        }
    }

    static LutData loadBinary(File file) {
        if (file == null || !file.isFile()) return null;
        try (DataInputStream dis = new DataInputStream(new BufferedInputStream(new FileInputStream(file), 65536))) {
            if (dis.readInt() != LUT_MAGIC) return null;
            int w = dis.readInt();
            int h = dis.readInt();
            int valid = dis.readInt();
            if (w < 2 || h < 2 || w > MAX_DIM || h > MAX_DIM) return null;
            byte[] warp = new byte[w * h * 4];
            byte[] mask = new byte[w * h];
            dis.readFully(warp);
            dis.readFully(mask);
            return new LutData(w, h, warp, mask, valid);
        } catch (IOException | OutOfMemoryError e) {
            Log.w(TAG, "Failed to load cached Scalable LUT: " + e.getMessage());
            return null;
        }
    }

    static final String ZHIBO_HEADER_PREFIX = "# ZHIBO_PROJECTION_V1 ";

    /**
     * Exports the current projection setup as a standard Scalable-compatible per-pixel file
     * (`x y u v brightness(0..255)` for every output pixel), with a line-1 metadata comment
     * so re-importing into 智播系统 restores editable control points while third-party Scalable
     * tools read the standard per-pixel warp & blend table seamlessly.
     */
    static void exportScalableText(ProjectionConfig cfg, LutData lut, int outW, int outH, java.io.OutputStream out) throws IOException {
        java.io.BufferedWriter bw = new java.io.BufferedWriter(
                new java.io.OutputStreamWriter(out, StandardCharsets.UTF_8), 65536);
        bw.write(ZHIBO_HEADER_PREFIX);
        bw.write(cfg.toJson().toString());
        bw.write('\n');

        if ("scalable".equals(cfg.mode) && lut != null && lut.width > 0 && lut.height > 0) {
            int w = lut.width, h = lut.height;
            bw.write(w + " " + h + "\n");
            StringBuilder sb = new StringBuilder(48);
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int idx = y * w + x;
                    int o = idx * 4;
                    int ui = ((lut.warpRgba[o] & 0xFF) << 8) | (lut.warpRgba[o + 1] & 0xFF);
                    int vi = ((lut.warpRgba[o + 2] & 0xFF) << 8) | (lut.warpRgba[o + 3] & 0xFF);
                    int br = lut.maskLuma[idx] & 0xFF;
                    sb.setLength(0);
                    sb.append(x).append(' ').append(y).append(' ');
                    appendFixed5(sb, ui / 65535.0);
                    sb.append(' ');
                    appendFixed5(sb, vi / 65535.0);
                    sb.append(' ').append(br).append('\n');
                    bw.write(sb.toString());
                }
            }
            bw.flush();
            return;
        }

        int w = outW > 0 ? outW : 1920;
        int h = outH > 0 ? outH : 1080;
        bw.write(w + " " + h + "\n");

        // Rasterize 48x28 control mesh into WxH UV + brightness buffers (fast & exact)
        int sx = 48, sy = 28;
        int gc = Math.max(2, cfg.gridCols), gr = Math.max(2, cfg.gridRows);
        boolean curve = "curve".equals(cfg.warpType);
        float[] pts = (cfg.points != null && cfg.points.length == gc * gr * 2)
                ? cfg.points : ProjectionConfig.defaultGridPoints(gc, gr);
        float[] gx = new float[(sx + 1) * (sy + 1)];
        float[] gy = new float[(sx + 1) * (sy + 1)];
        float[] gu = new float[(sx + 1) * (sy + 1)];
        float[] gv = new float[(sx + 1) * (sy + 1)];
        float[] gb = new float[(sx + 1) * (sy + 1)];
        float[] xy = new float[2];
        for (int r = 0; r <= sy; r++) {
            float v = r / (float) sy;
            float texY = cfg.cropTop + v * (cfg.cropBottom - cfg.cropTop);
            for (int c = 0; c <= sx; c++) {
                float u = c / (float) sx;
                float texX = cfg.cropLeft + u * (cfg.cropRight - cfg.cropLeft);
                ProjectionConfig.evalGrid(pts, gc, gr, curve, u, v, xy);
                int k = r * (sx + 1) + c;
                gx[k] = xy[0] * (w - 1);
                gy[k] = xy[1] * (h - 1);
                gu[k] = texX;
                gv[k] = texY;
                float alpha = 1f;
                if (cfg.blendLeft > 0.001f) alpha *= (float) Math.pow(Math.max(0f, Math.min(1f, u / cfg.blendLeft)), cfg.blendGamma);
                if (cfg.blendRight > 0.001f) alpha *= (float) Math.pow(Math.max(0f, Math.min(1f, (1f - u) / cfg.blendRight)), cfg.blendGamma);
                if (cfg.blendTop > 0.001f) alpha *= (float) Math.pow(Math.max(0f, Math.min(1f, v / cfg.blendTop)), cfg.blendGamma);
                if (cfg.blendBottom > 0.001f) alpha *= (float) Math.pow(Math.max(0f, Math.min(1f, (1f - v) / cfg.blendBottom)), cfg.blendGamma);
                gb[k] = Math.max(0f, Math.min(255f, alpha * 255f));
            }
        }
        byte[] warp = new byte[w * h * 4];
        byte[] mask = new byte[w * h];
        int[] cnt = { 0 };
        for (int r = 0; r < sy; r++) {
            for (int c = 0; c < sx; c++) {
                int i00 = r * (sx + 1) + c;
                int i10 = i00 + 1;
                int i01 = i00 + (sx + 1);
                int i11 = i01 + 1;
                rasterizeTriangle(warp, mask, w, h,
                        gx[i00], gy[i00], gu[i00], gv[i00], gb[i00],
                        gx[i10], gy[i10], gu[i10], gv[i10], gb[i10],
                        gx[i01], gy[i01], gu[i01], gv[i01], gb[i01], cnt);
                rasterizeTriangle(warp, mask, w, h,
                        gx[i10], gy[i10], gu[i10], gv[i10], gb[i10],
                        gx[i11], gy[i11], gu[i11], gv[i11], gb[i11],
                        gx[i01], gy[i01], gu[i01], gv[i01], gb[i01], cnt);
            }
        }
        StringBuilder sb = new StringBuilder(48);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int idx = y * w + x;
                int o = idx * 4;
                int ui = ((warp[o] & 0xFF) << 8) | (warp[o + 1] & 0xFF);
                int vi = ((warp[o + 2] & 0xFF) << 8) | (warp[o + 3] & 0xFF);
                int br = mask[idx] & 0xFF;
                sb.setLength(0);
                sb.append(x).append(' ').append(y).append(' ');
                appendFixed5(sb, ui / 65535.0);
                sb.append(' ');
                appendFixed5(sb, vi / 65535.0);
                sb.append(' ').append(br).append('\n');
                bw.write(sb.toString());
            }
        }
        bw.flush();
    }

    private static void appendFixed5(StringBuilder sb, double v) {
        int scaled = (int) Math.round(Math.max(0.0, Math.min(1.0, v)) * 100000.0);
        int ip = scaled / 100000;
        int fp = scaled % 100000;
        sb.append(ip).append('.');
        if (fp < 10000) sb.append('0');
        if (fp < 1000) sb.append('0');
        if (fp < 100) sb.append('0');
        if (fp < 10) sb.append('0');
        sb.append(fp);
    }

    private static String[] splitTokens(String line) {
        return line.replace(',', ' ').replace('\t', ' ').trim().split("\\s+");
    }

    private static double[] parseNumbers(String line) {
        String[] parts = splitTokens(line);
        if (parts.length < 3) return null;
        double[] out = new double[parts.length];
        try {
            for (int i = 0; i < parts.length; i++) {
                out[i] = Double.parseDouble(parts[i]);
            }
            return out;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static int[] tryExtractTwoInts(String line) {
        String cleaned = line.replaceAll("[^0-9\\s]", " ").trim();
        if (cleaned.isEmpty()) return null;
        String[] p = cleaned.split("\\s+");
        if (p.length < 2) return null;
        try {
            return new int[]{ Integer.parseInt(p[0]), Integer.parseInt(p[1]) };
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static int tryExtractSingleInt(String line) {
        String cleaned = line.replaceAll("[^0-9\\s]", " ").trim();
        if (cleaned.isEmpty()) return -1;
        String[] p = cleaned.split("\\s+");
        try {
            return Integer.parseInt(p[0]);
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}
