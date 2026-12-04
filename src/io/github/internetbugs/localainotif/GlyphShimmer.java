package io.github.internetbugs.localainotif;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.text.Layout;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.style.BackgroundColorSpan;
import android.text.style.LineBackgroundSpan;
import android.view.Gravity;
import android.widget.TextView;

import java.util.function.Consumer;

/** Compositing only: the wash renderer owns the wave's shader, geometry and clock. */
final class GlyphShimmer {
    private final Paint dstIn = new Paint();

    GlyphShimmer() {
        dstIn.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_IN));
    }

    // Call on an isolated layer containing only the wave. Compositing the *whole*
    // transparent mask (not individual glyph primitives) also clears the gaps.
    void retainInk(Canvas canvas, float l, float t, float r, float b, Consumer<Canvas> drawInk) {
        int mask = canvas.saveLayer(l, t, r, b, dstIn);
        try {
            drawInk.accept(canvas);
        } finally {
            canvas.restoreToCount(mask);
        }
    }

    // Layout.draw() includes span-drawn backgrounds. Skip these uncommon source
    // rows instead of treating a rectangular background as ink or modifying spans.
    static boolean hasInkLayout(TextView view) {
        Layout layout = view.getLayout();
        if (layout == null || view.length() == 0) return false;
        if (!(layout.getText() instanceof Spanned text)) return true;
        int end = text.length();
        return text.nextSpanTransition(-1, end, BackgroundColorSpan.class) == end
                && text.nextSpanTransition(-1, end, LineBackgroundSpan.class) == end;
    }

    /** Canvas origin is the view's viewport, not its scrolled content origin. */
    static void drawLayout(Canvas canvas, TextView view, boolean daylightCoverage) {
        Layout layout = view.getLayout();
        if (!hasInkLayout(view)) return;
        int left = view.getCompoundPaddingLeft(), top = view.getExtendedPaddingTop();
        int right = view.getWidth() - view.getCompoundPaddingRight();
        int bottom = view.getHeight() - view.getExtendedPaddingBottom();
        if (right <= left || bottom <= top) return;
        int spare = Math.max(0, bottom - top - layout.getHeight());
        int gravity = view.getGravity() & Gravity.VERTICAL_GRAVITY_MASK;
        int offset = gravity == Gravity.BOTTOM ? spare : gravity == Gravity.CENTER_VERTICAL ? spare / 2 : 0;
        // TextView normally applies its current state color in onDraw. A recap
        // being revealed may not have had a native draw since it was rebound.
        TextPaint paint = layout.getPaint();
        int oldColor = paint.getColor();
        int[] oldState = paint.drawableState;
        float radius = paint.getShadowLayerRadius(), dx = paint.getShadowLayerDx(), dy = paint.getShadowLayerDy();
        int shadow = paint.getShadowLayerColor();
        int save = canvas.save();
        try {
            int color = view.getCurrentTextColor();
            paint.setColor(daylightCoverage ? DaylightInk.coverageColor(color) : color);
            paint.drawableState = view.getDrawableState();
            if (radius > 0f) paint.clearShadowLayer();
            canvas.clipRect(left, top, right, bottom);
            canvas.translate(left - view.getScrollX(), top + offset - view.getScrollY());
            layout.draw(canvas);
        } finally {
            paint.setColor(oldColor);
            paint.drawableState = oldState;
            if (radius > 0f) paint.setShadowLayer(radius, dx, dy, shadow);
            canvas.restoreToCount(save);
        }
    }
}
