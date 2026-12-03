package io.github.internetbugs.localainotif;

import android.graphics.BlendMode;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Shader;
import android.text.Layout;
import android.view.Gravity;
import android.view.View;
import android.widget.TextView;

/** Draws a moving highlight through the host's actual shaped and ellipsized glyphs. */
final class GlyphShimmer {
    private final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Matrix transform = new Matrix();
    private final LinearGradient light = band(GlowStyle.XIAOAI_LIGHT_ORANGE, GlowStyle.XIAOAI_LIGHT_ROSE,
            GlowStyle.XIAOAI_LIGHT_VIOLET, GlowStyle.XIAOAI_LIGHT_BLUE);
    private final LinearGradient dark = band(GlowStyle.XIAOAI_DARK_ORANGE, GlowStyle.XIAOAI_DARK_ROSE,
            GlowStyle.XIAOAI_DARK_VIOLET, GlowStyle.XIAOAI_DARK_BLUE);

    GlyphShimmer() {
        ink.setBlendMode(BlendMode.SRC_IN);
    }

    private static LinearGradient band(int orange, int rose, int violet, int blue) {
        return new LinearGradient(0, 0, 1, 0,
                new int[]{orange & 0xffffff, orange, rose, violet, blue, blue & 0xffffff},
                new float[]{0, .19f, .39f, .61f, .81f, 1}, Shader.TileMode.CLAMP);
    }

    void draw(Canvas canvas, TextView view, float phase, float alpha, boolean darkSurface) {
        Layout layout = view.getLayout();
        if (layout == null || alpha <= 0 || view.getWidth() <= 0) return;
        int left = view.getCompoundPaddingLeft(), top = view.getExtendedPaddingTop();
        int right = view.getWidth() - view.getCompoundPaddingRight();
        int bottom = view.getHeight() - view.getExtendedPaddingBottom();
        int width = right - left;
        if (width <= 0 || bottom <= top) return;
        float bandWidth = Math.max(24 * view.getResources().getDisplayMetrics().density, width * .48f);
        float progress = view.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL ? 1f - phase : phase;
        float x = left - bandWidth + progress * (width + bandWidth);
        float start = Math.max(left, x), end = Math.min(right, x + bandWidth);
        if (end <= start) return;
        int save = canvas.save();
        canvas.clipRect(start, top, end, bottom);
        int layer = canvas.saveLayer(start, top, end, bottom, null);
        int spare = Math.max(0, bottom - top - layout.getHeight());
        int gravity = view.getGravity() & Gravity.VERTICAL_GRAVITY_MASK;
        int offset = gravity == Gravity.BOTTOM ? spare : gravity == Gravity.CENTER_VERTICAL ? spare / 2 : 0;
        int position = canvas.save();
        canvas.translate(left - view.getScrollX(), top + offset - view.getScrollY());
        layout.draw(canvas);
        canvas.restoreToCount(position);
        LinearGradient gradient = darkSurface ? dark : light;
        transform.setScale(bandWidth, 1f);
        transform.postTranslate(x, 0);
        gradient.setLocalMatrix(transform);
        ink.setShader(gradient);
        ink.setAlpha(Math.round(245 * alpha));
        canvas.drawRect(start, top, end, bottom, ink);
        canvas.restoreToCount(layer);
        canvas.restoreToCount(save);
    }
}
