package io.github.internetbugs.localainotif;

import android.text.TextUtils;
import android.util.TypedValue;
import android.view.View;
import android.widget.TextView;

/** Temporary overrides for one attached keyguard count row, used on the UI thread. */
final class KeyguardCount {
    private static final float AOD_TEXT_DP = 18f;
    final View owner;
    final View row;
    final TextView count;
    final View divider;
    private final Part number;
    private final Part separator;
    private float nativeSize;
    private float appliedSize = Float.NaN;
    private float scaleX = 1f;
    private float scaleY = 1f;
    private int lastValue;
    private boolean lastChinese;
    private String label;

    KeyguardCount(View owner, View row, TextView count, View divider) {
        this.owner = owner;
        this.row = row;
        this.count = count;
        this.divider = divider;
        number = new Part(count, 1f);
        separator = divider == null ? null : new Part(divider, 0.99f);
    }

    void show(int value, boolean dozing) {
        boolean chinese = "zh".equals(count.getResources().getConfiguration().getLocales().get(0).getLanguage());
        if (label == null || value != lastValue || chinese != lastChinese) {
            lastValue = value;
            lastChinese = chinese;
            label = chinese ? value + "个通知" : value + (value == 1 ? " notification" : " notifications");
        }
        // HyperOS can rebind the same TextView without changing the number of hidden rows.
        number.setText(count, label);
        number.show();
        if (dozing) {
            float size = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP,
                    AOD_TEXT_DP, count.getResources().getDisplayMetrics());
            if (count.getTextSize() != size) {
                if (count.getTextSize() != appliedSize) nativeSize = count.getTextSize();
                count.setTextSize(TypedValue.COMPLEX_UNIT_PX, size);
                appliedSize = size;
            }
        } else {
            restoreSize();
        }
        if (separator == null) return;
        separator.show();
        if (divider instanceof TextView text && TextUtils.getTrimmedLength(text.getText()) == 0) {
            separator.setText(text, "|");
        }
        if (divider.getScaleX() != 1f) {
            scaleX = divider.getScaleX();
            divider.setScaleX(1f);
        }
        if (divider.getScaleY() != 1f) {
            scaleY = divider.getScaleY();
            divider.setScaleY(1f);
        }
    }

    private void restoreSize() {
        if (Float.isNaN(appliedSize)) return;
        if (count.getTextSize() == appliedSize) count.setTextSize(TypedValue.COMPLEX_UNIT_PX, nativeSize);
        appliedSize = Float.NaN;
    }

    void restore() {
        restoreSize();
        number.restore();
        if (separator == null) return;
        separator.restore();
        if (scaleX != 1f && divider.getScaleX() == 1f) divider.setScaleX(scaleX);
        if (scaleY != 1f && divider.getScaleY() == 1f) divider.setScaleY(scaleY);
    }

    // Save each property immediately before changing it. A later native write becomes
    // the new baseline on the next frame, or survives unchanged if we release first.
    private static final class Part {
        private final View view;
        private final float shownAlpha;
        private int visibility = View.VISIBLE;
        private float alpha;
        private float transitionAlpha = 1f;
        private float translationX;
        private CharSequence nativeText;
        private String appliedText;

        Part(View view, float shownAlpha) {
            this.view = view;
            this.shownAlpha = shownAlpha;
            alpha = shownAlpha;
        }

        void setText(TextView text, String target) {
            CharSequence current = text.getText();
            if (TextUtils.equals(current, target)) {
                if (!target.equals(appliedText)) appliedText = null;
                return;
            }
            if (!TextUtils.equals(current, appliedText)) {
                nativeText = TextUtils.stringOrSpannedString(current);
            }
            text.setText(target);
            appliedText = target;
        }

        void show() {
            if (view.getVisibility() != View.VISIBLE) {
                visibility = view.getVisibility();
                view.setVisibility(View.VISIBLE);
            }
            if (view.getAlpha() != shownAlpha) {
                alpha = view.getAlpha();
                view.setAlpha(shownAlpha);
            }
            if (view.getTransitionAlpha() != 1f) {
                transitionAlpha = view.getTransitionAlpha();
                view.setTransitionAlpha(1f);
            }
            if (view.getTranslationX() != 0f) {
                translationX = view.getTranslationX();
                view.setTranslationX(0f);
            }
        }

        void restore() {
            if (appliedText != null && view instanceof TextView text
                    && TextUtils.equals(text.getText(), appliedText)) {
                text.setText(nativeText);
            }
            if (visibility != View.VISIBLE && view.getVisibility() == View.VISIBLE) {
                view.setVisibility(visibility);
            }
            if (alpha != shownAlpha && view.getAlpha() == shownAlpha) view.setAlpha(alpha);
            if (transitionAlpha != 1f && view.getTransitionAlpha() == 1f) {
                view.setTransitionAlpha(transitionAlpha);
            }
            if (translationX != 0f && view.getTranslationX() == 0f) view.setTranslationX(translationX);
        }
    }
}
