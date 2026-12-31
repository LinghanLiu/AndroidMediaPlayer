package io.github.linghanliu.player;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import androidmediaplayer.playlist.MediaPlaylistStore;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/** Native Android studio renderer for editable Welcome Banner programs. */
final class WelcomeBannerRenderer {
    private WelcomeBannerRenderer() {}

    static Bitmap renderBitmap(MediaPlaylistStore store, File jsonFile,
                               int targetW, int targetH) throws IOException {
        long t0 = android.os.SystemClock.uptimeMillis();
        String raw = new String(Files.readAllBytes(jsonFile.toPath()), StandardCharsets.UTF_8);
        JsonObject cfg = JsonParser.parseString(raw).getAsJsonObject();

        int w = (targetW >= 320 && targetW <= 3840) ? targetW : 1920;
        int h = (targetH >= 240 && targetH <= 3840) ? targetH : 1080;
        int maxLong = Math.max(w, h);
        int maxShort = Math.min(w, h);
        if (maxLong > 1920 || maxShort > 1080) {
            float down = Math.min(1920f / maxLong, 1080f / maxShort);
            w = Math.max(320, Math.round(w * down));
            h = Math.max(240, Math.round(h * down));
        }
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        try {
            drawWelcome(bmp, store, cfg);
            android.util.Log.i("WelcomeBanner", "Rendered " + w + "x" + h + " in " +
                (android.os.SystemClock.uptimeMillis() - t0) + "ms");
            return bmp;
        } catch (RuntimeException e) {
            bmp.recycle();
            throw e;
        }
    }

    private static void drawWelcome(Bitmap bmp, MediaPlaylistStore store, JsonObject cfg) {
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        float scale = Math.min(w, h) / 1080f;
        Canvas canvas = new Canvas(bmp);

        // 1. Background (image with fit mode, solid, linear gradient with angle, or radial gradient)
        String bgType = str(cfg, "bgType", "radial");
        String bgImageId = str(cfg, "bgImageId", "");
        boolean drewImage = false;
        if ("image".equals(bgType) && !bgImageId.isEmpty() && store != null) {
            try (MediaPlaylistStore.MediaHold bgHold = store.holdMedia(bgImageId)) {
                Bitmap bgBmp = BitmapFactory.decodeFile(bgHold.file.getAbsolutePath());
                if (bgBmp != null) {
                    try {
                        float iw = bgBmp.getWidth();
                        float ih = bgBmp.getHeight();
                        if (iw > 0 && ih > 0) {
                            canvas.drawColor(parseColor(str(cfg, "bgColor2", "#020617"), 0xFF020617));
                            String fit = str(cfg, "bgFit", "cover");
                            RectF dst;
                            if ("fill".equals(fit)) {
                                dst = new RectF(0f, 0f, w, h);
                            } else if ("contain".equals(fit)) {
                                float bgScale = Math.min(w / iw, h / ih);
                                float dw = iw * bgScale, dh = ih * bgScale;
                                dst = new RectF((w - dw) / 2f, (h - dh) / 2f, (w + dw) / 2f, (h + dh) / 2f);
                            } else {
                                float bgScale = Math.max(w / iw, h / ih);
                                float dw = iw * bgScale, dh = ih * bgScale;
                                dst = new RectF((w - dw) / 2f, (h - dh) / 2f, (w + dw) / 2f, (h + dh) / 2f);
                            }
                            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
                            canvas.drawBitmap(bgBmp, null, dst, p);
                            int dimPct = clampInt(numInt(cfg, "bgDim", 35), 0, 90);
                            if (dimPct > 0) {
                                Paint dimPaint = new Paint();
                                dimPaint.setColor(Color.argb(Math.round(dimPct * 2.55f), 2, 6, 23));
                                canvas.drawRect(0, 0, w, h, dimPaint);
                            }
                            drewImage = true;
                        }
                    } finally {
                        bgBmp.recycle();
                    }
                }
            } catch (IOException | RuntimeException ignored) { }
        }

        if (!drewImage) {
            int c1 = parseColor(str(cfg, "bgColor1", "#991b1b"), 0xFF991B1B);
            int c2 = parseColor(str(cfg, "bgColor2", "#450a0a"), 0xFF450A0A);
            if ("solid".equals(bgType)) {
                canvas.drawColor(c1);
            } else if ("linear".equals(bgType)) {
                double rad = Math.toRadians(numFloat(cfg, "bgAngle", 135f));
                float dx = (float) Math.cos(rad) * w * 0.5f;
                float dy = (float) Math.sin(rad) * h * 0.5f;
                Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
                bgPaint.setShader(new LinearGradient(
                    w * 0.5f - dx, h * 0.5f - dy, w * 0.5f + dx, h * 0.5f + dy,
                    new int[]{c1, c2}, null, Shader.TileMode.CLAMP));
                canvas.drawRect(0, 0, w, h, bgPaint);
                applyTriangularDither(bmp);
            } else {
                Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
                bgPaint.setShader(new RadialGradient(
                    w * 0.5f, h * 0.45f, Math.max(1f, Math.max(w, h) * 0.65f),
                    new int[]{c1, c2}, null, Shader.TileMode.CLAMP));
                canvas.drawRect(0, 0, w, h, bgPaint);
                applyTriangularDither(bmp);
            }
        }

        // 2. Decorative frame overlay
        drawDecor(canvas, w, h, scale, str(cfg, "decor", "none"),
                  parseColor(str(cfg, "titleColor", "#fde047"), 0xFFFDE047));

        // 3. Independent Title & Subtitle blocks (with full backward compatibility for v1 flat configs)
        float legacyPosY = numFloat(cfg, "posY", 50f);
        float legacyLine = numFloat(cfg, "lineHeight", 1.35f);
        String legacyFont = str(cfg, "font", "sans");
        String legacyAlign = str(cfg, "align", "center");
        boolean legacyBold = bool(cfg, "bold", true);
        boolean legacyItalic = bool(cfg, "italic", false);
        boolean legacyShadow = bool(cfg, "shadow", true);
        boolean legacyStroke = bool(cfg, "stroke", false);

        String titleText = str(cfg, "title", "").replace("\r", "");
        String subText = str(cfg, "sub", "").replace("\r", "");

        boolean hasIndependentPos = cfg.has("titlePosY") || cfg.has("subPosY");
        float titlePosY = hasIndependentPos ? numFloat(cfg, "titlePosY", 44f) : (subText.trim().isEmpty() ? legacyPosY : legacyPosY - 8f);
        float subPosY = hasIndependentPos ? numFloat(cfg, "subPosY", 64f) : (legacyPosY + 14f);

        if (!titleText.trim().isEmpty()) {
            drawLayer(canvas, w, h, scale, titleText,
                str(cfg, "titleFont", legacyFont),
                str(cfg, "titleAlign", legacyAlign),
                numFloat(cfg, "titleSize", 108f),
                numFloat(cfg, "titleSpacing", 2f),
                numFloat(cfg, "titleLineHeight", legacyLine),
                numFloat(cfg, "titlePosX", 50f),
                titlePosY,
                parseColor(str(cfg, "titleColor", "#fde047"), 0xFFFDE047),
                bool(cfg, "titleBold", legacyBold),
                bool(cfg, "titleItalic", legacyItalic),
                bool(cfg, "titleShadow", legacyShadow),
                parseColor(str(cfg, "titleShadowColor", "#000000"), 0xFF000000),
                numFloat(cfg, "titleShadowBlur", 18f),
                numFloat(cfg, "titleShadowX", 0f),
                numFloat(cfg, "titleShadowY", 6f),
                bool(cfg, "titleStroke", legacyStroke),
                parseColor(str(cfg, "titleStrokeColor", "#000000"), 0xFF000000),
                numFloat(cfg, "titleStrokeWidth", 5f));
        }

        if (!subText.trim().isEmpty()) {
            drawLayer(canvas, w, h, scale, subText,
                str(cfg, "subFont", legacyFont),
                str(cfg, "subAlign", legacyAlign),
                numFloat(cfg, "subSize", 46f),
                numFloat(cfg, "subSpacing", 1f),
                numFloat(cfg, "subLineHeight", legacyLine),
                numFloat(cfg, "subPosX", 50f),
                subPosY,
                parseColor(str(cfg, "subColor", "#fef08a"), 0xFFFEF08A),
                bool(cfg, "subBold", false),
                bool(cfg, "subItalic", legacyItalic),
                bool(cfg, "subShadow", legacyShadow),
                parseColor(str(cfg, "subShadowColor", "#000000"), 0xFF000000),
                numFloat(cfg, "subShadowBlur", 10f),
                numFloat(cfg, "subShadowX", 0f),
                numFloat(cfg, "subShadowY", 4f),
                bool(cfg, "subStroke", false),
                parseColor(str(cfg, "subStrokeColor", "#000000"), 0xFF000000),
                numFloat(cfg, "subStrokeWidth", 3f));
        }
    }

    private static void drawDecor(Canvas canvas, int w, int h, float scale, String decor, int accent) {
        if (decor == null || "none".equals(decor) || decor.isEmpty()) return;
        int alphaAccent = (accent & 0x00FFFFFF) | 0x99000000;
        int softAccent = (accent & 0x00FFFFFF) | 0x44000000;
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setStyle(Paint.Style.STROKE);
        if ("goldFrame".equals(decor)) {
            float m1 = 44f * scale, m2 = 58f * scale;
            p.setColor(alphaAccent);
            p.setStrokeWidth(Math.max(2f, 3f * scale));
            canvas.drawRect(m1, m1, w - m1, h - m1, p);
            p.setColor(softAccent);
            p.setStrokeWidth(Math.max(1f, 1.5f * scale));
            canvas.drawRect(m2, m2, w - m2, h - m2, p);
        } else if ("corners".equals(decor)) {
            float m = 52f * scale, len = 84f * scale;
            p.setColor(alphaAccent);
            p.setStrokeWidth(Math.max(3f, 5f * scale));
            p.setStrokeCap(Paint.Cap.SQUARE);
            // TL, TR, BL, BR
            canvas.drawLine(m, m, m + len, m, p);
            canvas.drawLine(m, m, m, m + len, p);
            canvas.drawLine(w - m, m, w - m - len, m, p);
            canvas.drawLine(w - m, m, w - m, m + len, p);
            canvas.drawLine(m, h - m, m + len, h - m, p);
            canvas.drawLine(m, h - m, m, h - m - len, p);
            canvas.drawLine(w - m, h - m, w - m - len, h - m, p);
            canvas.drawLine(w - m, h - m, w - m, h - m - len, p);
        } else if ("bar".equals(decor)) {
            p.setStyle(Paint.Style.FILL);
            p.setColor(alphaAccent);
            float bh = Math.max(4f, 8f * scale);
            canvas.drawRect(0, 0, w, bh, p);
            canvas.drawRect(0, h - bh, w, h, p);
        }
    }

    private static void drawLayer(Canvas canvas, int w, int h, float scale, String rawText,
                                  String fontKey, String align, float sizePx, float spacingPx,
                                  float lineHeight, float posXPct, float posYPct, int color,
                                  boolean bold, boolean italic,
                                  boolean shadow, int shadowColor, float shadowBlur, float shadowX, float shadowY,
                                  boolean stroke, int strokeColor, float strokeWidth) {
        float textSize = Math.max(12f, sizePx * scale);
        float lineGap = Math.max(0.9f, Math.min(2.6f, lineHeight));
        String[] lines = rawText.split("\n", -1);
        float anchorX = w * Math.max(0.05f, Math.min(0.95f, posXPct / 100f));

        Paint.Align paintAlign = "left".equals(align) ? Paint.Align.LEFT
            : "right".equals(align) ? Paint.Align.RIGHT : Paint.Align.CENTER;
        int style = (bold ? Typeface.BOLD : Typeface.NORMAL) | (italic ? Typeface.ITALIC : Typeface.NORMAL);
        Typeface tf = Typeface.create(resolveTypeface(fontKey), style);

        Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
        fill.setTypeface(tf);
        fill.setTextSize(textSize);
        fill.setTextAlign(paintAlign);
        fill.setColor(color);
        if (Math.abs(spacingPx) > 0.01f) {
            fill.setLetterSpacing((spacingPx * scale) / textSize);
        }

        // Cross-orientation auto-fit: keep every line inside 6% horizontal safe margins so slides
        // authored in landscape (1920x1080) never clip off-screen when displayed in portrait (1080x1920).
        float marginX = w * 0.06f;
        float maxSafeW;
        if ("left".equals(align)) {
            maxSafeW = Math.max(w * 0.25f, (w - marginX) - anchorX);
        } else if ("right".equals(align)) {
            maxSafeW = Math.max(w * 0.25f, anchorX - marginX);
        } else {
            maxSafeW = Math.max(w * 0.25f, Math.min(anchorX - marginX, (w - marginX) - anchorX) * 2f);
        }
        float maxLineW = 0f;
        for (String line : lines) {
            if (line != null && !line.isEmpty()) {
                maxLineW = Math.max(maxLineW, fill.measureText(line));
            }
        }
        float fit = (maxLineW > maxSafeW && maxLineW > 0f) ? (maxSafeW / maxLineW) : 1f;
        float effScale = scale * fit;
        if (fit < 0.999f) {
            textSize = Math.max(12f, textSize * fit);
            fill.setTextSize(textSize);
            if (Math.abs(spacingPx) > 0.01f) {
                fill.setLetterSpacing((spacingPx * effScale) / textSize);
            }
        }

        float step = textSize * lineGap;
        float totalH = lines.length * step;
        float startY = h * Math.max(0.05f, Math.min(0.95f, posYPct / 100f)) - totalH / 2f + step * 0.5f;

        if (shadow) {
            int sc = (shadowColor & 0x00FFFFFF) | 0xB8000000;
            fill.setShadowLayer(Math.max(1f, shadowBlur * effScale), shadowX * effScale, shadowY * effScale, sc);
        }

        Paint strokePaint = null;
        if (stroke && strokeWidth > 0f) {
            strokePaint = new Paint(fill);
            strokePaint.clearShadowLayer();
            strokePaint.setStyle(Paint.Style.STROKE);
            strokePaint.setStrokeJoin(Paint.Join.ROUND);
            strokePaint.setStrokeWidth(Math.max(1.5f, strokeWidth * effScale * 2f));
            strokePaint.setColor(strokeColor);
        }

        Paint.FontMetrics fm = fill.getFontMetrics();
        float baselineOffset = -(fm.ascent + fm.descent) / 2f;
        float y = startY;
        for (String line : lines) {
            if (line != null && !line.isEmpty()) {
                float drawY = y + baselineOffset;
                if (strokePaint != null) canvas.drawText(line, anchorX, drawY, strokePaint);
                canvas.drawText(line, anchorX, drawY, fill);
            }
            y += step;
        }
    }

    /** Triangular-PDF dithering eliminates 8-bit HDMI gradient banding rings on TVs. */
    private static void applyTriangularDither(Bitmap bmp) {
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        int[] row = new int[w];
        int seed = 1337;
        for (int y = 0; y < h; y++) {
            bmp.getPixels(row, 0, w, 0, y, w, 1);
            for (int x = 0; x < w; x++) {
                seed = seed * 1664525 + 1013904223;
                int r1 = (seed >>> 16) & 0xff;
                seed = seed * 1664525 + 1013904223;
                int r2 = (seed >>> 16) & 0xff;
                int d = ((r1 - r2) * 3) >> 8;
                int px = row[x];
                int r = clampByte(((px >> 16) & 0xff) + d);
                int g = clampByte(((px >> 8) & 0xff) + d);
                int b = clampByte((px & 0xff) + d);
                row[x] = 0xFF000000 | (r << 16) | (g << 8) | b;
            }
            bmp.setPixels(row, 0, w, 0, y, w, 1);
        }
    }

    private static Typeface resolveTypeface(String key) {
        if ("serif".equals(key) || "kaiti".equals(key) || "fangsong".equals(key)) {
            return Typeface.SERIF;
        }
        return Typeface.SANS_SERIF;
    }

    private static int clampByte(int v) { return v < 0 ? 0 : (v > 255 ? 255 : v); }
    private static int clampInt(int v, int lo, int hi) { return Math.max(lo, Math.min(hi, v)); }

    private static int parseColor(String hex, int fallback) {
        try {
            return Color.parseColor(hex);
        } catch (IllegalArgumentException e) {
            return fallback;
        }
    }

    private static String str(JsonObject o, String k, String def) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : def;
    }

    private static boolean bool(JsonObject o, String k, boolean def) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsBoolean() : def;
    }

    private static int numInt(JsonObject o, String k, int def) {
        try { return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsInt() : def; }
        catch (RuntimeException e) { return def; }
    }

    private static float numFloat(JsonObject o, String k, float def) {
        try { return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsFloat() : def; }
        catch (RuntimeException e) { return def; }
    }
}
