package io.github.internetbugs.localainotif;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.text.Layout;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.style.BackgroundColorSpan;
import android.text.style.CharacterStyle;
import android.text.style.LineBackgroundSpan;
import android.text.style.ParagraphStyle;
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

    /** Canvas origin is the view's viewport. saved is per-overlay scratch, not a new paint per draw. */
    static void drawLayout(Canvas canvas, TextView view, boolean rim, TextPaint saved) {
        Layout layout = view.getLayout();
        int color = view.getCurrentTextColor();
        if (layout == null || !hasInkLayout(view) || (color >>> 24) == 0 || !view.isShown()
                || view.getWindowVisibility() != android.view.View.VISIBLE || !(view.getAlpha() > 0f)) return;
        TextPaint paint = layout.getPaint();
        if (paint.bgColor != 0) return; // a backing rectangle is not glyph coverage
        boolean plain = paint.getShader() == null && paint.getColorFilter() == null && paint.getXfermode() == null
                && paint.getMaskFilter() == null && paint.getPathEffect() == null
                && paint.getStyle() == Paint.Style.FILL;
        if (plain && layout.getText() instanceof Spanned text) {
            int end = text.length();
            plain = text.nextSpanTransition(-1, end, CharacterStyle.class) == end
                    && text.nextSpanTransition(-1, end, ParagraphStyle.class) == end;
        }
        // A styled run can be intentionally transparent or do its own drawing: keep its live
        // coverage in the fill, but never add a shadow/stroke or promote its opacity.
        if (rim && !plain) return;
        int left = view.getCompoundPaddingLeft(), top = view.getExtendedPaddingTop();
        int right = view.getWidth() - view.getCompoundPaddingRight();
        int bottom = view.getHeight() - view.getExtendedPaddingBottom();
        if (right <= left || bottom <= top) return;
        int spare = Math.max(0, bottom - top - layout.getHeight());
        int gravity = view.getGravity() & Gravity.VERTICAL_GRAVITY_MASK;
        int offset = gravity == Gravity.BOTTOM ? spare : gravity == Gravity.CENTER_VERTICAL ? spare / 2 : 0;
        // TextView normally applies its current state color in onDraw. A recap
        // being revealed may not have had a native draw since it was rebound.
        saved.set(paint);
        int save = canvas.save();
        try {
            paint.setColor(plain ? (color | 0xff000000) : color);
            paint.drawableState = view.getDrawableState();
            if (rim) {
                float density = view.getResources().getDisplayMetrics().density;
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeJoin(Paint.Join.ROUND);
                paint.setStrokeWidth(.24f * density);
                paint.setShadowLayer(1.12f * density, 0f, 0f, 0x99ffffff);
            } else if (paint.getShadowLayerRadius() > 0f) {
                paint.clearShadowLayer();
            }
            canvas.clipRect(left, top, right, bottom);
            canvas.translate(left - view.getScrollX(), top + offset - view.getScrollY());
            layout.draw(canvas);
        } finally {
            paint.set(saved);
            canvas.restoreToCount(save);
        }
    }
}
