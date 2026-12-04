package io.github.internetbugs.localainotif;

import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ComposeShader;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.text.Layout;
import android.text.style.ReplacementSpan;
import android.view.View;
import android.widget.TextView;

import java.util.function.Consumer;

/**
 * Shared AI notification summary visual primitives supporting both:
 * <ul>
 *   <li><b>Super XiaoAi Glow (超级小爱流光)</b>: Warm Tangerine-Orange → Luminous Coral-Rose →
 *       Lavender-Violet → Electric Blue neon accents with clean high-contrast body text.</li>
 *   <li><b>Nebula Aurora (星云极光)</b>: Cool Sky Cyan → Azure → Ice Violet liquid-glass styling.</li>
 * </ul>
 * Used identically by SystemUI ({@link SystemUiGroupText}, {@link SystemUiNotificationRecap})
 * and Settings previews ({@link HyperSettingsUi}).
 */
final class NebulaSummaryVisuals {
    static final String LABEL = "AI 摘要";
    static final String RECAP_LABEL = NotificationRecap.LABEL;

    // --- Nebula Aurora (cool) stops ---
    static final int DARK_CYAN = 0xFF7CEBFF;
    static final int DARK_AZURE = 0xFF8CC4FF;
    static final int DARK_VIOLET = 0xFFCDB4FF;
    static final int DARK_BODY_TINT_TARGET = 0xFFAEDBFF;

    static final int LIGHT_CYAN = 0xFF0E99E6;
    static final int LIGHT_AZURE = 0xFF256CEB;
    static final int LIGHT_VIOLET = 0xFF6F4FF0;
    static final int LIGHT_BODY_TINT_TARGET = 0xFF1F4EC4;

    private static final int[] NEBULA_DARK_BADGE_COLORS = {DARK_CYAN, DARK_AZURE, DARK_VIOLET};
    private static final int[] NEBULA_LIGHT_BADGE_COLORS = {LIGHT_CYAN, LIGHT_AZURE, LIGHT_VIOLET};
    private static final float[] NEBULA_BADGE_STOPS = {0f, 0.48f, 1f};

    private static final int[] NEBULA_DARK_WAVE_COLORS = {
            0x007CEBFF, 0x4C7CEBFF, 0x6270B8FF, 0x7CEFF9FF, 0x54CDB4FF, 0x00CDB4FF
    };
    private static final int[] NEBULA_LIGHT_WAVE_COLORS = {
            0x000E99E6, 0x360E99E6, 0x48256CEB, 0x5678B8FF, 0x3C6F4FF0, 0x006F4FF0
    };
    private static final float[] NEBULA_WAVE_STOPS = {0f, 0.20f, 0.42f, 0.56f, 0.78f, 1f};

    // --- Super XiaoAi Glow (warm-cool neon) stops ---
    static final int XIAOAI_DARK_BODY_TINT_TARGET = 0xFFEAE4FF;
    static final int XIAOAI_LIGHT_BODY_TINT_TARGET = 0xFF2C2658;

    private static final int[] XIAOAI_DARK_BADGE_COLORS = {
            0xFFFFA552, 0xFFFF5C9E, 0xFFC185FF, 0xFF66B8FF
    };
    private static final int[] XIAOAI_LIGHT_BADGE_COLORS = {
            0xFFEA641C, 0xFFD92B77, 0xFF7D45EC, 0xFF1E70EB
    };
    private static final float[] XIAOAI_BADGE_STOPS = {0f, 0.34f, 0.68f, 1f};

    private static final int[] XIAOAI_DARK_WAVE_COLORS = {
            0x00FF9238, 0x4EFF8E44, 0x64FF4B94, 0x84FFF4F8, 0x5EC078FF, 0x4A4C9CFF, 0x004C9CFF
    };
    private static final int[] XIAOAI_LIGHT_WAVE_COLORS = {
            0x00F26D1F, 0x38F26D1F, 0x48E52B7A, 0x58B47BFF, 0x428C46F2, 0x341E78F5, 0x001E78F5
    };
    private static final float[] XIAOAI_WAVE_STOPS = {0f, 0.16f, 0.36f, 0.52f, 0.70f, 0.86f, 1f};

    private static final int[] VERT_FEATHER_COLORS = {
            0x00FFFFFF, 0xEEFFFFFF, 0xFFFFFFFF, 0xEEFFFFFF, 0x00FFFFFF
    };
    private static final float[] VERT_FEATHER_STOPS = {0f, 0.24f, 0.50f, 0.76f, 1f};

    private NebulaSummaryVisuals() {}

    /**
     * Infers whether the host notification card surface is dark by inspecting the native ink color
     * luminance (light ink => dark/lockscreen card surface; dark ink => light shade card surface).
     */
    static boolean isDarkSurfaceFromInk(int inkColor, boolean fallbackNightMode) {
        if (Color.alpha(inkColor) < 24) return fallbackNightMode;
        float lum = 0.299f * Color.red(inkColor)
                + 0.587f * Color.green(inkColor)
                + 0.114f * Color.blue(inkColor);
        return lum >= 136f;
    }

    static boolean isDarkSurface(View host, TextView refText) {
        Configuration cfg = host.getResources().getConfiguration();
        boolean fallbackNight = (cfg.uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        return refText == null
                ? fallbackNight
                : isDarkSurfaceFromInk(refText.getCurrentTextColor(), fallbackNight);
    }

    /**
     * Under Super XiaoAi Glow, keeps body ink crisp & close to native contrast (subtle 9% cool
     * lavender/indigo blend) so multi-line Chinese summaries stay effortless to read.
     * Under Nebula Aurora, preserves the original 17–20% ice-cyan/indigo blend.
     */
    static int tintSummaryBodyColor(int baseInkColor, boolean darkSurface, boolean xiaoAi) {
        int a = Color.alpha(baseInkColor);
        int target;
        float amount;
        if (xiaoAi) {
            target = darkSurface ? XIAOAI_DARK_BODY_TINT_TARGET : XIAOAI_LIGHT_BODY_TINT_TARGET;
            amount = 0.09f;
        } else {
            target = darkSurface ? DARK_BODY_TINT_TARGET : LIGHT_BODY_TINT_TARGET;
            amount = darkSurface ? 0.20f : 0.17f;
        }
        int r = Math.round(Color.red(baseInkColor) + (Color.red(target) - Color.red(baseInkColor)) * amount);
        int g = Math.round(Color.green(baseInkColor) + (Color.green(target) - Color.green(baseInkColor)) * amount);
        int b = Math.round(Color.blue(baseInkColor) + (Color.blue(target) - Color.blue(baseInkColor)) * amount);
        return Color.argb(a, clamp255(r), clamp255(g), clamp255(b));
    }

    private static int[] badgeColors(boolean darkSurface, boolean xiaoAi) {
        if (xiaoAi) {
            return darkSurface ? XIAOAI_DARK_BADGE_COLORS : XIAOAI_LIGHT_BADGE_COLORS;
        }
        return darkSurface ? NEBULA_DARK_BADGE_COLORS : NEBULA_LIGHT_BADGE_COLORS;
    }

    private static float[] badgeStops(boolean xiaoAi) {
        return xiaoAi ? XIAOAI_BADGE_STOPS : NEBULA_BADGE_STOPS;
    }

    static LinearGradient createHorizontalBadgeGradient(
            float left, float right, boolean darkSurface, boolean xiaoAi) {
        return new LinearGradient(
                left, 0f, Math.max(left + 1f, right), 0f,
                badgeColors(darkSurface, xiaoAi), badgeStops(xiaoAi), Shader.TileMode.CLAMP);
    }

    static LinearGradient createDiagonalSparkleGradient(
            float x0, float y0, float x1, float y1, boolean darkSurface, boolean xiaoAi) {
        return new LinearGradient(
                x0, y0, x1, y1,
                badgeColors(darkSurface, xiaoAi), badgeStops(xiaoAi), Shader.TileMode.CLAMP);
    }

    static LinearGradient createHairlineGradient(
            float top, float bottom, boolean darkSurface, boolean xiaoAi) {
        int mid = xiaoAi
                ? (darkSurface ? 0x90E29BFF : 0x648E54E8)
                : (darkSurface ? 0x8A9EE2FF : 0x5A2E72EC);
        return new LinearGradient(
                0f, top, 0f, Math.max(top + 1f, bottom),
                new int[]{0x00000000, mid, 0x00000000},
                new float[]{0f, 0.5f, 1f},
                Shader.TileMode.CLAMP);
    }

    static LinearGradient createGlintSheenGradient(
            float bandWidth, boolean darkSurface, boolean xiaoAi) {
        int edge = xiaoAi
                ? (darkSurface ? 0x58FF8AB8 : 0x48D84E9A)
                : (darkSurface ? 0x555CE1FF : 0x441CA3EC);
        int core = xiaoAi
                ? (darkSurface ? 0xF5FFF8F4 : 0xE8FFFFFF)
                : (darkSurface ? 0xF0FFFFFF : 0xE6FFFFFF);
        return new LinearGradient(
                0f, 0f, Math.max(1f, bandWidth), 0f,
                new int[]{0x00FFFFFF, edge, core, edge, 0x00FFFFFF},
                new float[]{0f, 0.24f, 0.50f, 0.76f, 1f},
                Shader.TileMode.CLAMP);
    }

    private static LinearGradient createScanWaveGradient(float bandWidth, boolean darkSurface, boolean xiaoAi) {
        if (xiaoAi) {
            return new LinearGradient(
                    0f, 0f, Math.max(1f, bandWidth), 0f,
                    darkSurface ? XIAOAI_DARK_WAVE_COLORS : XIAOAI_LIGHT_WAVE_COLORS,
                    XIAOAI_WAVE_STOPS,
                    Shader.TileMode.CLAMP);
        }
        return new LinearGradient(
                0f, 0f, Math.max(1f, bandWidth), 0f,
                darkSurface ? NEBULA_DARK_WAVE_COLORS : NEBULA_LIGHT_WAVE_COLORS,
                NEBULA_WAVE_STOPS,
                Shader.TileMode.CLAMP);
    }

    static LinearGradient createTextTrailGradient(float trailWidth, boolean darkSurface, boolean xiaoAi) {
        if (xiaoAi) {
            int[] colors = darkSurface
                    ? new int[]{0x00FF9238, 0x7CFF8A42, 0xDCFFF4F0, 0x84C07AFF, 0x584E9EFF, 0x004E9EFF}
                    : new int[]{0x00EA641C, 0x66EA641C, 0xC8D92B77, 0x747D45EC, 0x501E70EB, 0x001E70EB};
            return new LinearGradient(
                    0f, 0f, Math.max(1f, trailWidth), 0f,
                    colors, new float[]{0f, 0.20f, 0.48f, 0.72f, 0.88f, 1f}, Shader.TileMode.CLAMP);
        }
        int[] colors = darkSurface
                ? new int[]{0x005CE1FF, 0x785CE1FF, 0xD8EDF6FF, 0x80A17DFF, 0x00A17DFF}
                : new int[]{0x000E99E6, 0x660E99E6, 0xC8256CEB, 0x706F4FF0, 0x006F4FF0};
        return new LinearGradient(
                0f, 0f, Math.max(1f, trailWidth), 0f,
                colors, new float[]{0f, 0.24f, 0.52f, 0.78f, 1f}, Shader.TileMode.CLAMP);
    }

    /**
     * Creates a vertically soft-feathered horizontal wave shader so the 14-degree tilted
     * optical sweep floats weightlessly inside the text zone with zero hard top/bottom clip edges.
     */
    static Shader createFeatheredWaveShader(
            float bandWidth, float top, float bottom, boolean darkSurface, boolean xiaoAi) {
        LinearGradient horizontal = createScanWaveGradient(bandWidth, darkSurface, xiaoAi);
        LinearGradient verticalFeather = new LinearGradient(
                0f, top, 0f, Math.max(top + 1f, bottom),
                VERT_FEATHER_COLORS,
                VERT_FEATHER_STOPS,
                Shader.TileMode.CLAMP);
        return new ComposeShader(horizontal, verticalFeather, PorterDuff.Mode.MULTIPLY);
    }

    /**
     * Builds a sharp, concave 4-point AI sparkle centered at (cx, cy).
     */
    static void buildSparklePath(float cx, float cy, float radius, Path out) {
        out.reset();
        if (radius <= 0f) return;
        float inner = radius * 0.24f;
        out.moveTo(cx, cy - radius);
        out.quadTo(cx + inner * 0.42f, cy - inner * 0.42f, cx + radius, cy);
        out.quadTo(cx + inner * 0.42f, cy + inner * 0.42f, cx, cy + radius);
        out.quadTo(cx - inner * 0.42f, cy + inner * 0.42f, cx - radius, cy);
        out.quadTo(cx - inner * 0.42f, cy - inner * 0.42f, cx, cy - radius);
        out.close();
    }

    static float drawDualSparkle(
            Canvas canvas,
            float left,
            float centerY,
            float primaryR,
            boolean darkSurface,
            boolean xiaoAi,
            float alphaScale,
            float bloom,
            Shader shader,
            Paint fillPaint,
            Path path) {
        float totalW = dualSparkleWidth(primaryR);
        if (alphaScale <= 0.01f || primaryR <= 0.5f) return totalW;

        float pCx = left + primaryR;
        float pCy = centerY + primaryR * 0.10f;
        float pR = primaryR * (1f + 0.14f * bloom);
        float sCx = left + primaryR * 2.02f;
        float sCy = centerY - primaryR * 0.54f;
        float sR = primaryR * 0.47f * (1f + 0.18f * bloom);

        drawSparkleInternal(canvas, left, centerY, primaryR, totalW, pCx, pCy, pR, 1.18f,
                sCx, sCy, sR, darkSurface, xiaoAi, alphaScale, bloom, shader, fillPaint, path);
        return totalW;
    }

    /**
     * Draws a single centered 4-point AI sparkle for "AI 概括" (visually distinct from the dual
     * sparkles used by multi-notification "AI 摘要", while sharing identical glow optics).
     */
    static float drawSingleSparkle(
            Canvas canvas,
            float left,
            float centerY,
            float radius,
            boolean darkSurface,
            boolean xiaoAi,
            float alphaScale,
            float bloom,
            Shader shader,
            Paint fillPaint,
            Path path) {
        float totalW = singleSparkleWidth(radius);
        if (alphaScale <= 0.01f || radius <= 0.5f) return totalW;

        float cx = left + totalW * 0.5f;
        float r = radius * (1f + 0.16f * bloom);

        drawSparkleInternal(canvas, left, centerY, radius, totalW, cx, centerY, r, 1.22f,
                0f, 0f, 0f, darkSurface, xiaoAi, alphaScale, bloom, shader, fillPaint, path);
        return totalW;
    }

    private static void drawSparkleInternal(
            Canvas canvas,
            float left, float centerY, float baseR, float totalW,
            float pCx, float pCy, float pR, float haloRatio,
            float sCx, float sCy, float sR,
            boolean darkSurface, boolean xiaoAi,
            float alphaScale, float bloom,
            Shader shader, Paint fillPaint, Path path) {
        if (bloom > 0.02f) {
            fillPaint.setShader(null);
            int haloColor = xiaoAi
                    ? (darkSurface ? 0xFFFF865C : 0xFFD93B88)
                    : (darkSurface ? DARK_CYAN : LIGHT_AZURE);
            int haloAlpha = clamp255(Math.round((darkSurface ? 92f : 64f) * bloom * alphaScale));
            if (haloAlpha > 0) {
                fillPaint.setColor(withAlpha(haloColor, haloAlpha));
                canvas.drawCircle(pCx, pCy, pR * haloRatio, fillPaint);
            }
        }

        Shader useShader = shader != null
                ? shader
                : createDiagonalSparkleGradient(
                        left, centerY - baseR,
                        left + totalW, centerY + baseR,
                        darkSurface, xiaoAi);
        fillPaint.setShader(useShader);
        fillPaint.setAlpha(clamp255(Math.round(255f * alphaScale)));

        buildSparklePath(pCx, pCy, pR, path);
        canvas.drawPath(path, fillPaint);

        if (sR > 0f) {
            buildSparklePath(sCx, sCy, sR, path);
            canvas.drawPath(path, fillPaint);
        }

        fillPaint.setShader(null);
        float coreAlpha = ((darkSurface ? 0.58f : 0.44f) + 0.38f * bloom) * alphaScale;
        int coreOp = clamp255(Math.round(255f * coreAlpha));
        if (coreOp > 0) {
            fillPaint.setColor(xiaoAi
                    ? Color.argb(coreOp, 255, 248, 244)
                    : Color.argb(coreOp, 245, 252, 255));
            buildSparklePath(pCx, pCy, pR * 0.46f, path);
            canvas.drawPath(path, fillPaint);
        }
    }

    /**
     * Draws a softly feathered 14-degree tilted optical light wave across the given bounds.
     * Used for both the subtle thinking scanlight and the hero Wave Wash reveal wavefront.
     */
    static void drawTiltedNebulaWave(
            Canvas canvas,
            float left, float top, float right, float bottom,
            float centerX,
            float bandWidth,
            float intensity,
            boolean darkSurface,
            Shader waveShader,
            Matrix shaderMatrix,
            Paint paint) {
        if (intensity <= 0.01f || right <= left || bottom <= top || bandWidth <= 1f) return;

        float h = bottom - top;
        float skewX = -0.24f;
        int saved = canvas.save();
        canvas.clipRect(left, top, right, bottom);
        float midY = (top + bottom) * 0.5f;
        canvas.translate(0f, midY);
        canvas.skew(skewX, 0f);
        canvas.translate(0f, -midY);

        float drawL = centerX - bandWidth * 0.5f;
        float drawR = centerX + bandWidth * 0.5f;
        shaderMatrix.reset();
        shaderMatrix.setScale(bandWidth, h);
        shaderMatrix.postTranslate(drawL, top);
        waveShader.setLocalMatrix(shaderMatrix);
        paint.setShader(waveShader);
        paint.setAlpha(clamp255(Math.round(255f * intensity)));
        canvas.drawRect(drawL, top - h * 0.15f, drawR, bottom + h * 0.15f, paint);
        paint.setShader(null);
        canvas.restoreToCount(saved);
    }

    static void drawThinkingScanWave(
            Canvas canvas,
            float left, float top, float right, float bottom,
            float density, boolean rtl, float fadeAlpha, float phase,
            boolean darkSurface, Shader waveShader, Matrix shaderMatrix, Paint wavePaint) {
        float w = right - left;
        if (fadeAlpha <= 0.01f || w <= 0f || bottom <= top) return;
        float bandW = Math.max(76f * density, w * 0.46f);
        float travelStart = rtl ? (w + bandW * 0.40f) : (-bandW * 0.40f);
        float travelEnd = rtl ? (-bandW * 0.40f) : (w + bandW * 0.40f);
        float centerX = left + travelStart + (travelEnd - travelStart) * phase;
        float edgeFade = smoothEnvelope(phase, 0.16f);
        float intensity = fadeAlpha * (0.48f + 0.52f * edgeFade) * (darkSurface ? 1.0f : 0.92f);
        drawTiltedNebulaWave(canvas, left, top, right, bottom, centerX, bandW, intensity,
                darkSurface, waveShader, shaderMatrix, wavePaint);
    }

    static float dualSparkleWidth(float primaryR) {
        return primaryR * 2.52f;
    }

    static float singleSparkleWidth(float radius) {
        return radius * 2.16f;
    }

    static float smoothEnvelope(float t, float attack) {
        if (t <= 0f || t >= 1f) return 0f;
        float u = t < attack ? (t / attack) : ((1f - t) / (1f - attack));
        return u * u * (3f - 2f * u);
    }

    private static int withAlpha(int color, int alpha) {
        return Color.argb(clamp255(alpha), Color.red(color), Color.green(color), Color.blue(color));
    }

    static int clamp255(int v) {
        return Math.max(0, Math.min(255, v));
    }

    /**
     * Reusable zero-allocation Wave Wash + Thinking Scanlight renderer shared by
     * {@link SystemUiGroupText} and {@link SystemUiNotificationRecap}.
     */
    static final class WaveWashRenderer {
        private final GlyphShimmer ink = new GlyphShimmer();
        private final Paint wavePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint maskPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint trailPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Matrix shaderMatrix = new Matrix();

        private Shader scanWaveShader;
        private LinearGradient spectrumShader, rimShader;
        private boolean spectrumDark, spectrumWarm;
        private boolean cachedWaveDark;
        private boolean cachedWaveXiaoAi;
        private LinearGradient revealMaskShader;
        private float cachedMaskFeather;
        private boolean cachedMaskRtl;
        private LinearGradient textTrailShader;
        private float cachedTrailWidth;
        private boolean cachedTrailDark;
        private boolean cachedTrailXiaoAi;

        WaveWashRenderer() {
            wavePaint.setStyle(Paint.Style.FILL);
            maskPaint.setStyle(Paint.Style.FILL);
            maskPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_IN));
            trailPaint.setStyle(Paint.Style.FILL);
            trailPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP));
        }

        void invalidateStyle() {
            scanWaveShader = null;
            spectrumShader = rimShader = null;
            textTrailShader = null;
        }

        private void ensureSpectrum(boolean dark, boolean warm) {
            if (spectrumShader != null && spectrumDark == dark && spectrumWarm == warm) return;
            spectrumShader = new LinearGradient(0f, 0f, 1f, 0f, SpectrumInk.colors(dark, warm),
                    SpectrumInk.positions(), Shader.TileMode.REPEAT);
            rimShader = new LinearGradient(0f, 0f, 1f, 0f, SpectrumInk.rimColors(dark, warm),
                    SpectrumInk.rimPositions(), Shader.TileMode.REPEAT);
            spectrumDark = dark;
            spectrumWarm = warm;
        }

        private void drawInkPass(Canvas c, float l, float t, float r, float b,
                Shader shader, int opacity, Consumer<Canvas> stencil) {
            int layer = c.saveLayer(l, t, r, b, null);
            try {
                shader.setLocalMatrix(shaderMatrix);
                wavePaint.setShader(shader);
                wavePaint.setAlpha(opacity);
                c.drawRect(l, t, r, b, wavePaint);
                ink.retainInk(c, l, t, r, b, stencil);
            } finally {
                wavePaint.setShader(null);
                wavePaint.setAlpha(255);
                c.restoreToCount(layer);
            }
        }

        private void ensureWaveShader(boolean darkSurface, boolean xiaoAiStyle) {
            if (scanWaveShader != null && cachedWaveDark == darkSurface
                    && cachedWaveXiaoAi == xiaoAiStyle) {
                return;
            }
            cachedWaveDark = darkSurface;
            cachedWaveXiaoAi = xiaoAiStyle;
            scanWaveShader = createFeatheredWaveShader(1f, 0f, 1f, darkSurface, xiaoAiStyle);
        }

        private void ensureMaskShader(float feather, boolean rtl) {
            if (revealMaskShader != null && cachedMaskRtl == rtl
                    && Math.abs(cachedMaskFeather - feather) < 1f) {
                return;
            }
            cachedMaskFeather = feather;
            cachedMaskRtl = rtl;
            revealMaskShader = rtl
                    ? new LinearGradient(0f, 0f, feather, 0f, 0x00FFFFFF, 0xFFFFFFFF, Shader.TileMode.CLAMP)
                    : new LinearGradient(0f, 0f, feather, 0f, 0xFFFFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP);
        }

        private void ensureTextTrailShader(float trailW, boolean darkSurface, boolean xiaoAiStyle) {
            if (textTrailShader != null && cachedTrailDark == darkSurface
                    && cachedTrailXiaoAi == xiaoAiStyle
                    && Math.abs(cachedTrailWidth - trailW) < 1f) {
                return;
            }
            cachedTrailWidth = trailW;
            cachedTrailDark = darkSurface;
            cachedTrailXiaoAi = xiaoAiStyle;
            textTrailShader = createTextTrailGradient(trailW, darkSurface, xiaoAiStyle);
        }

        void drawThinking(Canvas canvas, float left, float top, float right, float bottom,
                float density, boolean rtl, float fadeAlpha, float phase,
                boolean darkSurface, boolean xiaoAiStyle, Consumer<Canvas> glyphMask, Consumer<Canvas> rimMask) {
            if (fadeAlpha <= 0.01f || right <= left || bottom <= top) return;
            if (glyphMask == null) {
                ensureWaveShader(darkSurface, xiaoAiStyle);
                drawThinkingScanWave(canvas, left, top, right, bottom, density, rtl, fadeAlpha, phase,
                        darkSurface, scanWaveShader, shaderMatrix, wavePaint);
                return;
            }
            ensureSpectrum(darkSurface, xiaoAiStyle);
            float width = right - left;
            shaderMatrix.setScale(rtl ? -width : width, 1f);
            shaderMatrix.postTranslate(SpectrumInk.origin(left, width, phase, rtl), 0f);
            int alpha = Math.round(Math.min(1f, fadeAlpha) * 255f);
            if (rimMask != null) drawInkPass(canvas, left, top, right, bottom, rimShader, alpha, rimMask);
            drawInkPass(canvas, left, top, right, bottom, spectrumShader, alpha, glyphMask);
        }

        void drawWashReveal(Canvas canvas, float w, float h, Layout layout, float density,
                boolean rtl, float progress, boolean darkSurface, boolean xiaoAiStyle,
                float alphaScale, Consumer<Canvas> drawContent, Consumer<Canvas> glyphMask) {
            float contentSpan = w;
            if (layout != null && layout.getLineCount() > 0) {
                float maxLineW = 0f;
                for (int i = 0; i < layout.getLineCount(); i++) {
                    maxLineW = Math.max(maxLineW, layout.getLineWidth(i));
                }
                if (maxLineW > 0f) {
                    contentSpan = Math.min(w, Math.max(w * 0.65f, maxLineW + 32f * density));
                }
            }
            float feather = Math.max(40f * density, contentSpan * 0.28f);
            float startX = rtl ? (w + feather * 0.35f) : (-feather * 0.35f);
            float endX = rtl ? (w - contentSpan - feather * 1.15f) : (contentSpan + feather * 1.15f);
            float waveX = startX + (endX - startX) * progress;
            float waveEnvelope = smoothEnvelope(progress, 0.24f);

            int layer = alphaScale >= 0.999f
                    ? canvas.saveLayer(0f, 0f, w, h, null)
                    : canvas.saveLayerAlpha(0f, 0f, w, h, clamp255(Math.round(255f * alphaScale)));
            drawContent.accept(canvas);

            if (waveEnvelope > 0.01f) {
                float trailW = Math.max(58f * density, contentSpan * 0.38f);
                ensureTextTrailShader(trailW, darkSurface, xiaoAiStyle);
                float trailLeft = rtl ? (waveX - trailW * 0.22f) : (waveX - trailW * 0.78f);
                shaderMatrix.reset();
                shaderMatrix.setTranslate(trailLeft, 0f);
                textTrailShader.setLocalMatrix(shaderMatrix);
                trailPaint.setShader(textTrailShader);
                trailPaint.setAlpha(clamp255(Math.round(255f * waveEnvelope)));
                canvas.drawRect(0f, 0f, w, h, trailPaint);
                trailPaint.setShader(null);
            }

            ensureMaskShader(feather, rtl);
            float maskOriginX = rtl ? waveX : (waveX - feather);
            shaderMatrix.reset();
            shaderMatrix.setTranslate(maskOriginX, 0f);
            revealMaskShader.setLocalMatrix(shaderMatrix);
            maskPaint.setShader(revealMaskShader);
            canvas.drawRect(0f, 0f, w, h, maskPaint);
            maskPaint.setShader(null);

            canvas.restoreToCount(layer);

            if (waveEnvelope > 0.01f) {
                float bandW = Math.max(62f * density, contentSpan * 0.38f);
                ensureWaveShader(darkSurface, xiaoAiStyle);
                int front = glyphMask == null ? -1 : canvas.saveLayer(0f, 0f, w, h, null);
                try {
                    drawTiltedNebulaWave(
                            canvas, 0f, 0f, w, h, waveX, bandW,
                            waveEnvelope * (darkSurface ? 1.0f : 0.94f) * alphaScale,
                            darkSurface, scanWaveShader, shaderMatrix, wavePaint);
                    if (glyphMask != null) ink.retainInk(canvas, 0f, 0f, w, h, glyphMask);
                } finally {
                    if (front >= 0) canvas.restoreToCount(front);
                }
            }
        }
    }

    /**
     * Inline frameless prefix placed at index 0 of AI summary / recap text:
     * [Dual or single 4-point sparkle] + [Gradient SemiBold label] + [0.8dp fading vertical hairline].
     */
    static final class InlineBadgeSpan extends ReplacementSpan {
        private final float density;
        private final boolean singleSparkle;
        private final String label;
        private final float minRadiusDp;
        private final float radiusRatio;
        private final float gapAfterSparkleDp;

        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint glintLabelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint hairlinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path sparklePath = new Path();
        private final Matrix shaderMatrix = new Matrix();

        private boolean darkSurface = true;
        private boolean xiaoAiStyle = GlowStyle.isXiaoAi();
        private float alphaScale = 1f;
        private float sparkleBloom;
        private float glintProgress = -1f;
        private float glintIntensity;

        private float cachedTextSize = Float.NaN;
        private boolean cachedDark;
        private boolean cachedXiaoAi;
        private float cachedSparkleR;
        private float cachedSparkleW;
        private float cachedLabelW;
        private LinearGradient sparkleShader;
        private LinearGradient labelShader;
        private LinearGradient glintShader;
        private LinearGradient hairlineShader;
        private float cachedHairlineHalfH;

        static InlineBadgeSpan forGroupSummary(float density) {
            return new InlineBadgeSpan(density, false, LABEL, 4.4f, 0.355f, 3.0f);
        }

        static InlineBadgeSpan forRecap(float density) {
            return new InlineBadgeSpan(density, true, RECAP_LABEL, 4.7f, 0.38f, 2.8f);
        }

        private InlineBadgeSpan(float density, boolean singleSparkle, String label,
                float minRadiusDp, float radiusRatio, float gapAfterSparkleDp) {
            this.density = density;
            this.singleSparkle = singleSparkle;
            this.label = label;
            this.minRadiusDp = minRadiusDp;
            this.radiusRatio = radiusRatio;
            this.gapAfterSparkleDp = gapAfterSparkleDp;
            Typeface semiBold = Typeface.create(Typeface.DEFAULT, 600, false);
            fillPaint.setStyle(Paint.Style.FILL);
            labelPaint.setTypeface(semiBold);
            labelPaint.setLetterSpacing(0.015f);
            glintLabelPaint.setTypeface(semiBold);
            glintLabelPaint.setLetterSpacing(0.015f);
            hairlinePaint.setStyle(Paint.Style.STROKE);
            hairlinePaint.setStrokeCap(Paint.Cap.ROUND);
            hairlinePaint.setStrokeWidth(Math.max(1f, 0.80f * density));
        }

        void setDarkSurface(boolean dark) {
            if (darkSurface != dark) {
                darkSurface = dark;
                invalidateShaders();
            }
        }

        void setXiaoAiStyle(boolean xiaoAi) {
            if (xiaoAiStyle != xiaoAi) {
                xiaoAiStyle = xiaoAi;
                invalidateShaders();
            }
        }

        void syncAnimationState(boolean dark, boolean xiaoAi, float alpha, float bloom,
                float glintPos, float glintInt) {
            if (darkSurface != dark || xiaoAiStyle != xiaoAi) {
                darkSurface = dark;
                xiaoAiStyle = xiaoAi;
                invalidateShaders();
            }
            alphaScale = alpha;
            sparkleBloom = bloom;
            glintProgress = glintPos;
            glintIntensity = glintInt;
        }

        void invalidateShaders() {
            sparkleShader = null;
            labelShader = null;
            glintShader = null;
            hairlineShader = null;
        }

        private void ensureMetrics(Paint hostPaint) {
            float ts = hostPaint.getTextSize();
            if (Math.abs(ts - cachedTextSize) < 0.25f && cachedDark == darkSurface
                    && cachedXiaoAi == xiaoAiStyle && labelShader != null) {
                return;
            }
            cachedTextSize = ts;
            cachedDark = darkSurface;
            cachedXiaoAi = xiaoAiStyle;
            cachedSparkleR = Math.max(minRadiusDp * density, ts * radiusRatio);
            cachedSparkleW = singleSparkle
                    ? singleSparkleWidth(cachedSparkleR)
                    : dualSparkleWidth(cachedSparkleR);

            float badgeTextSize = ts * 0.90f;
            labelPaint.setTextSize(badgeTextSize);
            glintLabelPaint.setTextSize(badgeTextSize);
            cachedLabelW = labelPaint.measureText(label);

            sparkleShader = createDiagonalSparkleGradient(
                    0f, -cachedSparkleR, cachedSparkleW, cachedSparkleR, darkSurface, xiaoAiStyle);
            labelShader = createHorizontalBadgeGradient(
                    0f, cachedLabelW, darkSurface, xiaoAiStyle);
            glintShader = createGlintSheenGradient(
                    Math.max(24f * density, cachedLabelW * 0.65f), darkSurface, xiaoAiStyle);
            hairlineShader = null;
        }

        @Override
        public int getSize(Paint paint, CharSequence text, int start, int end, Paint.FontMetricsInt fm) {
            ensureMetrics(paint);
            float gapAfterSparkle = gapAfterSparkleDp * density;
            float gapBeforeHairline = 4.8f * density;
            float hairlineW = Math.max(1f, 0.80f * density);
            float gapAfterHairline = 5.0f * density;
            return Math.round(cachedSparkleW + gapAfterSparkle + cachedLabelW
                    + gapBeforeHairline + hairlineW + gapAfterHairline);
        }

        @Override
        public void draw(Canvas canvas, CharSequence text, int start, int end,
                float x, int top, int y, int bottom, Paint paint) {
            ensureMetrics(paint);
            if (alphaScale <= 0.01f) return;

            float capH = -paint.ascent() * 0.72f;
            float opticalMidY = y - capH * 0.5f;

            shaderMatrix.reset();
            shaderMatrix.setTranslate(x, opticalMidY);
            sparkleShader.setLocalMatrix(shaderMatrix);
            if (singleSparkle) {
                drawSingleSparkle(canvas, x, opticalMidY, cachedSparkleR, darkSurface, xiaoAiStyle,
                        alphaScale, sparkleBloom, sparkleShader, fillPaint, sparklePath);
            } else {
                drawDualSparkle(canvas, x, opticalMidY, cachedSparkleR, darkSurface, xiaoAiStyle,
                        alphaScale, sparkleBloom, sparkleShader, fillPaint, sparklePath);
            }

            float gapAfterSparkle = gapAfterSparkleDp * density;
            float labelX = x + cachedSparkleW + gapAfterSparkle;
            float labelBaseline = opticalMidY - (labelPaint.ascent() + labelPaint.descent()) * 0.5f;

            shaderMatrix.reset();
            shaderMatrix.setTranslate(labelX, 0f);
            labelShader.setLocalMatrix(shaderMatrix);
            labelPaint.setShader(labelShader);
            labelPaint.setAlpha(clamp255(Math.round(255f * alphaScale)));
            canvas.drawText(label, labelX, labelBaseline, labelPaint);
            labelPaint.setShader(null);

            if (glintProgress >= 0f && glintIntensity > 0.01f) {
                float sheenW = Math.max(24f * density, cachedLabelW * 0.65f);
                float totalSpan = cachedSparkleW + gapAfterSparkle + cachedLabelW;
                float sheenLeft = (x - sheenW) + (totalSpan + sheenW * 2f) * glintProgress;
                shaderMatrix.reset();
                shaderMatrix.setTranslate(sheenLeft, 0f);
                glintShader.setLocalMatrix(shaderMatrix);
                glintLabelPaint.setShader(glintShader);
                glintLabelPaint.setAlpha(clamp255(Math.round(255f * glintIntensity * alphaScale)));
                canvas.drawText(label, labelX, labelBaseline, glintLabelPaint);
                glintLabelPaint.setShader(null);
            }

            float hairlineW = Math.max(1f, 0.80f * density);
            float hx = labelX + cachedLabelW + 4.8f * density + hairlineW * 0.5f;
            float halfH = capH * 0.50f;
            if (hairlineShader == null || Math.abs(cachedHairlineHalfH - halfH) > 0.5f) {
                cachedHairlineHalfH = halfH;
                hairlineShader = createHairlineGradient(-halfH, halfH, darkSurface, xiaoAiStyle);
            }
            shaderMatrix.reset();
            shaderMatrix.setTranslate(0f, opticalMidY);
            hairlineShader.setLocalMatrix(shaderMatrix);
            hairlinePaint.setShader(hairlineShader);
            float hairlineAlpha = Math.min(1f, (0.86f + 0.25f * sparkleBloom) * alphaScale);
            hairlinePaint.setAlpha(clamp255(Math.round(255f * hairlineAlpha)));
            canvas.drawLine(hx, opticalMidY - halfH, hx, opticalMidY + halfH, hairlinePaint);
            hairlinePaint.setShader(null);
        }
    }
}
