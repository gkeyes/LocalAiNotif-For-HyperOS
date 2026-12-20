package io.github.internetbugs.localainotif;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.TextView;

/** Positions the Reduce Interruptions label alongside the keyguard count or in the stack. */
final class ReduceLockPillView extends View implements ViewTreeObserver.OnPreDrawListener {
    static final float LABEL_TEXT_DP = 15f;
    private final View header;
    private final LockIslandPlacement islands = new LockIslandPlacement();
    private final RectF placement = islands.bounds;
    private final RectF mediaBounds = new RectF();
    private View dndSlotRow;
    private long dndMissAt;
    private float cachedOfficialGap = -1f;
    private long lastDiagAt;
    private ReduceLockPillView floatingLabel;
    private boolean islandSuspended;
    private boolean islandClickable;
    // Where the floating copy is actually drawn, eased toward each frame's target seat.
    private float shownX;
    private float shownY;
    private boolean hasShownPos;
    private final Path logoPath = new Path();
    private final Paint logoPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final String baseLabel;
    private final boolean chinese;
    private final float logoSize;
    private final float iconTextGap;
    private final float padTop;
    private final float padBottom;

    ReduceLockPillView(Context context, View header) {
        super(context);
        this.header = header;
        float density = context.getResources().getDisplayMetrics().density;
        String language = context.getResources().getConfiguration().getLocales().get(0).getLanguage();
        chinese = "zh".equals(language);
        baseLabel = chinese ? "减少干扰" : "Reduce Interruptions";

        logoSize = 20.5f * density;
        iconTextGap = 5.5f * density;
        padTop = 5f * density;
        padBottom = 8f * density;

        textPaint.setTypeface(Typeface.create(Typeface.DEFAULT, 500, false));
        // Official num_state_view sizes 15dp (not sp): match the row exactly, no font scale.
        textPaint.setTextSize(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, LABEL_TEXT_DP, context.getResources().getDisplayMetrics()));
        textPaint.setLetterSpacing(0.01f);
        textPaint.setColor(0xF2FFFFFF);
        textPaint.setShadowLayer(1.6f * density, 0f, 0.6f * density, 0x50000000);
        logoPaint.setColor(textPaint.getColor());
        // drawAppleIntelMono scales its 24-unit path to logoSize.
        float logoDp = 24f * density / logoSize;
        logoPaint.setShadowLayer(1.6f * logoDp, 0f, 0.6f * logoDp, 0x60000000);

        setClickable(false);
        setFocusable(false);
        // Keep the established description stable for accessibility and island hit-testing.
        setContentDescription(baseLabel);
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (header != null) getViewTreeObserver().addOnPreDrawListener(this);
    }

    @Override protected void onDetachedFromWindow() {
        if (header != null) getViewTreeObserver().removeOnPreDrawListener(this);
        removeFloatingLabel();
        clearPlacement();
        dndSlotRow = null;
        dndMissAt = 0L;
        cachedOfficialGap = -1f;
        super.onDetachedFromWindow();
    }

    /** Removes the clickable overlay before the root dispatches an island DOWN to its children. */
    static void setIslandTouchSuspended(View root, boolean suspended) {
        if (root instanceof ReduceLockPillView pill && pill.header == null) {
            pill.islandSuspended = suspended;
            pill.setVisibility(suspended ? INVISIBLE : VISIBLE);
            pill.setClickable(!suspended && pill.islandClickable);
        }
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                setIslandTouchSuspended(group.getChildAt(i), suspended);
            }
        }
    }

    private void clearPlacement() {
        islands.clearRowOffset();
        KeyguardZenRow zenRow = SystemUiReduceInterruptions.keyguardZenRow();
        if (zenRow != null) zenRow.releaseCount(this);
    }

    @Override public boolean onPreDraw() {
        if (!SystemUiReduceInterruptions.lockPillShowing()
                || SystemUiReduceInterruptions.lockIslandTouchActive()) {
            clearPlacement();
            detachFloatingLabel();
            // The stack can retain the injected header until its next list rebuild. An island
            // drag also suspends our label and forced count so neither competes with its stream.
            setSeatCollapsed(true);
            return true;
        }
        if (getWidth() == 0 || getHeight() == 0
                || !(header.getParent() instanceof ViewGroup stack)
                || !(stack.getParent() instanceof ViewGroup host)) {
            clearPlacement();
            removeFloatingLabel();
            return true;
        }

        View player = findMediaCard(stack);
        PrioritySectionFrame frame = SystemUiPrioritySection.frameFor(stack);
        if (!placeByCount(stack, host, player, frame)) {
            clearPlacement();
            placeInStack(stack, host, player, frame);
        }
        return true;
    }

    private void placeInStack(ViewGroup stack, ViewGroup host, View player, PrioritySectionFrame frame) {
        islands.map(this, host, 0f, 0f, getWidth(), getHeight());
        float originalY = placement.top;
        float x = placement.left;
        float y = originalY;
        float alpha = header.getAlpha() * stack.getAlpha();
        mapMedia(player, host);
        if (player != null) {
            x = mediaBounds.centerX() - getWidth() / 2f;
            y = mediaBounds.bottom + (cachedOfficialGap >= 0f ? cachedOfficialGap : dp(getContext(), 8));
            alpha = player.getAlpha() * stack.getAlpha();
        }

        if (frame != null && header.isShown()) {
            y = Math.min(y, abovePriorityCards(frame, stack, host, padBottom));
        }
        float safeY = avoidMediaAndIslands(host, x, x + getWidth(), y, padBottom);
        if (player == null && safeY >= originalY - 0.5f) {
            removeFloatingLabel();
            return;
        }
        // The stack clips content outside the injected header's bounds.
        if (safeY < y || y < originalY) hasShownPos = false;
        showFloatingLabel(host, x, safeY, alpha, 1f, 1f);
        if (player != null && diagDue()) {
            KeyguardRowTrace.tracePlacement("belowMedia", null, player, host, x, safeY, -1f,
                    floatingLabel, cachedOfficialGap);
        }
    }

    private void mapMedia(View player, ViewGroup host) {
        if (player == null) {
            mediaBounds.setEmpty();
            return;
        }
        islands.map(player, host, 0f, 0f, player.getWidth(), player.getHeight());
        mediaBounds.set(placement);
    }

    private float abovePriorityCards(PrioritySectionFrame frame, ViewGroup stack, ViewGroup host,
            float bottomPadding) {
        float top = frame.firstVisiblePriorityTop();
        if (!Float.isFinite(top)) return Float.POSITIVE_INFINITY;
        islands.map(stack, host, 0f, top, stack.getWidth(), top);
        return placement.top - dp(getContext(), 4) - getHeight() + bottomPadding;
    }

    private float avoidMediaAndIslands(ViewGroup host, float left, float right, float y,
            float bottomPadding) {
        float top = islands.safeTop(host, left, right, y, getHeight());
        // Lifting above a lower island can put the label inside the player. Once above
        // the player, only higher islands can still obstruct it.
        if (!mediaBounds.isEmpty() && top < mediaBounds.bottom
                && top + getHeight() - bottomPadding > mediaBounds.top) {
            float above = mediaBounds.top - dp(getContext(), 4) - getHeight() + bottomPadding;
            top = islands.safeTop(host, left, right, above, getHeight());
        }
        return top;
    }

    private boolean overlapsPriorityCard(PrioritySectionFrame frame, ViewGroup stack, ViewGroup host,
            float left, float right, float y) {
        if (frame == null) return false;
        float margin = dp(getContext(), 4);
        islands.map(host, stack, left, y - margin, right, y + getHeight() + margin);
        return frame.overlapsVisiblePriorityRow(placement.top, placement.bottom);
    }

    private boolean placeByCount(ViewGroup stack, ViewGroup stackHost, View player,
            PrioritySectionFrame frame) {
        KeyguardZenRow zenRow = SystemUiReduceInterruptions.keyguardZenRow();
        View captured = zenRow == null ? null : zenRow.getRow();
        boolean zenRowCaptured = usableRow(captured)
                && captured.getWindowToken() != null
                && captured.getWindowToken().equals(stackHost.getWindowToken());
        if (!zenRowCaptured && zenRow != null) zenRow.releaseCount(this);
        View row = zenRowCaptured ? captured : findFallbackRow();
        if (row == null || !(row.getParent() instanceof ViewGroup host)) return false;

        // HyperOS scales the count's parent independently of the stack in full-screen AOD.
        mapMedia(player, host);
        islands.mapNativeRow(row, host);
        float y = placement.centerY() - getHeight() / 2f;
        float rowTop = placement.top;
        float rowLeft = placement.left;
        float rowRight = placement.right;
        if (!mediaBounds.isEmpty() && y + getHeight() - padBottom > mediaBounds.top
                && y + padTop < mediaBounds.bottom) return false;
        // A native row can sit below the notifications. Only leave it if a card covers it.
        if (overlapsPriorityCard(frame, stack, host, rowLeft, rowRight, y)) return false;

        View[] trio = KeyguardZenRow.findTrio(row);
        View zen = trio[0];
        View divider = trio[1];
        View count = trio[2];
        if (zenRowCaptured) zenRow.updateCount(this, row, trio);
        boolean countVisible = count != null && count.isShown() && count.getWidth() > 0
                && count.getAlpha() > 0f && count.getTransitionAlpha() > 0f
                && (!(count instanceof TextView text) || text.length() > 0);
        boolean withCount = zenRowCaptured && zenRow.isCollapseHookInstalled() && countVisible;
        // Keep HyperOS's native divider and count, including in full-screen AOD. This label
        // only supplies the Reduce Interruptions name and never draws a second count.
        float x = (rowLeft + rowRight - getWidth()) / 2f;
        float shift = 0f;
        float gap = -1f;
        String seat = "slotCentre";
        if (withCount) {
            boolean hasDivider = divider != null && divider.isShown() && divider.getWidth() > 0;
            // The stock divider already includes 10dp of padding on each side.
            gap = hasDivider ? 0f : countGap(zen, count);
            shift = (getWidth() + gap) / 2f;
            if (hasDivider) shift += 0.9f * getResources().getDisplayMetrics().density;
            View anchor = hasDivider ? divider : count;
            x = rowLeft + shift + anchor.getLeft() - getWidth() - gap;
            seat = "zenSeat";
        } else if (count == null && row instanceof ViewGroup group) {
            float contentLeft = firstVisibleContentLeft(group);
            if (contentLeft >= 0f) {
                x = rowLeft + contentLeft - getWidth() - dp(getContext(), 8);
                seat = "contentLeft";
            }
        }
        x = Math.max(x, dp(getContext(), 12));
        float groupRight = withCount ? Math.max(x + getWidth(), rowRight + shift) : x + getWidth();
        if (cachedOfficialGap < 0f && zenRowCaptured && row.getWidth() > 0
                && player != null && rowTop >= mediaBounds.bottom) {
            // Save the gap in stack host coordinates for frames without a count row.
            islands.map(host, stackHost, rowLeft, mediaBounds.bottom, rowRight, rowTop);
            cachedOfficialGap = placement.height();
        }

        float bottomPadding = withCount ? 0f : padBottom;
        float safeY = avoidMediaAndIslands(host, x, groupRight, y, bottomPadding);
        if (safeY < y && overlapsPriorityCard(frame, stack, host, x, groupRight, safeY)) {
            float above = abovePriorityCards(frame, stack, host, bottomPadding);
            safeY = avoidMediaAndIslands(host, x, groupRight, Math.min(safeY, above), bottomPadding);
        }
        if (safeY < y) hasShownPos = false;
        islands.map(host, stackHost, x, safeY, x + getWidth(), safeY + getHeight());
        float scaleX = placement.width() / getWidth();
        float scaleY = placement.height() / getHeight();
        showFloatingLabel(stackHost, placement.left, placement.top,
                header.getAlpha() * stack.getAlpha() * row.getTransitionAlpha(), scaleX, scaleY);
        islands.offsetRow(row, shift, withCount ? safeY - y : 0f);
        if (diagDue()) {
            KeyguardRowTrace.tracePlacement(seat, row, player, host, x, safeY, gap,
                    floatingLabel, cachedOfficialGap);
        }
        return true;
    }

    private float countGap(View zen, View count) {
        if (zen != null && zen.isShown() && count.getLeft() > zen.getRight()) {
            return count.getLeft() - zen.getRight();
        }
        return dp(getContext(), 20);
    }

    /** 2s throttle shared by both placement diagnostic sites. */
    private boolean diagDue() {
        if (!KeyguardRowTrace.ENABLED) return false;
        long now = SystemClock.uptimeMillis();
        if (now - lastDiagAt < 2000L) return false;
        lastDiagAt = now;
        return true;
    }

    private static View findMediaCard(ViewGroup stack) {
        if (stack.getAlpha() <= 0f) return null;
        for (int i = 0; i < stack.getChildCount(); i++) {
            View child = stack.getChildAt(i);
            if (child.getClass().getName().endsWith(".MiuiMediaHeaderView")
                    && child.isShown() && child.getAlpha() > 0f && child.getTransitionAlpha() > 0f
                    && child.getWidth() > 0 && child.getHeight() > 0) return child;
        }
        return null;
    }

    private static boolean usableRow(View row) {
        // HyperOS centres the empty row between the shortcuts. Anchoring directly below
        // a large clock or player can put the label inside the fingerprint touch window.
        return row != null && row.isShown() && row.getHeight() > 0
                && (row.getWidth() > 0 || row.getLeft() > 0);
    }

    private View findFallbackRow() {
        View root = getRootView();
        if (usableRow(dndSlotRow) && dndSlotRow.getRootView() == root) return dndSlotRow;
        // Throttle full-tree searches on ROMs without a matching count row.
        long now = SystemClock.uptimeMillis();
        if (dndMissAt != 0L && now - dndMissAt < 500L) return null;
        dndSlotRow = findDndSlot(root);
        dndMissAt = dndSlotRow == null ? now : 0L;
        return dndSlotRow;
    }

    private static View findDndSlot(View view) {
        if (view.getClass().getName().contains("NotificationNumState")) {
            return usableRow(view) ? view : null;
        }
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = findDndSlot(group.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    /** Left edge, relative to {@code row}, of the leftmost visible laid-out descendant.
     *  Read-only geometry walk; -1 when the row shows no content at all. */
    private static float firstVisibleContentLeft(ViewGroup row) {
        return firstVisibleContentLeft(row, 0f);
    }

    private static float firstVisibleContentLeft(ViewGroup parent, float parentLeftInRow) {
        float best = Float.POSITIVE_INFINITY;
        for (int i = 0; i < parent.getChildCount(); i++) {
            View child = parent.getChildAt(i);
            // isShown() skips GONE/INVISIBLE chains; a zero-width node anchors nothing.
            if (!child.isShown() || child.getWidth() <= 0) continue;
            float childLeft = parentLeftInRow + child.getLeft() - parent.getScrollX();
            best = Math.min(best, childLeft);
            if (child instanceof ViewGroup group) {
                float inner = firstVisibleContentLeft(group, childLeft);
                if (inner >= 0f) best = Math.min(best, inner);
            }
        }
        return Float.isInfinite(best) ? -1f : best;
    }

    private void showFloatingLabel(ViewGroup host, float x, float y, float alpha,
            float scaleX, float scaleY) {
        if (floatingLabel == null || floatingLabel.getParent() != host) {
            detachFloatingLabel();
            floatingLabel = new ReduceLockPillView(getContext(), null);
            floatingLabel.setPivotX(0f);
            floatingLabel.setPivotY(0f);
            floatingLabel.setOnClickListener(v -> performClick());
            host.addView(floatingLabel, new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        // Never interpolate through a card when moving between the two sides of it.
        if (!hasShownPos || !ValueAnimator.areAnimatorsEnabled() || Math.abs(y - shownY) >= getHeight()
                || scaleX != 1f || scaleY != 1f
                || floatingLabel.getScaleX() != scaleX || floatingLabel.getScaleY() != scaleY) {
            shownX = x;
            shownY = y;
            hasShownPos = true;
        } else {
            // The official row swaps seats in a single frame when its loading state ends
            // (centred blank slot -> settled zen seat), so the pill eases instead of jumping:
            // 0.30/frame settles in 4-6 frames, close to HYPER_EASE's launch speed.
            shownX += (x - shownX) * 0.30f;
            shownY += (y - shownY) * 0.30f;
            if (Math.abs(x - shownX) < 0.5f && Math.abs(y - shownY) < 0.5f) {
                shownX = x;
                shownY = y;
            } else {
                // Pre-draw only re-runs on a traversal; keep the ease alive until it settles.
                floatingLabel.postInvalidateOnAnimation();
            }
        }
        floatingLabel.setX(shownX);
        floatingLabel.setY(shownY);
        floatingLabel.setScaleX(scaleX);
        floatingLabel.setScaleY(scaleY);
        floatingLabel.setAlpha(alpha);
        floatingLabel.islandClickable = isClickable();
        floatingLabel.setClickable(floatingLabel.islandClickable && !floatingLabel.islandSuspended);
        setSeatCollapsed(true);
    }

    /**
     * Hides the injected seat row entirely while the label floats: the official keyguard has
     * no blank band between clock and media card, and INVISIBLE alone keeps the ~40dp seat
     * height. Only the seat instance (header != null) owns that row; floating copies are
     * added straight to the host and never collapse it.
     */
    private void setSeatCollapsed(boolean collapsed) {
        if (getVisibility() != (collapsed ? INVISIBLE : VISIBLE)) {
            setVisibility(collapsed ? INVISIBLE : VISIBLE);
        }
        if (header != null && getParent() instanceof ViewGroup seatRow
                && seatRow.getVisibility() != (collapsed ? GONE : VISIBLE)) {
            seatRow.setVisibility(collapsed ? GONE : VISIBLE);
        }
    }

    private void removeFloatingLabel() {
        detachFloatingLabel();
        setSeatCollapsed(false);
    }

    private void detachFloatingLabel() {
        if (floatingLabel != null && floatingLabel.getParent() instanceof ViewGroup parent) {
            parent.removeView(floatingLabel);
        }
        floatingLabel = null;
        hasShownPos = false;
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        Paint.FontMetrics fm = textPaint.getFontMetrics();
        float textH = fm.descent - fm.ascent;
        float width = logoSize + iconTextGap + textPaint.measureText(baseLabel);
        float height = getPaddingTop() + padTop + Math.max(logoSize, textH)
                + padBottom + getPaddingBottom();
        setMeasuredDimension(
                resolveSize(Math.round(width) + getPaddingLeft() + getPaddingRight(), widthMeasureSpec),
                resolveSize(Math.round(height), heightMeasureSpec));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        Paint.FontMetrics fm = textPaint.getFontMetrics();
        float contentTop = getPaddingTop() + padTop;
        float contentBottom = getHeight() - getPaddingBottom() - padBottom;
        float centerY = (contentTop + contentBottom) * 0.5f;

        float logoLeft = getPaddingLeft();
        float logoTop = centerY - logoSize * 0.5f;
        ReduceInterruptions.drawAppleIntelMono(canvas, logoLeft, logoTop, logoSize,
                logoPaint, 1.78f, logoPath);

        float textX = logoLeft + logoSize + iconTextGap;
        float baseline = centerY - (fm.ascent + fm.descent) * 0.5f;
        canvas.drawText(baseLabel, textX, baseline, textPaint);
    }

    private static int dp(Context context, int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }
}
