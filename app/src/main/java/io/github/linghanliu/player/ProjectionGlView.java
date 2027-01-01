package io.github.linghanliu.player;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;
import android.opengl.GLUtils;
import android.opengl.Matrix;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import java.util.concurrent.atomic.AtomicInteger;
import javax.microedition.khronos.egl.EGL10;
import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.egl.EGLDisplay;
import javax.microedition.khronos.opengles.GL10;

/**
 * Zero-copy OpenGL ES 2.0 Projection Warping & Edge-Blending renderer tailored for ARM Mali-450 MP (RK3528).
 * Decoders (IjkPlayer, MediaCodec, NDI, AirPlay, Miracast) render directly into a hardware SurfaceTexture
 * (GL_TEXTURE_EXTERNAL_OES via DMA-BUF/GraphicBuffer with zero CPU copy), while still images / welcome
 * banners upload once to GL_TEXTURE_2D. Both pass through the exact same real-time mesh warp, 4-edge
 * gamma feathering, black-level lift, color gain, and optional alignment test-pattern shader.
 */
final class ProjectionGlView extends GLSurfaceView {
    private static final String TAG = "AmpProjGL";

    interface SurfaceListener {
        void onVideoSurfaceReady(Surface surface);
        void onVideoSurfaceDestroyed();
    }

    private final RendererImpl renderer;

    ProjectionGlView(Context context, SurfaceListener listener) {
        super(context);
        setEGLContextClientVersion(2);
        setEGLConfigChooser(new MsaaConfigChooser());
        setPreserveEGLContextOnPause(false);
        this.renderer = new RendererImpl(this, listener);
        setRenderer(this.renderer);
        setRenderMode(RENDERMODE_WHEN_DIRTY);
    }

    /** Selects crisp RGBA8888 without 4x MSAA fill-rate overhead on Mali-450 MP (grid AA uses trilinear mipmaps). */
    private static final class MsaaConfigChooser implements EGLConfigChooser {
        @Override public EGLConfig chooseConfig(EGL10 egl, EGLDisplay display) {
            int[] spec = {
                    EGL10.EGL_RED_SIZE, 8, EGL10.EGL_GREEN_SIZE, 8, EGL10.EGL_BLUE_SIZE, 8, EGL10.EGL_ALPHA_SIZE, 8,
                    EGL10.EGL_DEPTH_SIZE, 0, EGL10.EGL_STENCIL_SIZE, 0,
                    EGL10.EGL_RENDERABLE_TYPE, 4,
                    EGL10.EGL_NONE
            };
            int[] numConfig = new int[1];
            EGLConfig[] configs = new EGLConfig[1];
            if (egl.eglChooseConfig(display, spec, configs, 1, numConfig)
                    && numConfig[0] > 0 && configs[0] != null) {
                Log.i(TAG, "EGL config selected: RGBA8888 (fast 60fps mode)");
                return configs[0];
            }
            throw new IllegalStateException("No matching EGLConfig found.");
        }
    }

    void updateConfig(ProjectionConfig cfg) {
        renderer.updateConfig(cfg);
        requestRender();
    }

    void setScalableLut(ScalableMeshParser.LutData lut) {
        renderer.setScalableLut(lut);
        requestRender();
    }

    void setUserMask(Bitmap mask) {
        renderer.setUserMask(mask);
        requestRender();
    }

    void presentStill(Bitmap bitmap) {
        renderer.presentStill(bitmap);
        requestRender();
    }

    void setStillFill(boolean fill) {
        renderer.setStillFill(fill);
        requestRender();
    }

    void setVideoAspect(boolean fill, double ratio) {
        renderer.setVideoAspect(fill, ratio);
        requestRender();
    }

    void setVideoActive(boolean active) {
        renderer.setVideoActive(active);
        requestRender();
    }

    void setVideoSuppressed(boolean suppressed) {
        renderer.setVideoSuppressed(suppressed);
        requestRender();
    }

    void setVideoRotation(int degrees) {
        renderer.setVideoRotation(degrees);
        requestRender();
    }

    void setSourcePreSliced(boolean preSliced) {
        renderer.setSourcePreSliced(preSliced);
        requestRender();
    }

    void showNdiPlaceholder(String sourceName) {
        renderer.showNdiPlaceholder(sourceName);
        requestRender();
    }

    void clearNdiPlaceholder(boolean activateVideo) {
        renderer.clearNdiPlaceholder(activateVideo);
        requestRender();
    }

    Surface currentVideoSurface() {
        return renderer.currentVideoSurface();
    }

    /** Synchronously invalidates the SurfaceTexture-backed Surface before pausing/hiding the GL view. */
    void invalidateVideoSurface() {
        renderer.invalidateVideoSurface();
    }

    /** Recreates the SurfaceTexture/Surface cleanly after an RGA2 CPU-locked session so MediaCodec can reconnect. */
    void resetVideoSurface() {
        renderer.invalidateVideoSurface();
        queueEvent(renderer::recreateVideoSurface);
    }

    float measuredFps() {
        return renderer.measuredFps;
    }

    void releaseResources() {
        renderer.invalidateVideoSurface();
        queueEvent(renderer::releaseGl);
        renderer.stopFrameThread();
    }

    private static final class RendererImpl implements Renderer {
        private static final String VERT_SHADER =
                "attribute vec2 aPos;\n" +
                "attribute vec2 aTex;\n" +
                "attribute vec2 aBlend;\n" +
                "uniform highp mat4 uStMatrix;\n" +
                "varying vec2 vTex;\n" +
                "varying vec2 vBlend;\n" +
                "void main() {\n" +
                "  gl_Position = vec4(aPos, 0.0, 1.0);\n" +
                "  vec4 t = uStMatrix * vec4(aTex.x, aTex.y, 0.0, 1.0);\n" +
                "  vTex = t.xy;\n" +
                "  vBlend = aBlend;\n" +
                "}\n";

        private static final String FRAG_BODY =
                "varying vec2 vTex;\n" +
                "varying vec2 vBlend;\n" +
                "uniform mat4 uFragStMatrix;\n" +
                "uniform sampler2D uWarpTex;\n" +
                "uniform sampler2D uMaskTex;\n" +
                "uniform sampler2D uPatternTex;\n" +
                "uniform sampler2D uUserMaskTex;\n" +
                "uniform float uUseScalable;\n" +
                "uniform float uHasUserMask;\n" +
                "uniform vec4 uBlendEdges;\n" + // x=left, y=right, z=top, w=bottom
                "uniform vec2 uBlendParams;\n" + // x=gamma, y=blackLevel
                "uniform vec2 uColorBC;\n" +     // x=brightness, y=contrast
                "uniform vec3 uColorGain;\n" +   // max RGB white gain
                "uniform vec3 uColorMin;\n" +    // min RGB black-level floor
                "uniform float uTestPattern;\n" +
                "uniform float uHasContent;\n" +
                "uniform float uEdgeSmooth;\n" +
                "void main() {\n" +
                "  vec2 srcUv = vTex;\n" +
                "  float alpha = 1.0;\n" +
                "  if (uUseScalable > 0.5) {\n" +
                "    vec4 enc = texture2D(uWarpTex, vBlend);\n" +
                "    float su = (enc.r * 256.0 + enc.g) / 257.0;\n" +
                "    float sv = (enc.b * 256.0 + enc.a) / 257.0;\n" +
                "    srcUv = (uFragStMatrix * vec4(su, 1.0 - sv, 0.0, 1.0)).xy;\n" +
                "    alpha = texture2D(uMaskTex, vBlend).r;\n" +
                "  }\n" +
                "  vec3 col = vec3(0.0);\n" +
                "  if (uHasContent > 0.5) {\n" +
                "    col = sampleSource(srcUv);\n" +
                "    col = (col - 0.5) * uColorBC.y + 0.5 + uColorBC.x;\n" +
                "    col = clamp(col * uColorGain + uColorMin, 0.0, 1.0);\n" +
                "  }\n" +
                "  if (uTestPattern > 0.5) {\n" +
                "    vec2 tpCoord = vBlend;\n" +
                "    if (uUseScalable > 0.5) {\n" +
                "      vec4 enc = texture2D(uWarpTex, vBlend);\n" +
                "      tpCoord = vec2((enc.r * 256.0 + enc.g) / 257.0, (enc.b * 256.0 + enc.a) / 257.0);\n" +
                "    }\n" +
                "#ifdef GL_OES_standard_derivatives\n" +
                "    vec2 pdx = dFdx(tpCoord);\n" +
                "    vec2 pdy = dFdy(tpCoord);\n" +
                "    vec2 pt1 = pdx * 0.25 + pdy * 0.08;\n" +
                "    vec2 pt2 = pdx * 0.08 - pdy * 0.25;\n" +
                "    vec4 pat = 0.25 * (\n" +
                "      texture2D(uPatternTex, tpCoord + pt1) +\n" +
                "      texture2D(uPatternTex, tpCoord - pt1) +\n" +
                "      texture2D(uPatternTex, tpCoord + pt2) +\n" +
                "      texture2D(uPatternTex, tpCoord - pt2)\n" +
                "    );\n" +
                "#else\n" +
                "    vec4 pat = texture2D(uPatternTex, tpCoord);\n" +
                "#endif\n" +
                "    vec3 patCol = clamp(((pat.rgb - 0.5) * uColorBC.y + 0.5 + uColorBC.x) * uColorGain + uColorMin, 0.0, 1.0);\n" +
                "    col = mix(col * 0.45 + vec3(0.02, 0.03, 0.06), patCol, pat.a);\n" +
                "  }\n" +
                "  if (uUseScalable < 0.5) {\n" +
                "    if (uBlendEdges.x > 0.001) alpha *= pow(clamp(vBlend.x / uBlendEdges.x, 0.0, 1.0), uBlendParams.x);\n" +
                "    if (uBlendEdges.y > 0.001) alpha *= pow(clamp((1.0 - vBlend.x) / uBlendEdges.y, 0.0, 1.0), uBlendParams.x);\n" +
                "    if (uBlendEdges.z > 0.001) alpha *= pow(clamp(vBlend.y / uBlendEdges.z, 0.0, 1.0), uBlendParams.x);\n" +
                "    if (uBlendEdges.w > 0.001) alpha *= pow(clamp((1.0 - vBlend.y) / uBlendEdges.w, 0.0, 1.0), uBlendParams.x);\n" +
                "#ifdef GL_OES_standard_derivatives\n" +
                "    if (uEdgeSmooth > 0.5) {\n" +
                "      vec2 eDist = min(vBlend, 1.0 - vBlend);\n" +
                "      vec2 eFw = max(fwidth(vBlend), vec2(0.0001));\n" +
                "      vec2 eAa = smoothstep(vec2(0.0), eFw * 1.25, eDist);\n" +
                "      alpha *= (eAa.x * eAa.y);\n" +
                "    }\n" +
                "#endif\n" +
                "  }\n" +
                "  if (uHasUserMask > 0.5) {\n" +
                "    alpha *= texture2D(uUserMaskTex, vBlend).r;\n" +
                "  }\n" +
                "  float lift = uBlendParams.y * alpha;\n" +
                "  col = clamp(col * alpha + vec3(lift), 0.0, 1.0);\n" +
                "  gl_FragColor = vec4(col, 1.0);\n" +
                "}\n";

        private static final String OES_SAMPLE_FN =
                "vec3 sampleSource(vec2 uv) {\n" +
                "  if (uv.x < -0.0005 || uv.x > 1.0005 || uv.y < -0.0005 || uv.y > 1.0005) return vec3(0.0);\n" +
                "  return texture2D(uTex, uv).rgb;\n" +
                "}\n";

        private static final String FRAG_PRECISION =
                "#ifdef GL_FRAGMENT_PRECISION_HIGH\n" +
                "precision highp float;\n" +
                "#else\n" +
                "precision mediump float;\n" +
                "#endif\n";

        private static final String FRAG_OES =
                "#extension GL_OES_EGL_image_external : require\n" +
                "#extension GL_OES_standard_derivatives : enable\n" +
                FRAG_PRECISION +
                "uniform samplerExternalOES uTex;\n" +
                OES_SAMPLE_FN +
                FRAG_BODY;

        /** Builds FP24-direct-lookup video shader; edgeAa=false omits GL_OES_standard_derivatives for peak 60fps. */
        private static String buildFragOesFast(boolean edgeAa) {
            return "#extension GL_OES_EGL_image_external : require\n" +
                    (edgeAa ? "#extension GL_OES_standard_derivatives : enable\n" : "") +
                    FRAG_PRECISION +
                    "varying vec2 vTex;\n" +
                    "varying vec2 vBlend;\n" +
                    "uniform samplerExternalOES uTex;\n" +
                    "uniform vec4 uBlendEdges;\n" +
                    "uniform vec2 uBlendParams;\n" +
                    "uniform vec2 uColorBC;\n" +
                    "uniform vec3 uColorGain;\n" +
                    "uniform vec3 uColorMin;\n" +
                    "uniform float uHasBlend;\n" +
                    "void main() {\n" +
                    "  vec3 col = texture2D(uTex, vTex).rgb;\n" +
                    "  float inBounds = step(-0.0005, vTex.x) * step(vTex.x, 1.0005) * step(-0.0005, vTex.y) * step(vTex.y, 1.0005);\n" +
                    "  col = clamp(((col - 0.5) * uColorBC.y + 0.5 + uColorBC.x) * uColorGain + uColorMin, 0.0, 1.0) * inBounds;\n" +
                    "  float a = 1.0;\n" +
                    "  if (uHasBlend > 0.5) {\n" +
                    "    if (uBlendEdges.x > 0.001 && vBlend.x < uBlendEdges.x) a *= pow(clamp(vBlend.x / uBlendEdges.x, 0.0, 1.0), uBlendParams.x);\n" +
                    "    if (uBlendEdges.y > 0.001 && (1.0 - vBlend.x) < uBlendEdges.y) a *= pow(clamp((1.0 - vBlend.x) / uBlendEdges.y, 0.0, 1.0), uBlendParams.x);\n" +
                    "    if (uBlendEdges.z > 0.001 && vBlend.y < uBlendEdges.z) a *= pow(clamp(vBlend.y / uBlendEdges.z, 0.0, 1.0), uBlendParams.x);\n" +
                    "    if (uBlendEdges.w > 0.001 && (1.0 - vBlend.y) < uBlendEdges.w) a *= pow(clamp((1.0 - vBlend.y) / uBlendEdges.w, 0.0, 1.0), uBlendParams.x);\n" +
                    "  }\n" +
                    (edgeAa ? ("#ifdef GL_OES_standard_derivatives\n" +
                            "  vec2 eDist = min(vBlend, 1.0 - vBlend);\n" +
                            "  vec2 eFw = max(fwidth(vBlend), vec2(0.0001));\n" +
                            "  vec2 eAa = smoothstep(vec2(0.0), eFw * 1.25, eDist);\n" +
                            "  a *= (eAa.x * eAa.y);\n" +
                            "#endif\n") : "") +
                    "  if (uHasBlend > 0.5) {\n" +
                    "    col = clamp(col * a + vec3(uBlendParams.y * a), 0.0, 1.0);\n" +
                    "  } else {\n" +
                    "    col *= a;\n" +
                    "  }\n" +
                    "  gl_FragColor = vec4(col, 1.0);\n" +
                    "}\n";
        }

        /** Ultra-lightweight FP24-direct-lookup OES passthrough shader for 4K60 video (no blend / color / mask / fwidth). */
        private static final String FRAG_OES_PASSTHROUGH =
                "#extension GL_OES_EGL_image_external : require\n" +
                FRAG_PRECISION +
                "varying vec2 vTex;\n" +
                "uniform samplerExternalOES uTex;\n" +
                "void main() {\n" +
                "  vec3 col = texture2D(uTex, vTex).rgb;\n" +
                "  float inBounds = step(-0.0005, vTex.x) * step(vTex.x, 1.0005) * step(-0.0005, vTex.y) * step(vTex.y, 1.0005);\n" +
                "  gl_FragColor = vec4(col * inBounds, 1.0);\n" +
                "}\n";

        private static final String FRAG_2D =
                "#extension GL_OES_standard_derivatives : enable\n" +
                FRAG_PRECISION +
                "uniform sampler2D uTex;\n" +
                "vec3 sampleSource(vec2 uv) {\n" +
                "  if (uv.x < -0.0005 || uv.x > 1.0005 || uv.y < -0.0005 || uv.y > 1.0005) return vec3(0.0);\n" +
                "  return texture2D(uTex, uv).rgb;\n" +
                "}\n" +
                FRAG_BODY;

        /**
         * Production Anisotropic 4-Tap FP24 Direct Lookup Vertex Shader for still images & welcome banners.
         * Uses exact FP32 per-vertex screen-space -> UV inverse Jacobian (aOff1, aOff2) to generate 4 unmodified
         * direct varyings (vTex0..vTex3), keeping Mali Utgard's FP24 direct texture lookup fast path active!
         */
        private static final String VERT_SHADER_2D_ANISO =
                "attribute vec2 aPos;\n" +
                "attribute vec2 aTex;\n" +
                "attribute vec2 aBlend;\n" +
                "attribute vec2 aOff1;\n" +
                "attribute vec2 aOff2;\n" +
                "uniform highp mat4 uStMatrix;\n" +
                "varying vec2 vTex;\n" +
                "varying vec2 vTex0;\n" +
                "varying vec2 vTex1;\n" +
                "varying vec2 vTex2;\n" +
                "varying vec2 vTex3;\n" +
                "varying vec2 vBlend;\n" +
                "void main() {\n" +
                "  gl_Position = vec4(aPos, 0.0, 1.0);\n" +
                "  highp vec2 uv = (uStMatrix * vec4(aTex.x, aTex.y, 0.0, 1.0)).xy;\n" +
                "  highp vec2 o1 = (uStMatrix * vec4(aOff1.x, aOff1.y, 0.0, 0.0)).xy;\n" +
                "  highp vec2 o2 = (uStMatrix * vec4(aOff2.x, aOff2.y, 0.0, 0.0)).xy;\n" +
                "  vTex = uv;\n" +
                "  vTex0 = uv + o1;\n" +
                "  vTex1 = uv - o1;\n" +
                "  vTex2 = uv + o2;\n" +
                "  vTex3 = uv - o2;\n" +
                "  vBlend = aBlend;\n" +
                "}\n";

        /** Builds Anisotropic 4-Tap FP24 Direct Lookup still-image shader with optional outer-silhouette AA. */
        private static String buildFrag2dAniso(boolean edgeAa) {
            return (edgeAa ? "#extension GL_OES_standard_derivatives : enable\n" : "") +
                    FRAG_PRECISION +
                    "varying vec2 vTex;\n" +
                    "varying vec2 vTex0;\n" +
                    "varying vec2 vTex1;\n" +
                    "varying vec2 vTex2;\n" +
                    "varying vec2 vTex3;\n" +
                    "varying vec2 vBlend;\n" +
                    "uniform sampler2D uTex;\n" +
                    "uniform vec4 uBlendEdges;\n" +
                    "uniform vec2 uBlendParams;\n" +
                    "uniform vec2 uColorBC;\n" +
                    "uniform vec3 uColorGain;\n" +
                    "uniform vec3 uColorMin;\n" +
                    "uniform float uHasBlend;\n" +
                    "void main() {\n" +
                    "  vec3 col = 0.25 * (\n" +
                    "    texture2D(uTex, vTex0).rgb +\n" +
                    "    texture2D(uTex, vTex1).rgb +\n" +
                    "    texture2D(uTex, vTex2).rgb +\n" +
                    "    texture2D(uTex, vTex3).rgb\n" +
                    "  );\n" +
                    "  float inBounds = step(-0.0005, vTex.x) * step(vTex.x, 1.0005) * step(-0.0005, vTex.y) * step(vTex.y, 1.0005);\n" +
                    "  col = clamp(((col - 0.5) * uColorBC.y + 0.5 + uColorBC.x) * uColorGain + uColorMin, 0.0, 1.0) * inBounds;\n" +
                    "  float a = 1.0;\n" +
                    "  if (uHasBlend > 0.5) {\n" +
                    "    if (uBlendEdges.x > 0.001 && vBlend.x < uBlendEdges.x) a *= pow(clamp(vBlend.x / uBlendEdges.x, 0.0, 1.0), uBlendParams.x);\n" +
                    "    if (uBlendEdges.y > 0.001 && (1.0 - vBlend.x) < uBlendEdges.y) a *= pow(clamp((1.0 - vBlend.x) / uBlendEdges.y, 0.0, 1.0), uBlendParams.x);\n" +
                    "    if (uBlendEdges.z > 0.001 && vBlend.y < uBlendEdges.z) a *= pow(clamp(vBlend.y / uBlendEdges.z, 0.0, 1.0), uBlendParams.x);\n" +
                    "    if (uBlendEdges.w > 0.001 && (1.0 - vBlend.y) < uBlendEdges.w) a *= pow(clamp((1.0 - vBlend.y) / uBlendEdges.w, 0.0, 1.0), uBlendParams.x);\n" +
                    "  }\n" +
                    (edgeAa ? ("#ifdef GL_OES_standard_derivatives\n" +
                            "  vec2 eDist = min(vBlend, 1.0 - vBlend);\n" +
                            "  vec2 eFw = max(fwidth(vBlend), vec2(0.0001));\n" +
                            "  vec2 eAa = smoothstep(vec2(0.0), eFw * 1.25, eDist);\n" +
                            "  a *= (eAa.x * eAa.y);\n" +
                            "#endif\n") : "") +
                    "  if (uHasBlend > 0.5) {\n" +
                    "    col = clamp(col * a + vec3(uBlendParams.y * a), 0.0, 1.0);\n" +
                    "  } else {\n" +
                    "    col *= a;\n" +
                    "  }\n" +
                    "  gl_FragColor = vec4(col, 1.0);\n" +
                    "}\n";
        }

        private static final class ProgramLocs {
            final int prog;
            final int uTex, uWarp, uMask, uPat, uUserMask, uUseSc, uHasUM, uSt, uFragSt;
            final int uEdges, uParams, uBC, uGain, uMin, uTP, uHas, uHasBlend, uEdgeSmooth;
            final int aPos, aTex, aBlend, aOff1, aOff2;

            ProgramLocs(int prog) {
                this.prog = prog;
                uTex = prog != 0 ? GLES20.glGetUniformLocation(prog, "uTex") : -1;
                uWarp = prog != 0 ? GLES20.glGetUniformLocation(prog, "uWarpTex") : -1;
                uMask = prog != 0 ? GLES20.glGetUniformLocation(prog, "uMaskTex") : -1;
                uPat = prog != 0 ? GLES20.glGetUniformLocation(prog, "uPatternTex") : -1;
                uUserMask = prog != 0 ? GLES20.glGetUniformLocation(prog, "uUserMaskTex") : -1;
                uUseSc = prog != 0 ? GLES20.glGetUniformLocation(prog, "uUseScalable") : -1;
                uHasUM = prog != 0 ? GLES20.glGetUniformLocation(prog, "uHasUserMask") : -1;
                uSt = prog != 0 ? GLES20.glGetUniformLocation(prog, "uStMatrix") : -1;
                uFragSt = prog != 0 ? GLES20.glGetUniformLocation(prog, "uFragStMatrix") : -1;
                uEdges = prog != 0 ? GLES20.glGetUniformLocation(prog, "uBlendEdges") : -1;
                uParams = prog != 0 ? GLES20.glGetUniformLocation(prog, "uBlendParams") : -1;
                uBC = prog != 0 ? GLES20.glGetUniformLocation(prog, "uColorBC") : -1;
                uGain = prog != 0 ? GLES20.glGetUniformLocation(prog, "uColorGain") : -1;
                uMin = prog != 0 ? GLES20.glGetUniformLocation(prog, "uColorMin") : -1;
                uTP = prog != 0 ? GLES20.glGetUniformLocation(prog, "uTestPattern") : -1;
                uHas = prog != 0 ? GLES20.glGetUniformLocation(prog, "uHasContent") : -1;
                uHasBlend = prog != 0 ? GLES20.glGetUniformLocation(prog, "uHasBlend") : -1;
                uEdgeSmooth = prog != 0 ? GLES20.glGetUniformLocation(prog, "uEdgeSmooth") : -1;
                aPos = prog != 0 ? GLES20.glGetAttribLocation(prog, "aPos") : -1;
                aTex = prog != 0 ? GLES20.glGetAttribLocation(prog, "aTex") : -1;
                aBlend = prog != 0 ? GLES20.glGetAttribLocation(prog, "aBlend") : -1;
                aOff1 = prog != 0 ? GLES20.glGetAttribLocation(prog, "aOff1") : -1;
                aOff2 = prog != 0 ? GLES20.glGetAttribLocation(prog, "aOff2") : -1;
            }
        }

        private final GLSurfaceView hostView;
        private final SurfaceListener listener;
        private final Object stateLock = new Object();
        private final Object surfaceLock = new Object();
        private final HandlerThread frameThread;
        private final Handler frameHandler;
        private final AtomicInteger pendingVideoFrames = new AtomicInteger(0);
        private ProjectionConfig config = new ProjectionConfig();
        private boolean meshDirty = true;
        private volatile boolean videoActive = false;
        private volatile boolean videoSuppressed = false;
        private volatile boolean sourcePreSliced = false;
        private volatile int videoRotationDegrees = 0;
        private volatile double videoAspectRatio = 0d;
        private volatile boolean videoFill = false;
        private volatile double stillAspectRatio = 0d;
        private volatile boolean stillModeActive = false;
        private volatile boolean ndiPlaceholderActive = false;
        private volatile boolean videoFrameLatched = false;
        private volatile Bitmap pendingStill = null;
        private volatile boolean stillFill = false;
        private volatile boolean stillDirty = false;
        private volatile boolean hasStillTexture = false;
        private ScalableMeshParser.LutData pendingLut = null;
        private boolean lutDirty = false;
        private boolean hasScalableLut = false;
        private Bitmap pendingUserMask = null;
        private boolean userMaskDirty = false;
        private boolean hasUserMask = false;
        private boolean patternDirty = true;
        private boolean npotMipmapSupported = false;
        private String lastPatternKey = "";
        volatile float measuredFps = 0f;

        private ProgramLocs locOes, locOesFast, locOesFastAa, locOesPass, loc2d, loc2dAniso, loc2dAnisoAa;
        private int texOes, tex2d, texWarpLut, texMaskLut, texPattern, texUserMask;
        private int vboMesh, iboMesh, vboQuad;
        private SurfaceTexture surfaceTexture;
        private volatile Surface videoSurface;
        private final float[] stMatrix = new float[16];
        private final float[] rotMatrix = new float[16];
        private final float[] aspectMatrix = new float[16];
        private final float[] tmpMatrix = new float[16];
        private final float[] effectiveStMatrix = new float[16];
        private final float[] identityMatrix = new float[16];
        private FloatBuffer vertexBuffer;
        private ShortBuffer indexBuffer;
        private FloatBuffer quadVertexBuffer;
        private boolean vboMeshAllocated = false;
        private int meshSubdivX = 48;  // 1920 / 40px (medium default)
        private int meshSubdivY = 27;  // 1080 / 40px (medium default)
        private float[] cachedMeshData;
        // Precomputed 1D control-point skinning weights (equivalent to Unity SkinnedMesh BoneWeights)
        private int cachedBasisCols = -1, cachedBasisRows = -1;
        private int cachedBasisSubX = -1, cachedBasisSubY = -1;
        private boolean cachedBasisCurve = false;
        private int[] basisColIdx;   // [MESH_SUBDIV_X+1][4]
        private float[] basisColW;   // [MESH_SUBDIV_X+1][4]
        private int[] basisRowIdx;   // [MESH_SUBDIV_Y+1][4]
        private float[] basisRowW;   // [MESH_SUBDIV_Y+1][4]
        private float[] rowEvalX;    // scratch [4]
        private float[] rowEvalY;    // scratch [4]
        private int indexCount;
        private int surfaceW = 1920, surfaceH = 1080;
        private long fpsWindowStartMs = 0L;
        private int fpsFrameCount = 0;

        RendererImpl(GLSurfaceView hostView, SurfaceListener listener) {
            this.hostView = hostView;
            this.listener = listener;
            this.frameThread = new HandlerThread("AMP-gl-frame", Process.THREAD_PRIORITY_DISPLAY);
            this.frameThread.start();
            this.frameHandler = new Handler(this.frameThread.getLooper());
            Matrix.setIdentityM(stMatrix, 0);
            Matrix.setIdentityM(identityMatrix, 0);
        }

        void stopFrameThread() {
            try { frameThread.quitSafely(); } catch (RuntimeException ignored) { }
        }

        void invalidateVideoSurface() {
            Surface oldSurf;
            SurfaceTexture oldSt;
            synchronized (surfaceLock) {
                oldSurf = videoSurface;
                oldSt = surfaceTexture;
                videoSurface = null;
                surfaceTexture = null;
                pendingVideoFrames.set(0);
            }
            if (oldSt != null) {
                try { oldSt.setOnFrameAvailableListener(null); } catch (RuntimeException ignored) { }
            }
            if (oldSurf != null) {
                try { oldSurf.release(); } catch (RuntimeException ignored) { }
            }
            if (oldSt != null) {
                try { oldSt.release(); } catch (RuntimeException ignored) { }
            }
        }

        void updateConfig(ProjectionConfig next) {
            synchronized (stateLock) {
                config = next != null ? next.copy() : new ProjectionConfig();
                meshDirty = true;
            }
        }

        void setScalableLut(ScalableMeshParser.LutData lut) {
            synchronized (stateLock) {
                pendingLut = lut;
                lutDirty = true;
            }
        }

        void setUserMask(Bitmap mask) {
            synchronized (stateLock) {
                pendingUserMask = mask;
                userMaskDirty = true;
            }
        }

        void presentStill(Bitmap bmp) {
            synchronized (stateLock) {
                pendingStill = bmp;
                stillDirty = true;
                if (bmp != null && bmp.getWidth() > 0 && bmp.getHeight() > 0) {
                    stillAspectRatio = (double) bmp.getWidth() / bmp.getHeight();
                    stillModeActive = true;
                    ndiPlaceholderActive = false;
                    videoActive = false;
                    videoSuppressed = false;
                    videoFrameLatched = false;
                } else {
                    stillModeActive = false;
                }
            }
        }

        void setStillFill(boolean fill) {
            synchronized (stateLock) {
                stillFill = fill;
            }
        }

        void setVideoAspect(boolean fill, double ratio) {
            videoFill = fill;
            videoAspectRatio = ratio;
        }

        void setVideoActive(boolean active) {
            synchronized (stateLock) {
                if (active) {
                    stillModeActive = false;
                    hasStillTexture = false;
                    // Only reveal video once a real decoded frame has been latched into texOes.
                    if (!ndiPlaceholderActive && !videoSuppressed) {
                        videoActive = true;
                    }
                } else {
                    stillModeActive = true;
                    videoActive = false;
                    videoFrameLatched = false;
                }
            }
        }

        void setVideoSuppressed(boolean suppressed) {
            synchronized (stateLock) {
                videoSuppressed = suppressed;
                if (suppressed) {
                    videoActive = false;
                    videoFrameLatched = false;
                }
            }
        }

        void setVideoRotation(int degrees) {
            videoRotationDegrees = ((degrees % 360) + 360) % 360;
        }

        void setSourcePreSliced(boolean preSliced) {
            synchronized (stateLock) {
                if (this.sourcePreSliced != preSliced) {
                    this.sourcePreSliced = preSliced;
                    this.meshDirty = true;
                }
            }
        }

        void showNdiPlaceholder(String sourceName) {
            Bitmap bmp = buildNdiPlaceholderBitmap(sourceName);
            synchronized (stateLock) {
                ndiPlaceholderActive = true;
                stillModeActive = false;
                videoSuppressed = false;
                videoActive = false;
                videoFrameLatched = false;
                pendingStill = bmp;
                stillDirty = true;
            }
        }

        void clearNdiPlaceholder(boolean activateVideo) {
            synchronized (stateLock) {
                if (!ndiPlaceholderActive) return;
                ndiPlaceholderActive = false;
                if (activateVideo) {
                    stillModeActive = false;
                    videoActive = true;
                    // Keep placeholder visible until updateTexImage() latches a real NDI frame
                    // so uninitialized YUV(0,0,0) green buffers can never be sampled!
                    if (videoFrameLatched) {
                        hasStillTexture = false;
                    }
                }
            }
        }

        private static Bitmap buildNdiPlaceholderBitmap(String sourceName) {
            int w = 1920, h = 1080;
            Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas cv = new Canvas(bmp);
            cv.drawColor(0xFF0A0F18);

            Paint badgeBg = new Paint(Paint.ANTI_ALIAS_FLAG);
            badgeBg.setColor(0x2610B981);
            Paint badgeBorder = new Paint(Paint.ANTI_ALIAS_FLAG);
            badgeBorder.setStyle(Paint.Style.STROKE);
            badgeBorder.setStrokeWidth(3f);
            badgeBorder.setColor(0x9934D399);

            Paint badgeTxt = new Paint(Paint.ANTI_ALIAS_FLAG);
            badgeTxt.setColor(0xFF34D399);
            badgeTxt.setTextSize(34f);
            badgeTxt.setTypeface(Typeface.DEFAULT_BOLD);
            badgeTxt.setLetterSpacing(0.18f);
            badgeTxt.setTextAlign(Paint.Align.CENTER);

            String badge = "NDI LIVE";
            float bw = badgeTxt.measureText(badge) + 88f;
            float bh = 68f;
            float bx = w * 0.5f;
            float by = h * 0.5f - 108f;
            android.graphics.RectF pill = new android.graphics.RectF(bx - bw * 0.5f, by - bh * 0.5f, bx + bw * 0.5f, by + bh * 0.5f);
            cv.drawRoundRect(pill, bh * 0.5f, bh * 0.5f, badgeBg);
            cv.drawRoundRect(pill, bh * 0.5f, bh * 0.5f, badgeBorder);
            cv.drawText(badge, bx, by + 12f, badgeTxt);

            Paint titleTxt = new Paint(Paint.ANTI_ALIAS_FLAG);
            titleTxt.setColor(0xFFF1F5F9);
            titleTxt.setTextSize(60f);
            titleTxt.setTypeface(Typeface.DEFAULT_BOLD);
            titleTxt.setTextAlign(Paint.Align.CENTER);
            cv.drawText("正在接入 NDI 实时信号…", w * 0.5f, h * 0.5f + 16f, titleTxt);

            if (sourceName != null && !sourceName.isEmpty()) {
                Paint subTxt = new Paint(Paint.ANTI_ALIAS_FLAG);
                subTxt.setColor(0xFF94A3B8);
                subTxt.setTextSize(34f);
                subTxt.setTextAlign(Paint.Align.CENTER);
                cv.drawText(sourceName, w * 0.5f, h * 0.5f + 86f, subTxt);
            }
            return bmp;
        }

        Surface currentVideoSurface() {
            return videoSurface;
        }

        @Override public void onSurfaceCreated(GL10 gl, EGLConfig eglConfig) {
            String rendererStr = GLES20.glGetString(GLES20.GL_RENDERER);
            String versionStr = GLES20.glGetString(GLES20.GL_VERSION);
            String exts = GLES20.glGetString(GLES20.GL_EXTENSIONS);
            npotMipmapSupported = exts != null && exts.contains("GL_OES_texture_npot");
            Log.i(TAG, "OpenGL ready: renderer=" + rendererStr + " version=" + versionStr + " npotMipmap=" + npotMipmapSupported);

            GLES20.glDisable(GLES20.GL_DEPTH_TEST);
            GLES20.glDisable(GLES20.GL_STENCIL_TEST);
            GLES20.glDisable(GLES20.GL_BLEND);
            GLES20.glDisable(GLES20.GL_DITHER);
            GLES20.glDepthMask(false);

            locOes = new ProgramLocs(linkProgram(VERT_SHADER, FRAG_OES));
            locOesFast = new ProgramLocs(linkProgram(VERT_SHADER, buildFragOesFast(false)));
            locOesFastAa = new ProgramLocs(linkProgram(VERT_SHADER, buildFragOesFast(true)));
            locOesPass = new ProgramLocs(linkProgram(VERT_SHADER, FRAG_OES_PASSTHROUGH));
            loc2d = new ProgramLocs(linkProgram(VERT_SHADER, FRAG_2D));
            loc2dAniso = new ProgramLocs(linkProgram(VERT_SHADER_2D_ANISO, buildFrag2dAniso(false)));
            loc2dAnisoAa = new ProgramLocs(linkProgram(VERT_SHADER_2D_ANISO, buildFrag2dAniso(true)));

            int[] bufs = new int[3];
            GLES20.glGenBuffers(3, bufs, 0);
            vboMesh = bufs[0];
            iboMesh = bufs[1];
            vboQuad = bufs[2];
            vboMeshAllocated = false;

            int[] tex = new int[6];
            GLES20.glGenTextures(6, tex, 0);
            texOes = tex[0];
            tex2d = tex[1];
            texWarpLut = tex[2];
            texMaskLut = tex[3];
            texPattern = tex[4];
            texUserMask = tex[5];

            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texOes);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex2d);
            // Use full-res GL_LINEAR (no half-res mipmap blur) paired with 4-tap RGSS in FRAG_2D for crisp line-art & text.
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texWarpLut);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texMaskLut);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texPattern);
            // Use full-res GL_LINEAR (no Mipmap half-res blur) combined with 4-tap RGSS in shader for razor-sharp text & grid lines!
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            patternDirty = true;
            lastPatternKey = "";

            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texUserMask);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            synchronized (stateLock) {
                if (pendingUserMask != null) userMaskDirty = true;
            }

            recreateVideoSurface();
            buildIndices();
            buildFullscreenQuad();
            synchronized (stateLock) {
                meshDirty = true;
                if (pendingStill != null) stillDirty = true;
                if (pendingLut != null) lutDirty = true;
                if (pendingUserMask != null) userMaskDirty = true;
            }
        }

        void recreateVideoSurface() {
            invalidateVideoSurface();
            if (texOes == 0) return;
            videoFrameLatched = false;
            SurfaceTexture newSt = new SurfaceTexture(texOes);
            newSt.setOnFrameAvailableListener(st -> {
                pendingVideoFrames.incrementAndGet();
                if (!stillModeActive && !ndiPlaceholderActive && !videoSuppressed) {
                    videoActive = true;
                }
                hostView.requestRender();
            }, frameHandler);
            Surface newSurf = new Surface(newSt);
            synchronized (surfaceLock) {
                surfaceTexture = newSt;
                videoSurface = newSurf;
            }
            if (listener != null) {
                hostView.post(() -> listener.onVideoSurfaceReady(newSurf));
            }
        }

        @Override public void onSurfaceChanged(GL10 gl, int width, int height) {
            surfaceW = Math.max(1, width);
            surfaceH = Math.max(1, height);
            synchronized (stateLock) {
                meshDirty = true;
            }
            patternDirty = true;
            GLES20.glViewport(0, 0, surfaceW, surfaceH);
            synchronized (surfaceLock) {
                if (surfaceTexture != null && width > 0 && height > 0) {
                    try { surfaceTexture.setDefaultBufferSize(width, height); } catch (RuntimeException ignored) { }
                }
            }
        }

        @Override public void onDrawFrame(GL10 gl) {
            int pending = pendingVideoFrames.getAndSet(0);
            if (pending > 0) {
                synchronized (surfaceLock) {
                    if (surfaceTexture != null) {
                        try {
                            surfaceTexture.updateTexImage();
                            surfaceTexture.getTransformMatrix(stMatrix);
                            if (!stillModeActive && !videoSuppressed) {
                                videoFrameLatched = true;
                            }
                        } catch (RuntimeException e) {
                            Log.w(TAG, "updateTexImage failed: " + e.getMessage());
                        }
                    }
                }
            }

            ProjectionConfig cfg;
            boolean rebuildMesh;
            Bitmap uploadStill = null;
            boolean doStillUpdate = false;
            ScalableMeshParser.LutData uploadLut = null;
            boolean doLutUpdate = false;
            Bitmap uploadMask = null;
            boolean doMaskUpdate = false;
            boolean useVideo;
            boolean suppressed;
            boolean fillStill;
            synchronized (stateLock) {
                cfg = config;
                rebuildMesh = meshDirty;
                meshDirty = false;
                if (stillDirty) {
                    uploadStill = pendingStill;
                    stillDirty = false;
                    doStillUpdate = true;
                }
                if (lutDirty) {
                    uploadLut = pendingLut;
                    lutDirty = false;
                    doLutUpdate = true;
                }
                if (userMaskDirty) {
                    uploadMask = pendingUserMask;
                    userMaskDirty = false;
                    doMaskUpdate = true;
                }
                useVideo = videoActive;
                suppressed = videoSuppressed;
                fillStill = stillFill;
            }

            if (doStillUpdate) {
                if (uploadStill != null && !uploadStill.isRecycled()) {
                    Bitmap glBmp = ensureGlTextureBitmap(uploadStill);
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex2d);
                    GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, glBmp, 0);
                    if (glBmp != uploadStill) glBmp.recycle();
                    hasStillTexture = true;
                } else {
                    hasStillTexture = false;
                }
            }

            if (doLutUpdate) {
                if (uploadLut != null && uploadLut.width > 0 && uploadLut.height > 0
                        && uploadLut.warpRgba != null && uploadLut.maskLuma != null) {
                    long t0 = SystemClock.uptimeMillis();
                    GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1);
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texWarpLut);
                    GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA,
                            uploadLut.width, uploadLut.height, 0,
                            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, ByteBuffer.wrap(uploadLut.warpRgba));

                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texMaskLut);
                    GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE,
                            uploadLut.width, uploadLut.height, 0,
                            GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, ByteBuffer.wrap(uploadLut.maskLuma));
                    hasScalableLut = true;
                    Log.i(TAG, "Uploaded Scalable LUT " + uploadLut.width + "x" + uploadLut.height
                            + " to Mali GPU in " + (SystemClock.uptimeMillis() - t0) + "ms");
                } else {
                    hasScalableLut = false;
                }
            }

            if (doMaskUpdate) {
                if (uploadMask != null && !uploadMask.isRecycled()) {
                    Bitmap glMask = ensureGlTextureBitmap(uploadMask);
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texUserMask);
                    GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, glMask, 0);
                    if (glMask != uploadMask) glMask.recycle();
                    hasUserMask = true;
                } else {
                    hasUserMask = false;
                }
            }

            int cellPx = cfg.meshCellPx();
            int nextSubX = Math.max(8, Math.min(192, Math.round(surfaceW / (float) cellPx)));
            int nextSubY = Math.max(8, Math.min(108, Math.round(surfaceH / (float) cellPx)));
            if (nextSubX != meshSubdivX || nextSubY != meshSubdivY) {
                meshSubdivX = nextSubX;
                meshSubdivY = nextSubY;
                vboMeshAllocated = false;
                buildIndices();
                rebuildMesh = true;
                Log.i(TAG, "Mesh grid set to " + meshSubdivX + "x" + meshSubdivY
                        + " (density=" + cfg.meshDensity + ", " + cellPx + "px/cell for " + surfaceW + "x" + surfaceH + ")");
            }

            if (rebuildMesh || vertexBuffer == null) {
                rebuildMeshVertices(cfg);
                if (vboMesh != 0 && vertexBuffer != null) {
                    vertexBuffer.position(0);
                    GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, vboMesh);
                    int byteLen = vertexBuffer.capacity() * 4;
                    if (!vboMeshAllocated) {
                        GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, byteLen, vertexBuffer, GLES20.GL_DYNAMIC_DRAW);
                        vboMeshAllocated = true;
                    } else {
                        GLES20.glBufferSubData(GLES20.GL_ARRAY_BUFFER, 0, byteLen, vertexBuffer);
                    }
                    GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
                }
            }

            if (cfg.testPattern) {
                String pKey = surfaceW + "x" + surfaceH + "|" + cfg.mode + "|" + cfg.patternType + "|"
                        + cfg.warpType + "|" + cfg.gridCols + "x" + cfg.gridRows + "|" + cfg.selectedPoint + "|"
                        + cfg.screenRotation + "|"
                        + cfg.canvasOffsetX + "," + cfg.canvasOffsetY + "," + cfg.canvasTotalW + "x" + cfg.canvasTotalH + "|"
                        + Math.round(cfg.blendLeft * 1000) + "," + Math.round(cfg.blendRight * 1000) + ","
                        + Math.round(cfg.blendTop * 1000) + "," + Math.round(cfg.blendBottom * 1000) + "|"
                        + Math.round(cfg.cropLeft * 1000) + "," + Math.round(cfg.cropRight * 1000) + ","
                        + Math.round(cfg.cropTop * 1000) + "," + Math.round(cfg.cropBottom * 1000);
                if (patternDirty || !pKey.equals(lastPatternKey)) {
                    uploadCalibrationPattern(cfg, surfaceW, surfaceH);
                    lastPatternKey = pKey;
                    patternDirty = false;
                }
            }

            GLES20.glClearColor(0f, 0f, 0f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

            boolean drawVideo = useVideo && videoFrameLatched && !suppressed && !ndiPlaceholderActive && !stillModeActive;
            boolean hasContent = drawVideo || hasStillTexture;
            boolean warpActive = cfg.enabled;
            boolean useScalable = warpActive && "scalable".equals(cfg.mode) && hasScalableLut;
            boolean useUserMask = warpActive && hasUserMask && cfg.maskLoaded;
            boolean hasAnyBlend = warpActive && (cfg.blendLeft > 0.001f || cfg.blendRight > 0.001f
                    || cfg.blendTop > 0.001f || cfg.blendBottom > 0.001f || cfg.blackLevel > 0.001f);
            boolean hasColorAdjust = warpActive && (Math.abs(cfg.brightness) > 0.001f || Math.abs(cfg.contrast - 1f) > 0.001f
                    || Math.abs(cfg.gainR - 1f) > 0.001f || Math.abs(cfg.gainG - 1f) > 0.001f || Math.abs(cfg.gainB - 1f) > 0.001f
                    || cfg.minR > 0.001f || cfg.minG > 0.001f || cfg.minB > 0.001f);
            boolean showTestPat = warpActive && cfg.testPattern;
            boolean flatUnwarped = cfg.isFlatUnwarped();
            boolean useEdgeAa = warpActive && cfg.edgeSmooth && !flatUnwarped;
            boolean passthroughPath = drawVideo && hasContent && !showTestPat && !useScalable && !useUserMask
                    && !hasAnyBlend && !hasColorAdjust && !useEdgeAa && locOesPass != null && locOesPass.prog != 0;
            ProgramLocs chosenAniso = useEdgeAa ? loc2dAnisoAa : loc2dAniso;
            ProgramLocs chosenOesFast = useEdgeAa ? locOesFastAa : locOesFast;
            boolean anisoStillPath = !drawVideo && hasContent && !showTestPat && !useScalable && !useUserMask
                    && chosenAniso != null && chosenAniso.prog != 0;
            boolean fastVideoPath = (!passthroughPath && drawVideo && hasContent && !showTestPat && !useScalable && !useUserMask
                    && chosenOesFast != null && chosenOesFast.prog != 0) || anisoStillPath;
            ProgramLocs loc = passthroughPath ? locOesPass
                    : (anisoStillPath ? chosenAniso : (fastVideoPath ? chosenOesFast : (drawVideo ? locOes : loc2d)));
            if (loc == null || loc.prog == 0 || vertexBuffer == null || indexBuffer == null) return;

            GLES20.glUseProgram(loc.prog);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            if (drawVideo) {
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texOes);
            } else {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex2d);
            }
            GLES20.glUniform1i(loc.uTex, 0);
            double canvasAspect;
            if (cfg.canvasTotalW > 0 && cfg.canvasTotalH > 0) {
                canvasAspect = (double) cfg.canvasTotalW / cfg.canvasTotalH;
            } else {
                canvasAspect = surfaceH > 0 ? ((double) surfaceW / surfaceH) : (16.0 / 9.0);
            }
            float[] texMat;
            if (drawVideo) {
                int rotDeg = videoRotationDegrees;
                double vRatio = videoAspectRatio;
                if (vRatio > 0.01 && (rotDeg == 90 || rotDeg == 270)) {
                    vRatio = 1.0 / vRatio;
                }
                boolean hasAspect = buildAspectUvMatrix(vRatio, canvasAspect, videoFill, aspectMatrix);
                if (rotDeg == 0 && !hasAspect) {
                    texMat = stMatrix;
                } else {
                    float[] cur = stMatrix;
                    if (rotDeg != 0) {
                        Matrix.setIdentityM(rotMatrix, 0);
                        Matrix.translateM(rotMatrix, 0, 0.5f, 0.5f, 0f);
                        Matrix.rotateM(rotMatrix, 0, (float) rotDeg, 0f, 0f, 1f);
                        Matrix.translateM(rotMatrix, 0, -0.5f, -0.5f, 0f);
                        Matrix.multiplyMM(tmpMatrix, 0, cur, 0, rotMatrix, 0);
                        cur = tmpMatrix;
                    }
                    if (hasAspect) {
                        Matrix.multiplyMM(effectiveStMatrix, 0, cur, 0, aspectMatrix, 0);
                        texMat = effectiveStMatrix;
                    } else {
                        texMat = cur;
                    }
                }
            } else {
                boolean hasAspect = buildAspectUvMatrix(stillAspectRatio, canvasAspect, fillStill, aspectMatrix);
                if (hasAspect) {
                    Matrix.multiplyMM(effectiveStMatrix, 0, identityMatrix, 0, aspectMatrix, 0);
                    texMat = effectiveStMatrix;
                } else {
                    texMat = identityMatrix;
                }
            }
            GLES20.glUniformMatrix4fv(loc.uSt, 1, false, texMat, 0);
            if (loc.uFragSt >= 0) {
                GLES20.glUniformMatrix4fv(loc.uFragSt, 1, false, texMat, 0);
            }

            if (!passthroughPath) {
                GLES20.glUniform4f(loc.uEdges,
                        warpActive ? cfg.blendLeft : 0f,
                        warpActive ? cfg.blendRight : 0f,
                        warpActive ? cfg.blendTop : 0f,
                        warpActive ? cfg.blendBottom : 0f);
                GLES20.glUniform2f(loc.uParams, cfg.blendGamma, warpActive ? cfg.blackLevel : 0f);
                GLES20.glUniform2f(loc.uBC, warpActive ? cfg.brightness : 0f, warpActive ? cfg.contrast : 1f);
                GLES20.glUniform3f(loc.uGain, warpActive ? cfg.gainR : 1f, warpActive ? cfg.gainG : 1f, warpActive ? cfg.gainB : 1f);
                GLES20.glUniform3f(loc.uMin, warpActive ? cfg.minR : 0f, warpActive ? cfg.minG : 0f, warpActive ? cfg.minB : 0f);
            }

            if (fastVideoPath) {
                GLES20.glUniform1f(loc.uHasBlend, hasAnyBlend ? 1f : 0f);
            } else if (!passthroughPath) {
                GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texWarpLut);
                GLES20.glActiveTexture(GLES20.GL_TEXTURE2);
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texMaskLut);
                GLES20.glActiveTexture(GLES20.GL_TEXTURE3);
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texPattern);
                GLES20.glActiveTexture(GLES20.GL_TEXTURE4);
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texUserMask);
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0);

                GLES20.glUniform1i(loc.uWarp, 1);
                GLES20.glUniform1i(loc.uMask, 2);
                GLES20.glUniform1i(loc.uPat, 3);
                GLES20.glUniform1i(loc.uUserMask, 4);
                GLES20.glUniform1f(loc.uUseSc, useScalable ? 1f : 0f);
                GLES20.glUniform1f(loc.uHasUM, useUserMask ? 1f : 0f);
                GLES20.glUniform1f(loc.uTP, showTestPat ? 1f : 0f);
                GLES20.glUniform1f(loc.uHas, hasContent ? 1f : 0f);
                if (loc.uEdgeSmooth >= 0) GLES20.glUniform1f(loc.uEdgeSmooth, useEdgeAa ? 1f : 0f);
            }

            int aPos = loc.aPos;
            int aTex = loc.aTex;
            int aBlend = loc.aBlend;
            int aOff1 = loc.aOff1;
            int aOff2 = loc.aOff2;
            int quadStride = 6 * 4;
            int meshStride = 10 * 4;

            boolean useFlatQuad = (useScalable || (!anisoStillPath && flatUnwarped && (sourcePreSliced || !cfg.hasCrop())))
                    && quadVertexBuffer != null;
            if (useFlatQuad) {
                GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, vboQuad);
                if (aPos >= 0) { GLES20.glEnableVertexAttribArray(aPos); GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, quadStride, 0); }
                if (aTex >= 0) { GLES20.glEnableVertexAttribArray(aTex); GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, quadStride, 2 * 4); }
                if (aBlend >= 0) { GLES20.glEnableVertexAttribArray(aBlend); GLES20.glVertexAttribPointer(aBlend, 2, GLES20.GL_FLOAT, false, quadStride, 4 * 4); }
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
                GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
            } else {
                GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, vboMesh);
                GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, iboMesh);
                if (aPos >= 0) { GLES20.glEnableVertexAttribArray(aPos); GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, meshStride, 0); }
                if (aTex >= 0) { GLES20.glEnableVertexAttribArray(aTex); GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, meshStride, 2 * 4); }
                if (aBlend >= 0) { GLES20.glEnableVertexAttribArray(aBlend); GLES20.glVertexAttribPointer(aBlend, 2, GLES20.GL_FLOAT, false, meshStride, 4 * 4); }
                if (aOff1 >= 0) { GLES20.glEnableVertexAttribArray(aOff1); GLES20.glVertexAttribPointer(aOff1, 2, GLES20.GL_FLOAT, false, meshStride, 6 * 4); }
                if (aOff2 >= 0) { GLES20.glEnableVertexAttribArray(aOff2); GLES20.glVertexAttribPointer(aOff2, 2, GLES20.GL_FLOAT, false, meshStride, 8 * 4); }
                GLES20.glDrawElements(GLES20.GL_TRIANGLES, indexCount, GLES20.GL_UNSIGNED_SHORT, 0);
                GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
                GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, 0);
            }

            if (aPos >= 0) GLES20.glDisableVertexAttribArray(aPos);
            if (aTex >= 0) GLES20.glDisableVertexAttribArray(aTex);
            if (aBlend >= 0) GLES20.glDisableVertexAttribArray(aBlend);
            if (aOff1 >= 0) GLES20.glDisableVertexAttribArray(aOff1);
            if (aOff2 >= 0) GLES20.glDisableVertexAttribArray(aOff2);

            long now = SystemClock.uptimeMillis();
            fpsFrameCount++;
            if (fpsWindowStartMs == 0L) {
                fpsWindowStartMs = now;
            } else if (now - fpsWindowStartMs >= 2000L) {
                measuredFps = (fpsFrameCount * 1000f) / (float) (now - fpsWindowStartMs);
                fpsFrameCount = 0;
                fpsWindowStartMs = now;
            }
        }

        private void buildIndices() {
            int cols = meshSubdivX;
            int rows = meshSubdivY;
            short[] idx = new short[cols * rows * 6];
            int k = 0;
            for (int r = 0; r < rows; r++) {
                for (int c = 0; c < cols; c++) {
                    short tl = (short) (r * (cols + 1) + c);
                    short tr = (short) (tl + 1);
                    short bl = (short) (tl + cols + 1);
                    short br = (short) (bl + 1);
                    idx[k++] = tl; idx[k++] = bl; idx[k++] = tr;
                    idx[k++] = tr; idx[k++] = bl; idx[k++] = br;
                }
            }
            indexCount = idx.length;
            indexBuffer = ByteBuffer.allocateDirect(idx.length * 2).order(ByteOrder.nativeOrder()).asShortBuffer();
            indexBuffer.put(idx).position(0);
            if (iboMesh != 0) {
                GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, iboMesh);
                GLES20.glBufferData(GLES20.GL_ELEMENT_ARRAY_BUFFER, indexBuffer.capacity() * 2, indexBuffer, GLES20.GL_STATIC_DRAW);
                GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, 0);
            }
        }

        private void buildFullscreenQuad() {
            // Triangle strip: TL, BL, TR, BR -> (ndcX, ndcY, texX, glTexY, blendU, blendV)
            float[] q = {
                    -1f,  1f, 0f, 1f, 0f, 0f,
                    -1f, -1f, 0f, 0f, 0f, 1f,
                     1f,  1f, 1f, 1f, 1f, 0f,
                     1f, -1f, 1f, 0f, 1f, 1f
            };
            quadVertexBuffer = ByteBuffer.allocateDirect(q.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
            quadVertexBuffer.put(q).position(0);
            if (vboQuad != 0) {
                GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, vboQuad);
                GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, quadVertexBuffer.capacity() * 4, quadVertexBuffer, GLES20.GL_STATIC_DRAW);
                GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
            }
        }

        private void ensureBasisWeights(int gc, int gr, boolean useCurve) {
            if (cachedBasisCols == gc && cachedBasisRows == gr
                    && cachedBasisSubX == meshSubdivX && cachedBasisSubY == meshSubdivY
                    && cachedBasisCurve == useCurve && basisColIdx != null) {
                return;
            }
            cachedBasisCols = gc;
            cachedBasisRows = gr;
            cachedBasisSubX = meshSubdivX;
            cachedBasisSubY = meshSubdivY;
            cachedBasisCurve = useCurve;
            int cols = meshSubdivX;
            int rows = meshSubdivY;
            basisColIdx = new int[(cols + 1) * 4];
            basisColW = new float[(cols + 1) * 4];
            basisRowIdx = new int[(rows + 1) * 4];
            basisRowW = new float[(rows + 1) * 4];
            rowEvalX = new float[4];
            rowEvalY = new float[4];

            for (int c = 0; c <= cols; c++) {
                float u = c / (float) cols;
                compute1dBasis(u, gc, useCurve, basisColIdx, basisColW, c * 4);
            }
            for (int r = 0; r <= rows; r++) {
                float v = r / (float) rows;
                compute1dBasis(v, gr, useCurve, basisRowIdx, basisRowW, r * 4);
            }
        }

        private static void compute1dBasis(float tNorm, int count, boolean useCurve, int[] outIdx, float[] outW, int off) {
            float s = tNorm * (count - 1);
            int i1 = Math.min(count - 2, Math.max(0, (int) Math.floor(s)));
            float t = s - i1;
            int i0 = Math.max(0, i1 - 1);
            int i2 = Math.min(count - 1, i1 + 1);
            int i3 = Math.min(count - 1, i1 + 2);
            outIdx[off] = i0;
            outIdx[off + 1] = i1;
            outIdx[off + 2] = i2;
            outIdx[off + 3] = i3;
            if (!useCurve) {
                outW[off] = 0f;
                outW[off + 1] = 1f - t;
                outW[off + 2] = t;
                outW[off + 3] = 0f;
            } else {
                float t2 = t * t;
                float t3 = t2 * t;
                outW[off]     = 0.5f * (-t + 2f * t2 - t3);
                outW[off + 1] = 0.5f * (2f - 5f * t2 + 3f * t3);
                outW[off + 2] = 0.5f * (t + 4f * t2 - 3f * t3);
                outW[off + 3] = 0.5f * (-t2 + t3);
            }
        }

        private void rebuildMeshVertices(ProjectionConfig cfg) {
            int cols = meshSubdivX;
            int rows = meshSubdivY;
            int vCount = (cols + 1) * (rows + 1);
            if (cachedMeshData == null || cachedMeshData.length != vCount * 10) {
                cachedMeshData = new float[vCount * 10];
            }
            float[] data = cachedMeshData;
            boolean flatIdentity = !cfg.enabled;
            int gc = flatIdentity ? 2 : Math.max(2, cfg.gridCols);
            int gr = flatIdentity ? 2 : Math.max(2, cfg.gridRows);
            boolean useCurve = !flatIdentity && "curve".equals(cfg.warpType);
            float[] pts = (!flatIdentity && cfg.points != null && cfg.points.length == gc * gr * 2)
                    ? cfg.points : ProjectionConfig.defaultGridPoints(gc, gr);
            ensureBasisWeights(gc, gr, useCurve);

            float cL = sourcePreSliced ? 0f : cfg.cropLeft;
            float cR = sourcePreSliced ? 1f : cfg.cropRight;
            float cT = sourcePreSliced ? 0f : cfg.cropTop;
            float cB = sourcePreSliced ? 1f : cfg.cropBottom;
            int off = 0;
            for (int r = 0; r <= rows; r++) {
                float v = r / (float) rows;
                float texY = cT + v * (cB - cT);
                float glTexY = 1f - texY;
                int rb = r * 4;
                int r0 = basisRowIdx[rb], r1 = basisRowIdx[rb + 1], r2 = basisRowIdx[rb + 2], r3 = basisRowIdx[rb + 3];
                float wr0 = basisRowW[rb], wr1 = basisRowW[rb + 1], wr2 = basisRowW[rb + 2], wr3 = basisRowW[rb + 3];

                for (int c = 0; c <= cols; c++) {
                    float u = c / (float) cols;
                    float texX = cL + u * (cR - cL);
                    int cb = c * 4;
                    int c0 = basisColIdx[cb], c1 = basisColIdx[cb + 1], c2 = basisColIdx[cb + 2], c3 = basisColIdx[cb + 3];
                    float wc0 = basisColW[cb], wc1 = basisColW[cb + 1], wc2 = basisColW[cb + 2], wc3 = basisColW[cb + 3];

                    float px, py;
                    if (!useCurve) {
                        int k11 = (r1 * gc + c1) * 2, k12 = (r1 * gc + c2) * 2;
                        int k21 = (r2 * gc + c1) * 2, k22 = (r2 * gc + c2) * 2;
                        float tx1 = pts[k11] * wc1 + pts[k12] * wc2;
                        float ty1 = pts[k11 + 1] * wc1 + pts[k12 + 1] * wc2;
                        float tx2 = pts[k21] * wc1 + pts[k22] * wc2;
                        float ty2 = pts[k21 + 1] * wc1 + pts[k22 + 1] * wc2;
                        px = tx1 * wr1 + tx2 * wr2;
                        py = ty1 * wr1 + ty2 * wr2;
                    } else {
                        int[] rArr = { r0, r1, r2, r3 };
                        for (int k = 0; k < 4; k++) {
                            int rowOff = rArr[k] * gc;
                            int i0 = (rowOff + c0) * 2, i1 = (rowOff + c1) * 2, i2 = (rowOff + c2) * 2, i3 = (rowOff + c3) * 2;
                            rowEvalX[k] = pts[i0] * wc0 + pts[i1] * wc1 + pts[i2] * wc2 + pts[i3] * wc3;
                            rowEvalY[k] = pts[i0 + 1] * wc0 + pts[i1 + 1] * wc1 + pts[i2 + 1] * wc2 + pts[i3 + 1] * wc3;
                        }
                        px = rowEvalX[0] * wr0 + rowEvalX[1] * wr1 + rowEvalX[2] * wr2 + rowEvalX[3] * wr3;
                        py = rowEvalY[0] * wr0 + rowEvalY[1] * wr1 + rowEvalY[2] * wr2 + rowEvalY[3] * wr3;
                    }

                    // Convert normalized [0..1] (top-left origin) to GL NDC [-1..1] (bottom-left origin)
                    data[off++] = px * 2f - 1f;
                    data[off++] = 1f - py * 2f;
                    data[off++] = texX;
                    data[off++] = glTexY;
                    data[off++] = u;
                    data[off++] = v;
                    data[off++] = 0f; // aOff1.x (filled in Jacobian pass below)
                    data[off++] = 0f; // aOff1.y
                    data[off++] = 0f; // aOff2.x
                    data[off++] = 0f; // aOff2.y
                }
            }

            // Second pass: compute exact FP32 screen-pixel -> UV inverse Jacobian for anisotropic 4-tap RGSS!
            float halfW = Math.max(1f, surfaceW * 0.5f);
            float halfH = Math.max(1f, surfaceH * 0.5f);
            int rowStride = cols + 1;
            for (int r = 0; r <= rows; r++) {
                int rPrev = Math.max(0, r - 1), rNext = Math.min(rows, r + 1);
                for (int c = 0; c <= cols; c++) {
                    int cPrev = Math.max(0, c - 1), cNext = Math.min(cols, c + 1);
                    int iL = (r * rowStride + cPrev) * 10, iR = (r * rowStride + cNext) * 10;
                    int iT = (rPrev * rowStride + c) * 10, iB = (rNext * rowStride + c) * 10;
                    float dxC = (data[iR] - data[iL]) * halfW;
                    float dyC = (data[iR + 1] - data[iL + 1]) * halfH;
                    float duC = data[iR + 2] - data[iL + 2];
                    float dvC = data[iR + 3] - data[iL + 3];

                    float dxR = (data[iB] - data[iT]) * halfW;
                    float dyR = (data[iB + 1] - data[iT + 1]) * halfH;
                    float duR = data[iB + 2] - data[iT + 2];
                    float dvR = data[iB + 3] - data[iT + 3];

                    // Forward Jacobian J: [dx; dy] = [[dxC dxR]; [dyC dyR]] * [dc; dr]
                    float det = dxC * dyR - dxR * dyC;
                    float dUdx = 0f, dVdx = 0f, dUdy = 0f, dVdy = 0f;
                    if (Math.abs(det) > 1e-4f) {
                        float invDet = 1f / det;
                        float dc_dx = dyR * invDet, dr_dx = -dyC * invDet;
                        float dc_dy = -dxR * invDet, dr_dy = dxC * invDet;
                        dUdx = duC * dc_dx + duR * dr_dx;
                        dVdx = dvC * dc_dx + dvR * dr_dx;
                        dUdy = duC * dc_dy + duR * dr_dy;
                        dVdy = dvC * dc_dy + dvR * dr_dy;
                        // Clamp extreme degenerate Jacobians to avoid oversampling
                        float maxStep = 0.015f;
                        dUdx = Math.max(-maxStep, Math.min(maxStep, dUdx));
                        dVdx = Math.max(-maxStep, Math.min(maxStep, dVdx));
                        dUdy = Math.max(-maxStep, Math.min(maxStep, dUdy));
                        dVdy = Math.max(-maxStep, Math.min(maxStep, dVdy));
                    }
                    int idx = (r * rowStride + c) * 10;
                    // Rotated-grid sub-pixel offsets (0.35, 0.12) & (0.12, -0.35) in screen-pixel space
                    data[idx + 6] = 0.35f * dUdx + 0.12f * dUdy;
                    data[idx + 7] = 0.35f * dVdx + 0.12f * dVdy;
                    data[idx + 8] = 0.12f * dUdx - 0.35f * dUdy;
                    data[idx + 9] = 0.12f * dVdx - 0.35f * dVdy;
                }
            }
            if (vertexBuffer == null || vertexBuffer.capacity() != data.length) {
                vertexBuffer = ByteBuffer.allocateDirect(data.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
            }
            vertexBuffer.position(0);
            vertexBuffer.put(data).position(0);

            // Set 2D matrix to invert glTexY (1 - texY) back to Bitmap top-left (texY)
            Matrix.setIdentityM(identityMatrix, 0);
            identityMatrix[5] = -1f;
            identityMatrix[13] = 1f;
        }

        /**
         * Adjusts only texture UV coordinates (never the projection mesh!).
         * - fill=true (窗口比例): stretch-to-fill via identity UV [0..1] with zero cropping,
         *   matching DisplayGeometry.fit() and V1StillSurface.
         * - fill=false (资源比例): Contain via UV (> 1.0); out-of-range UVs sample black.
         */
        private static boolean buildAspectUvMatrix(double contentAspect, double canvasAspect, boolean fill, float[] outMat) {
            if (fill) return false;
            if (contentAspect <= 0.01 || canvasAspect <= 0.01) return false;
            double rel = canvasAspect / contentAspect;
            if (Math.abs(rel - 1.0) < 0.005) return false;
            float sx = 1f;
            float sy = 1f;
            // Contain: shrink content into the mesh via UV (> 1.0); out-of-range UVs sample black.
            if (rel > 1.0) {
                sx = (float) rel;
            } else {
                sy = (float) (1.0 / rel);
            }
            Matrix.setIdentityM(outMat, 0);
            Matrix.translateM(outMat, 0, 0.5f, 0.5f, 0f);
            Matrix.scaleM(outMat, 0, sx, sy, 1f);
            Matrix.translateM(outMat, 0, -0.5f, -0.5f, 0f);
            return true;
        }

        private static Bitmap ensureGlTextureBitmap(Bitmap src) {
            Bitmap.Config cfg = src.getConfig();
            if (cfg == Bitmap.Config.ARGB_8888 || cfg == Bitmap.Config.RGB_565) return src;
            try {
                Bitmap copy = Bitmap.createBitmap(src.getWidth(), src.getHeight(), Bitmap.Config.ARGB_8888);
                new Canvas(copy).drawBitmap(src, 0f, 0f, null);
                return copy;
            } catch (OutOfMemoryError | RuntimeException ignored) {
                return src;
            }
        }

        void releaseGl() {
            invalidateVideoSurface();
            if (vboMesh != 0 || iboMesh != 0 || vboQuad != 0) {
                GLES20.glDeleteBuffers(3, new int[]{ vboMesh, iboMesh, vboQuad }, 0);
                vboMesh = iboMesh = vboQuad = 0;
                vboMeshAllocated = false;
            }
            if (texOes != 0 || tex2d != 0 || texWarpLut != 0 || texMaskLut != 0 || texPattern != 0 || texUserMask != 0) {
                GLES20.glDeleteTextures(6, new int[]{ texOes, tex2d, texWarpLut, texMaskLut, texPattern, texUserMask }, 0);
                texOes = tex2d = texWarpLut = texMaskLut = texPattern = texUserMask = 0;
            }
            if (locOes != null && locOes.prog != 0) { GLES20.glDeleteProgram(locOes.prog); locOes = null; }
            if (locOesFast != null && locOesFast.prog != 0) { GLES20.glDeleteProgram(locOesFast.prog); locOesFast = null; }
            if (locOesFastAa != null && locOesFastAa.prog != 0) { GLES20.glDeleteProgram(locOesFastAa.prog); locOesFastAa = null; }
            if (locOesPass != null && locOesPass.prog != 0) { GLES20.glDeleteProgram(locOesPass.prog); locOesPass = null; }
            if (loc2d != null && loc2d.prog != 0) { GLES20.glDeleteProgram(loc2d.prog); loc2d = null; }
            if (loc2dAniso != null && loc2dAniso.prog != 0) { GLES20.glDeleteProgram(loc2dAniso.prog); loc2dAniso = null; }
            if (loc2dAnisoAa != null && loc2dAnisoAa.prog != 0) { GLES20.glDeleteProgram(loc2dAnisoAa.prog); loc2dAnisoAa = null; }
            if (listener != null) hostView.post(listener::onVideoSurfaceDestroyed);
        }

        private void uploadCalibrationPattern(ProjectionConfig cfg, int w, int h) {
            // Use exact native 1:1 resolution when GL_OES_texture_npot is available (e.g. 1920x1080 on RK3528),
            // otherwise fall back to power-of-two 2048x1024 with aspect-compensated oval geometry.
            int bw = npotMipmapSupported ? Math.min(2048, Math.max(1, w)) : 2048;
            int bh = npotMipmapSupported ? Math.min(1152, Math.max(1, h)) : 1024;
            float sx = bw / (float) Math.max(1, w);
            float sy = bh / (float) Math.max(1, h);
            Bitmap bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
            Canvas cv = new Canvas(bmp);
            String patType = cfg.patternType != null ? cfg.patternType : "grid";

            if ("white".equals(patType)) {
                cv.drawColor(Color.WHITE);
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texPattern);
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0);
                bmp.recycle();
                return;
            }

            if ("bars".equals(patType)) {
                int[] barColors = {
                        Color.rgb(235, 235, 235), Color.rgb(235, 235, 16), Color.rgb(16, 235, 235),
                        Color.rgb(16, 235, 16), Color.rgb(235, 16, 235), Color.rgb(235, 16, 16),
                        Color.rgb(16, 16, 235), Color.rgb(16, 16, 16)
                };
                Paint bp = new Paint();
                bp.setStyle(Paint.Style.FILL);
                float barW = bw / (float) barColors.length;
                for (int i = 0; i < barColors.length; i++) {
                    bp.setColor(barColors[i]);
                    cv.drawRect(i * barW, 0, (i + 1) * barW + 1f, bh * 0.78f, bp);
                }
                // Bottom 16-step grayscale ramp for black-level & gamma inspection
                for (int i = 0; i < 16; i++) {
                    int g = Math.round(i * (255f / 15f));
                    bp.setColor(Color.rgb(g, g, g));
                    cv.drawRect(i * (bw / 16f), bh * 0.78f, (i + 1) * (bw / 16f) + 1f, bh, bp);
                }
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texPattern);
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0);
                bmp.recycle();
                return;
            }

            boolean videoOverlay = "video_grid".equals(patType);
            if (videoOverlay) {
                cv.drawColor(Color.TRANSPARENT);
            } else {
                // V7.0-style distinct zone coloring: deep crimson on non-overlap, vivid emerald on overlap zones!
                cv.drawColor(Color.rgb(108, 14, 18));
                if (!"scalable".equals(cfg.mode)) {
                    Paint zoneP = new Paint();
                    zoneP.setStyle(Paint.Style.FILL);
                    zoneP.setColor(Color.rgb(12, 108, 42));
                    if (cfg.blendLeft > 0.001f) cv.drawRect(0, 0, cfg.blendLeft * bw, bh, zoneP);
                    if (cfg.blendRight > 0.001f) cv.drawRect((1f - cfg.blendRight) * bw, 0, bw, bh, zoneP);
                    if (cfg.blendTop > 0.001f) cv.drawRect(0, 0, bw, cfg.blendTop * bh, zoneP);
                    if (cfg.blendBottom > 0.001f) cv.drawRect(0, (1f - cfg.blendBottom) * bh, bw, bh, zoneP);
                }
            }

            int offX = Math.max(0, cfg.canvasOffsetX);
            int offY = Math.max(0, cfg.canvasOffsetY);
            int firstMinorX = ((offX / 100) + 1) * 100;
            int firstMinorY = ((offY / 100) + 1) * 100;
            int firstMajorX = ((offX / 200) + 1) * 200;
            int firstMajorY = ((offY / 200) + 1) * 200;

            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
            p.setStyle(Paint.Style.STROKE);

            // 1. Minor 100px grid aligned to global wall coordinates (offX + x, offY + y)
            p.setColor(videoOverlay ? Color.argb(150, 96, 195, 255) : Color.argb(135, 255, 255, 255));
            p.setStrokeWidth(1.5f);
            for (int gx = firstMinorX; gx < offX + w; gx += 100) {
                if (gx % 200 == 0) continue;
                float fx = (gx - offX) * sx;
                cv.drawLine(fx, 0, fx, bh, p);
            }
            for (int gy = firstMinorY; gy < offY + h; gy += 100) {
                if (gy % 200 == 0) continue;
                float fy = (gy - offY) * sy;
                cv.drawLine(0, fy, bw, fy, p);
            }

            // 2. Major 200px grid aligned to global wall coordinates so adjacent projectors stack identically!
            p.setColor(videoOverlay ? Color.argb(255, 56, 218, 255) : Color.argb(235, 255, 255, 255));
            p.setStrokeWidth(2.4f);
            for (int gx = firstMajorX; gx < offX + w; gx += 200) {
                float fx = (gx - offX) * sx;
                cv.drawLine(fx, 0, fx, bh, p);
            }
            for (int gy = firstMajorY; gy < offY + h; gy += 200) {
                float fy = (gy - offY) * sy;
                cv.drawLine(0, fy, bw, fy, p);
            }

            // 2b. Major 200px intersection global pixel coordinate labels
            Paint coordTxt = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
            coordTxt.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
            coordTxt.setTextSize(Math.max(17f, bh * 0.0175f));
            coordTxt.setColor(Color.argb(245, 255, 255, 255));
            coordTxt.setTextAlign(Paint.Align.LEFT);
            if (!videoOverlay) {
                for (int gy = firstMajorY; gy < offY + h; gy += 200) {
                    for (int gx = firstMajorX; gx < offX + w - 160; gx += 200) {
                        if ((gx / 200) % 2 != 1) continue;
                        cv.drawText(gx + ", " + gy, (gx - offX) * sx + 7f, (gy - offY) * sy - 7f, coordTxt);
                    }
                }
            }

            // 3. Center alignment circle (aspect-compensated so it is a true 1:1 circle on screen!), diagonals & crosshair
            p.setColor(Color.argb(245, 255, 255, 255));
            p.setStrokeWidth(2.8f);
            float screenRad = Math.min(Math.max(1, w), Math.max(1, h)) * 0.36f;
            float rx = screenRad * sx;
            float ry = screenRad * sy;
            cv.drawOval(bw * 0.5f - rx, bh * 0.5f - ry, bw * 0.5f + rx, bh * 0.5f + ry, p);

            p.setColor(Color.argb(255, 255, 224, 32));
            p.setStrokeWidth(2.6f);
            cv.drawLine(0, 0, bw, bh, p);
            cv.drawLine(bw, 0, 0, bh, p);
            cv.drawLine(bw * 0.5f, 0, bw * 0.5f, bh, p);
            cv.drawLine(0, bh * 0.5f, bw, bh * 0.5f, p);

            // 4. Outer vivid red border
            p.setColor(Color.argb(255, 255, 56, 56));
            p.setStrokeWidth(3.6f);
            cv.drawRect(1.8f, 1.8f, bw - 1.8f, bh - 1.8f, p);

            // 5. Top / Bottom / Left / Right pixel ruler labels
            Paint txt = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
            txt.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
            txt.setTextSize(Math.max(18f, bh * 0.0185f));
            txt.setColor(Color.WHITE);
            Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
            bg.setColor(Color.argb(215, 4, 8, 16));
            bg.setStyle(Paint.Style.FILL);

            int stepX = w >= 2400 ? 400 : 200;
            int startRuleX = ((offX / stepX) + 1) * stepX;
            txt.setTextAlign(Paint.Align.CENTER);
            for (int gx = startRuleX; gx < offX + w; gx += stepX) {
                float fx = (gx - offX) * sx;
                String lbl = String.valueOf(gx);
                float tw = txt.measureText(lbl) + 10f;
                cv.drawRect(fx - tw * 0.5f, 6f, fx + tw * 0.5f, 28f, bg);
                cv.drawText(lbl, fx, 23f, txt);
                cv.drawRect(fx - tw * 0.5f, bh - 28f, fx + tw * 0.5f, bh - 6f, bg);
                cv.drawText(lbl, fx, bh - 11f, txt);
            }
            int stepY = h >= 1440 ? 400 : 200;
            int startRuleY = ((offY / stepY) + 1) * stepY;
            for (int gy = startRuleY; gy < offY + h; gy += stepY) {
                float fy = (gy - offY) * sy;
                String lbl = String.valueOf(gy);
                float tw = txt.measureText(lbl) + 10f;
                txt.setTextAlign(Paint.Align.LEFT);
                cv.drawRect(6f, fy - 11f, 6f + tw, fy + 11f, bg);
                cv.drawText(lbl, 11f, fy + 6f, txt);
                txt.setTextAlign(Paint.Align.RIGHT);
                cv.drawRect(bw - 6f - tw, fy - 11f, bw - 6f, fy + 11f, bg);
                cv.drawText(lbl, bw - 11f, fy + 6f, txt);
            }

            // 6. Edge-blend zone green lines, vernier ticks, callouts & control point badges
            if (!"scalable".equals(cfg.mode)) {
                Paint gLine = new Paint(Paint.ANTI_ALIAS_FLAG);
                gLine.setStyle(Paint.Style.STROKE);
                gLine.setColor(Color.argb(255, 40, 255, 130));
                gLine.setStrokeWidth(3.2f);
                Paint gTick = new Paint(Paint.ANTI_ALIAS_FLAG);
                gTick.setStyle(Paint.Style.STROKE);
                gTick.setColor(Color.argb(235, 40, 255, 130));
                gTick.setStrokeWidth(1.8f);
                Paint gTxt = new Paint(txt);
                gTxt.setColor(Color.argb(255, 64, 255, 148));
                gTxt.setTextSize(Math.max(20f, bh * 0.021f));

                if (cfg.blendLeft > 0.001f) {
                    int pxL = Math.round(cfg.blendLeft * w);
                    float fx = pxL * sx;
                    cv.drawLine(fx, 0, fx, bh, gLine);
                    for (int y = 20; y < h; y += 20) {
                        float len = (y % 100 == 0) ? 16f : 8f;
                        cv.drawLine(fx - len, y * sy, fx, y * sy, gTick);
                    }
                    drawTag(cv, fx + 12f, bh * 0.35f, "左融合 " + pxL + "px", Paint.Align.LEFT, gTxt, bg);
                }
                if (cfg.blendRight > 0.001f) {
                    int pxR = Math.round(cfg.blendRight * w);
                    int xPos = w - pxR;
                    float fx = xPos * sx;
                    cv.drawLine(fx, 0, fx, bh, gLine);
                    for (int y = 20; y < h; y += 20) {
                        float len = (y % 100 == 0) ? 16f : 8f;
                        cv.drawLine(fx, y * sy, fx + len, y * sy, gTick);
                    }
                    drawTag(cv, fx - 12f, bh * 0.35f, "右融合 " + pxR + "px", Paint.Align.RIGHT, gTxt, bg);
                }
                if (cfg.blendTop > 0.001f) {
                    int pxT = Math.round(cfg.blendTop * h);
                    float fy = pxT * sy;
                    cv.drawLine(0, fy, bw, fy, gLine);
                    for (int x = 20; x < w; x += 20) {
                        float len = (x % 100 == 0) ? 16f : 8f;
                        cv.drawLine(x * sx, fy - len, x * sx, fy, gTick);
                    }
                    drawTag(cv, bw * 0.5f, fy + 24f, "上融合 " + pxT + "px", Paint.Align.CENTER, gTxt, bg);
                }
                if (cfg.blendBottom > 0.001f) {
                    int pxB = Math.round(cfg.blendBottom * h);
                    int yPos = h - pxB;
                    float fy = yPos * sy;
                    cv.drawLine(0, fy, bw, fy, gLine);
                    for (int x = 20; x < w; x += 20) {
                        float len = (x % 100 == 0) ? 16f : 8f;
                        cv.drawLine(x * sx, fy, x * sx, fy + len, gTick);
                    }
                    drawTag(cv, bw * 0.5f, fy - 24f, "下融合 " + pxB + "px", Paint.Align.CENTER, gTxt, bg);
                }

                Paint ptTxt = new Paint(txt);
                ptTxt.setColor(Color.argb(235, 251, 191, 36));
                ptTxt.setTextSize(Math.max(15f, bh * 0.015f));
                ptTxt.setTextAlign(Paint.Align.CENTER);
                Paint selFill = new Paint(Paint.ANTI_ALIAS_FLAG);
                selFill.setStyle(Paint.Style.FILL);
                selFill.setColor(Color.argb(255, 56, 189, 248));
                Paint selStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
                selStroke.setStyle(Paint.Style.STROKE);
                selStroke.setColor(Color.WHITE);
                selStroke.setStrokeWidth(3.2f);
                int gc = Math.max(2, cfg.gridCols), gr = Math.max(2, cfg.gridRows);
                for (int r = 0; r < gr; r++) {
                    float py = (r / (float) (gr - 1)) * bh;
                    float oy = r == 0 ? 44f : (r == gr - 1 ? -38f : -16f);
                    for (int c = 0; c < gc; c++) {
                        int idx = r * gc + c;
                        float px = (c / (float) (gc - 1)) * bw;
                        float ox = c == 0 ? 38f : (c == gc - 1 ? -38f : 0f);
                        if (idx == cfg.selectedPoint) {
                            android.graphics.Path dm = new android.graphics.Path();
                            float d = 18f;
                            dm.moveTo(px, py - d); dm.lineTo(px + d, py); dm.lineTo(px, py + d); dm.lineTo(px - d, py); dm.close();
                            cv.drawPath(dm, selFill); cv.drawPath(dm, selStroke);
                            cv.drawLine(px - 36f, py, px + 36f, py, selStroke);
                            cv.drawLine(px, py - 36f, px, py + 36f, selStroke);
                            Paint hiTxt = new Paint(ptTxt);
                            hiTxt.setColor(Color.argb(255, 56, 232, 255));
                            hiTxt.setTextSize(Math.max(18f, bh * 0.0185f));
                            drawTag(cv, px + ox, py + oy, "★ " + (r + 1) + "," + (c + 1), Paint.Align.CENTER, hiTxt, bg);
                        } else {
                            drawTag(cv, px + ox, py + oy, (r + 1) + "," + (c + 1), Paint.Align.CENTER, ptTxt, bg);
                        }
                    }
                }
            }

            Paint hudTxt = new Paint(txt);
            hudTxt.setTextAlign(Paint.Align.CENTER);
            hudTxt.setTextSize(Math.max(22f, bh * 0.024f));
            hudTxt.setColor(Color.WHITE);
            String line1 = w + " × " + h + (cfg.screenRotation != 0 ? (" · 旋转 " + cfg.screenRotation + "°") : "")
                    + ("scalable".equals(cfg.mode)
                    ? " · Scalable LUT"
                    : (" · " + cfg.gridCols + "×" + cfg.gridRows + ("curve".equals(cfg.warpType) ? " 曲线" : " 直线")));
            String line2 = "";
            if (cfg.canvasTotalW > w || cfg.canvasTotalH > h || offX > 0 || offY > 0) {
                int tw = cfg.canvasTotalW > 0 ? cfg.canvasTotalW : (offX + w);
                int th = cfg.canvasTotalH > 0 ? cfg.canvasTotalH : (offY + h);
                line2 = "合成 " + tw + "×" + th + " · 本机 X:" + offX + "–" + (offX + w) + " Y:" + offY + "–" + (offY + h);
            } else if (cfg.cropLeft > 0.001f || cfg.cropRight < 0.999f || cfg.cropTop > 0.001f || cfg.cropBottom < 0.999f) {
                line2 = "片源 X:" + Math.round(cfg.cropLeft * w) + "–" + Math.round(cfg.cropRight * w)
                        + "px  Y:" + Math.round(cfg.cropTop * h) + "–" + Math.round(cfg.cropBottom * h) + "px";
            }
            drawTag(cv, bw * 0.5f, bh * 0.5f - (line2.isEmpty() ? 0f : 18f), line1, Paint.Align.CENTER, hudTxt, bg);
            if (!line2.isEmpty()) {
                Paint subTxt = new Paint(txt);
                subTxt.setTextAlign(Paint.Align.CENTER);
                subTxt.setTextSize(Math.max(16f, bh * 0.017f));
                subTxt.setColor(Color.argb(240, 125, 211, 252));
                drawTag(cv, bw * 0.5f, bh * 0.5f + 18f, line2, Paint.Align.CENTER, subTxt, bg);
            }

            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texPattern);
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0);
            bmp.recycle();
        }

        private static void drawTag(Canvas cv, float x, float y, String text, Paint.Align align, Paint txt, Paint bg) {
            txt.setTextAlign(align);
            float tw = txt.measureText(text) + 14f;
            float th = txt.getTextSize() + 10f;
            float left = align == Paint.Align.LEFT ? x : (align == Paint.Align.RIGHT ? x - tw : x - tw * 0.5f);
            cv.drawRoundRect(left, y - th * 0.5f, left + tw, y + th * 0.5f, 5f, 5f, bg);
            float tx = align == Paint.Align.LEFT ? (left + 7f) : (align == Paint.Align.RIGHT ? (left + tw - 7f) : x);
            cv.drawText(text, tx, y + txt.getTextSize() * 0.35f, txt);
        }

        private static int linkProgram(String vSrc, String fSrc) {
            int vs = compileShader(GLES20.GL_VERTEX_SHADER, vSrc);
            int fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fSrc);
            if (vs == 0 || fs == 0) return 0;
            int prog = GLES20.glCreateProgram();
            GLES20.glAttachShader(prog, vs);
            GLES20.glAttachShader(prog, fs);
            GLES20.glLinkProgram(prog);
            int[] status = new int[1];
            GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, status, 0);
            if (status[0] == 0) {
                Log.e(TAG, "GL link failed: " + GLES20.glGetProgramInfoLog(prog));
                GLES20.glDeleteProgram(prog);
                return 0;
            }
            GLES20.glDeleteShader(vs);
            GLES20.glDeleteShader(fs);
            return prog;
        }

        private static int compileShader(int type, String src) {
            int s = GLES20.glCreateShader(type);
            GLES20.glShaderSource(s, src);
            GLES20.glCompileShader(s);
            int[] status = new int[1];
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, status, 0);
            if (status[0] == 0) {
                Log.e(TAG, "GL shader compile failed (" + type + "): " + GLES20.glGetShaderInfoLog(s));
                GLES20.glDeleteShader(s);
                return 0;
            }
            return s;
        }
    }
}
