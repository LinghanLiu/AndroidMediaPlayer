package io.github.linghanliu.player;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * Persistent configuration for OpenGL ES 2.0 Projection Warping & Edge Blending.
 * Supports two modes:
 *  - "grid": arbitrary gridCols x gridRows (2..16) control points with "linear" or "curve" (Catmull-Rom) surface
 *  - "scalable": dense per-pixel / Scalable Display (.ol/.pol/.txt) 16-bit UV + 8-bit brightness LUT
 */
final class ProjectionConfig {
    boolean enabled = false;
    int screenRotation = 0;      // 0, 90, 180, 270 degrees (applies to standalone, stitched wall, and projection)
    boolean testPattern = false;
    String patternType = "grid"; // "grid" | "white" | "bars" | "video_grid"
    int selectedPoint = -1;      // active control point index highlighted on projected wall
    String mode = "grid";        // "grid" | "scalable"
    String warpType = "linear";  // "linear" | "curve"
    String meshDensity = "medium"; // "low" (64px) | "medium" (40px) | "high" (20px)
    boolean edgeSmooth = false;  // optional outer-silhouette AA (off = full border pixels & max FPS)
    int gridCols = 2;           // 2..16
    int gridRows = 2;           // 2..16
    float[] points = defaultGridPoints(2, 2); // normalized [0..1, 0..1], row-major (x, y)

    // Multi-channel content slice (UV crop)
    float cropLeft = 0f;
    float cropTop = 0f;
    float cropRight = 1f;
    float cropBottom = 1f;

    // 4-edge soft feathering widths (0..0.5 of output dimension)
    float blendLeft = 0f;
    float blendRight = 0f;
    float blendTop = 0f;
    float blendBottom = 0f;
    float blendGamma = 2.2f;
    float blackLevel = 0f;

    // Color calibration (max RGB white gain + min RGB black-level floor)
    float brightness = 0f;
    float contrast = 1f;
    float gainR = 1f;
    float gainG = 1f;
    float gainB = 1f;
    float minR = 0f;
    float minG = 0f;
    float minB = 0f;

    // Custom black-and-white projection mask image (white=show, black=hide)
    boolean maskLoaded = false;
    String maskName = "";

    // Multi-box stitched wall global pixel geometry (0 means standalone single screen)
    int canvasOffsetX = 0;
    int canvasOffsetY = 0;
    int canvasTotalW = 0;
    int canvasTotalH = 0;

    // Loaded Scalable Display LUT metadata
    boolean scalableLoaded = false;
    String scalableName = "";
    int scalableWidth = 0;
    int scalableHeight = 0;

    static float[] defaultGridPoints(int cols, int rows) {
        int c = Math.max(2, Math.min(16, cols));
        int r = Math.max(2, Math.min(16, rows));
        float[] pts = new float[c * r * 2];
        int idx = 0;
        for (int j = 0; j < r; j++) {
            float y = j / (float) (r - 1);
            for (int i = 0; i < c; i++) {
                float x = i / (float) (c - 1);
                pts[idx++] = x;
                pts[idx++] = y;
            }
        }
        return pts;
    }

    /** Evaluates the current control grid at normalized (u, v) in [0..1] using linear or Catmull-Rom curve. */
    static void evalGrid(float[] pts, int gc, int gr, boolean curve, float u, float v, float[] outXY) {
        float gx = Math.max(0f, Math.min(1f, u)) * (gc - 1);
        float gy = Math.max(0f, Math.min(1f, v)) * (gr - 1);
        int c1 = Math.min(gc - 2, (int) Math.floor(gx));
        int r1 = Math.min(gr - 2, (int) Math.floor(gy));
        float tx = gx - c1;
        float ty = gy - r1;

        if (!curve) {
            int i00 = (r1 * gc + c1) * 2;
            int i10 = (r1 * gc + c1 + 1) * 2;
            int i01 = ((r1 + 1) * gc + c1) * 2;
            int i11 = ((r1 + 1) * gc + c1 + 1) * 2;
            float topX = pts[i00] + (pts[i10] - pts[i00]) * tx;
            float botX = pts[i01] + (pts[i11] - pts[i01]) * tx;
            float topY = pts[i00 + 1] + (pts[i10 + 1] - pts[i00 + 1]) * tx;
            float botY = pts[i01 + 1] + (pts[i11 + 1] - pts[i01 + 1]) * tx;
            outXY[0] = topX + (botX - topX) * ty;
            outXY[1] = topY + (botY - topY) * ty;
            return;
        }

        // Bicubic Catmull-Rom interpolation with linear boundary phantom extrapolation
        float[] colX = new float[4];
        float[] colY = new float[4];
        for (int dr = -1; dr <= 2; dr++) {
            float[] rx = new float[4];
            float[] ry = new float[4];
            for (int dc = -1; dc <= 2; dc++) {
                samplePointExtrapolated(pts, gc, gr, c1 + dc, r1 + dr, outXY);
                rx[dc + 1] = outXY[0];
                ry[dc + 1] = outXY[1];
            }
            colX[dr + 1] = catmullRom(rx[0], rx[1], rx[2], rx[3], tx);
            colY[dr + 1] = catmullRom(ry[0], ry[1], ry[2], ry[3], tx);
        }
        outXY[0] = catmullRom(colX[0], colX[1], colX[2], colX[3], ty);
        outXY[1] = catmullRom(colY[0], colY[1], colY[2], colY[3], ty);
    }

    private static void samplePointExtrapolated(float[] pts, int gc, int gr, int c, int r, float[] outXY) {
        if (c >= 0 && c < gc && r >= 0 && r < gr) {
            int i = (r * gc + c) * 2;
            outXY[0] = pts[i];
            outXY[1] = pts[i + 1];
            return;
        }
        int cClamped = Math.max(0, Math.min(gc - 1, c));
        int rClamped = Math.max(0, Math.min(gr - 1, r));
        int cRef = c < 0 ? 1 : (c >= gc ? gc - 2 : cClamped);
        int rRef = r < 0 ? 1 : (r >= gr ? gr - 2 : rClamped);
        int iEdge = (rClamped * gc + cClamped) * 2;
        int iIn = (rRef * gc + cRef) * 2;
        outXY[0] = 2f * pts[iEdge] - pts[iIn];
        outXY[1] = 2f * pts[iEdge + 1] - pts[iIn + 1];
    }

    private static float catmullRom(float p0, float p1, float p2, float p3, float t) {
        float t2 = t * t;
        float t3 = t2 * t;
        return 0.5f * ((2f * p1)
                + (-p0 + p2) * t
                + (2f * p0 - 5f * p1 + 4f * p2 - p3) * t2
                + (-p0 + 3f * p1 - 3f * p2 + p3) * t3);
    }

    static float[] resampleGrid(float[] oldPts, int oldC, int oldR, boolean curve, int newC, int newR) {
        float[] next = new float[newC * newR * 2];
        float[] tmp = new float[2];
        int idx = 0;
        for (int j = 0; j < newR; j++) {
            float v = j / (float) (newR - 1);
            for (int i = 0; i < newC; i++) {
                float u = i / (float) (newC - 1);
                evalGrid(oldPts, oldC, oldR, curve, u, v, tmp);
                next[idx++] = tmp[0];
                next[idx++] = tmp[1];
            }
        }
        return next;
    }

    /** True whenever GL pipeline is required: projection warp/blend or multi-screen UV crop. */
    boolean needsGlPipeline() {
        return enabled
                || testPattern
                || hasCrop();
    }

    boolean hasCrop() {
        return cropLeft > 0.0005f || cropTop > 0.0005f
                || cropRight < 0.9995f || cropBottom < 0.9995f;
    }

    int meshCellPx() {
        if ("low".equals(meshDensity)) return 64;
        if ("high".equals(meshDensity)) return 20;
        return 40;
    }

    /** True when geometry has no non-identity warp (can render with a 2-triangle fullscreen quad). */
    boolean isFlatUnwarped() {
        if (!enabled) return true;
        if (!"grid".equals(mode)) return false;
        int gc = Math.max(2, gridCols);
        int gr = Math.max(2, gridRows);
        if (points == null || points.length != gc * gr * 2) return true;
        int idx = 0;
        for (int j = 0; j < gr; j++) {
            float ey = j / (float) (gr - 1);
            for (int i = 0; i < gc; i++) {
                float ex = i / (float) (gc - 1);
                if (Math.abs(points[idx++] - ex) > 1e-4f || Math.abs(points[idx++] - ey) > 1e-4f) {
                    return false;
                }
            }
        }
        return true;
    }

    static int normalizeRotation(int deg) {
        int r = ((deg % 360) + 360) % 360;
        if (r == 90 || r == 180 || r == 270) return r;
        return 0;
    }

    ProjectionConfig copy() {
        ProjectionConfig c = new ProjectionConfig();
        c.enabled = enabled;
        c.screenRotation = screenRotation;
        c.testPattern = testPattern;
        c.patternType = patternType;
        c.selectedPoint = selectedPoint;
        c.mode = mode;
        c.warpType = warpType;
        c.meshDensity = meshDensity;
        c.edgeSmooth = edgeSmooth;
        c.gridCols = gridCols;
        c.gridRows = gridRows;
        c.points = points != null ? points.clone() : defaultGridPoints(gridCols, gridRows);
        c.cropLeft = cropLeft;
        c.cropTop = cropTop;
        c.cropRight = cropRight;
        c.cropBottom = cropBottom;
        c.blendLeft = blendLeft;
        c.blendRight = blendRight;
        c.blendTop = blendTop;
        c.blendBottom = blendBottom;
        c.blendGamma = blendGamma;
        c.blackLevel = blackLevel;
        c.brightness = brightness;
        c.contrast = contrast;
        c.gainR = gainR;
        c.gainG = gainG;
        c.gainB = gainB;
        c.minR = minR;
        c.minG = minG;
        c.minB = minB;
        c.maskLoaded = maskLoaded;
        c.maskName = maskName;
        c.canvasOffsetX = canvasOffsetX;
        c.canvasOffsetY = canvasOffsetY;
        c.canvasTotalW = canvasTotalW;
        c.canvasTotalH = canvasTotalH;
        c.scalableLoaded = scalableLoaded;
        c.scalableName = scalableName;
        c.scalableWidth = scalableWidth;
        c.scalableHeight = scalableHeight;
        return c;
    }

    JsonObject toJson() {
        JsonObject o = new JsonObject();
        o.addProperty("enabled", enabled);
        o.addProperty("screenRotation", screenRotation);
        o.addProperty("testPattern", testPattern);
        o.addProperty("patternType", patternType != null ? patternType : "grid");
        o.addProperty("selectedPoint", selectedPoint);
        o.addProperty("mode", mode);
        o.addProperty("warpType", warpType);
        o.addProperty("meshDensity", meshDensity != null ? meshDensity : "medium");
        o.addProperty("edgeSmooth", edgeSmooth);
        o.addProperty("gridCols", gridCols);
        o.addProperty("gridRows", gridRows);
        JsonArray arr = new JsonArray();
        float[] pts = (points != null && points.length == gridCols * gridRows * 2)
                ? points : defaultGridPoints(gridCols, gridRows);
        for (float v : pts) arr.add(Math.round(v * 10000f) / 10000f);
        o.add("points", arr);
        o.addProperty("cropLeft", cropLeft);
        o.addProperty("cropTop", cropTop);
        o.addProperty("cropRight", cropRight);
        o.addProperty("cropBottom", cropBottom);
        o.addProperty("blendLeft", blendLeft);
        o.addProperty("blendRight", blendRight);
        o.addProperty("blendTop", blendTop);
        o.addProperty("blendBottom", blendBottom);
        o.addProperty("blendGamma", blendGamma);
        o.addProperty("blackLevel", blackLevel);
        o.addProperty("brightness", brightness);
        o.addProperty("contrast", contrast);
        o.addProperty("gainR", gainR);
        o.addProperty("gainG", gainG);
        o.addProperty("gainB", gainB);
        o.addProperty("minR", minR);
        o.addProperty("minG", minG);
        o.addProperty("minB", minB);
        o.addProperty("maskLoaded", maskLoaded);
        o.addProperty("maskName", maskName != null ? maskName : "");
        o.addProperty("canvasOffsetX", canvasOffsetX);
        o.addProperty("canvasOffsetY", canvasOffsetY);
        o.addProperty("canvasTotalW", canvasTotalW);
        o.addProperty("canvasTotalH", canvasTotalH);
        o.addProperty("scalableLoaded", scalableLoaded);
        o.addProperty("scalableName", scalableName != null ? scalableName : "");
        o.addProperty("scalableWidth", scalableWidth);
        o.addProperty("scalableHeight", scalableHeight);
        return o;
    }

    void applyPatch(JsonObject o) {
        if (o == null) return;
        if (hasPrim(o, "enabled")) enabled = o.get("enabled").getAsBoolean();
        if (hasPrim(o, "screenRotation")) screenRotation = normalizeRotation(o.get("screenRotation").getAsInt());
        if (hasPrim(o, "testPattern")) testPattern = o.get("testPattern").getAsBoolean();
        if (hasPrim(o, "patternType")) {
            String pt = o.get("patternType").getAsString().trim();
            if ("grid".equals(pt) || "white".equals(pt) || "bars".equals(pt) || "video_grid".equals(pt)) patternType = pt;
        }
        if (hasPrim(o, "selectedPoint")) selectedPoint = clampInt(o.get("selectedPoint").getAsInt(), -1, 255);
        if (hasPrim(o, "mode")) {
            String m = o.get("mode").getAsString().trim();
            if ("grid".equals(m) || "scalable".equals(m)) mode = m;
        }
        if (hasPrim(o, "warpType")) {
            String w = o.get("warpType").getAsString().trim();
            if ("linear".equals(w) || "curve".equals(w)) warpType = w;
        }
        if (hasPrim(o, "meshDensity")) {
            String md = o.get("meshDensity").getAsString().trim();
            if ("low".equals(md) || "medium".equals(md) || "high".equals(md)) meshDensity = md;
        }
        if (hasPrim(o, "edgeSmooth")) edgeSmooth = o.get("edgeSmooth").getAsBoolean();
        int prevCols = gridCols;
        int prevRows = gridRows;
        float[] prevPts = points;
        int nextCols = hasPrim(o, "gridCols") ? clampInt(o.get("gridCols").getAsInt(), 2, 16) : gridCols;
        int nextRows = hasPrim(o, "gridRows") ? clampInt(o.get("gridRows").getAsInt(), 2, 16) : gridRows;
        boolean gridChanged = (nextCols != gridCols || nextRows != gridRows);
        gridCols = nextCols;
        gridRows = nextRows;

        if (o.has("points") && o.get("points").isJsonArray()) {
            JsonArray arr = o.getAsJsonArray("points");
            int expected = gridCols * gridRows * 2;
            if (arr.size() == expected) {
                float[] pts = new float[expected];
                for (int i = 0; i < expected; i++) {
                    pts[i] = clamp(arr.get(i).getAsFloat(), 0f, 1f);
                }
                points = pts;
            } else if (gridChanged && prevPts != null && prevPts.length == prevCols * prevRows * 2) {
                points = resampleGrid(prevPts, prevCols, prevRows, "curve".equals(warpType), gridCols, gridRows);
            } else if (gridChanged) {
                points = defaultGridPoints(gridCols, gridRows);
            }
        } else if (gridChanged) {
            if (prevPts != null && prevPts.length == prevCols * prevRows * 2) {
                points = resampleGrid(prevPts, prevCols, prevRows, "curve".equals(warpType), gridCols, gridRows);
            } else {
                points = defaultGridPoints(gridCols, gridRows);
            }
        } else if (points == null || points.length != gridCols * gridRows * 2) {
            points = defaultGridPoints(gridCols, gridRows);
        }

        if (hasPrim(o, "cropLeft")) cropLeft = clamp(o.get("cropLeft").getAsFloat(), 0f, 0.95f);
        if (hasPrim(o, "cropTop")) cropTop = clamp(o.get("cropTop").getAsFloat(), 0f, 0.95f);
        if (hasPrim(o, "cropRight")) cropRight = clamp(o.get("cropRight").getAsFloat(), 0.05f, 1f);
        if (hasPrim(o, "cropBottom")) cropBottom = clamp(o.get("cropBottom").getAsFloat(), 0.05f, 1f);
        if (cropRight <= cropLeft + 0.02f) { cropLeft = 0f; cropRight = 1f; }
        if (cropBottom <= cropTop + 0.02f) { cropTop = 0f; cropBottom = 1f; }

        if (hasPrim(o, "blendLeft")) blendLeft = clamp(o.get("blendLeft").getAsFloat(), 0f, 0.5f);
        if (hasPrim(o, "blendRight")) blendRight = clamp(o.get("blendRight").getAsFloat(), 0f, 0.5f);
        if (hasPrim(o, "blendTop")) blendTop = clamp(o.get("blendTop").getAsFloat(), 0f, 0.5f);
        if (hasPrim(o, "blendBottom")) blendBottom = clamp(o.get("blendBottom").getAsFloat(), 0f, 0.5f);
        if (hasPrim(o, "blendGamma")) blendGamma = clamp(o.get("blendGamma").getAsFloat(), 0.5f, 4.0f);
        if (hasPrim(o, "blackLevel")) blackLevel = clamp(o.get("blackLevel").getAsFloat(), 0f, 0.25f);

        if (hasPrim(o, "brightness")) brightness = clamp(o.get("brightness").getAsFloat(), -0.5f, 0.5f);
        if (hasPrim(o, "contrast")) contrast = clamp(o.get("contrast").getAsFloat(), 0.5f, 1.5f);
        if (hasPrim(o, "gainR")) gainR = clamp(o.get("gainR").getAsFloat(), 0f, 1.5f);
        if (hasPrim(o, "gainG")) gainG = clamp(o.get("gainG").getAsFloat(), 0f, 1.5f);
        if (hasPrim(o, "gainB")) gainB = clamp(o.get("gainB").getAsFloat(), 0f, 1.5f);
        if (hasPrim(o, "minR")) minR = clamp(o.get("minR").getAsFloat(), 0f, 0.4f);
        if (hasPrim(o, "minG")) minG = clamp(o.get("minG").getAsFloat(), 0f, 0.4f);
        if (hasPrim(o, "minB")) minB = clamp(o.get("minB").getAsFloat(), 0f, 0.4f);
        if (hasPrim(o, "maskLoaded")) maskLoaded = o.get("maskLoaded").getAsBoolean();
        if (hasPrim(o, "maskName")) maskName = o.get("maskName").getAsString();
        if (hasPrim(o, "canvasOffsetX")) canvasOffsetX = Math.max(0, o.get("canvasOffsetX").getAsInt());
        if (hasPrim(o, "canvasOffsetY")) canvasOffsetY = Math.max(0, o.get("canvasOffsetY").getAsInt());
        if (hasPrim(o, "canvasTotalW")) canvasTotalW = Math.max(0, o.get("canvasTotalW").getAsInt());
        if (hasPrim(o, "canvasTotalH")) canvasTotalH = Math.max(0, o.get("canvasTotalH").getAsInt());

        if (hasPrim(o, "scalableLoaded")) scalableLoaded = o.get("scalableLoaded").getAsBoolean();
        if (hasPrim(o, "scalableName")) scalableName = o.get("scalableName").getAsString();
        if (hasPrim(o, "scalableWidth")) scalableWidth = Math.max(0, o.get("scalableWidth").getAsInt());
        if (hasPrim(o, "scalableHeight")) scalableHeight = Math.max(0, o.get("scalableHeight").getAsInt());
    }

    static ProjectionConfig load(File file) {
        ProjectionConfig cfg = new ProjectionConfig();
        if (file == null || !file.isFile()) return cfg;
        try {
            String raw = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            cfg.applyPatch(JsonParser.parseString(raw).getAsJsonObject());
        } catch (IOException | RuntimeException ignored) { }
        return cfg;
    }

    void save(File file) throws IOException {
        if (file == null) return;
        Files.write(file.toPath(), toJson().toString().getBytes(StandardCharsets.UTF_8));
    }

    private static boolean hasPrim(JsonObject o, String k) {
        return o.has(k) && o.get(k).isJsonPrimitive();
    }

    private static float clamp(float v, float lo, float hi) {
        return Float.isNaN(v) ? lo : Math.max(lo, Math.min(hi, v));
    }

    private static int clampInt(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
