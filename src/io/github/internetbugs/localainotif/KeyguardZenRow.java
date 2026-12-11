package io.github.internetbugs.localainotif;

import android.os.SystemClock;
import android.text.Layout;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.Locale;
import java.util.Set;
import java.util.WeakHashMap;

import io.github.libxposed.api.XposedInterface.Invoker;

/** Controls only the DND part of HyperOS's keyguard notification-count row. */
final class KeyguardZenRow {
    private static final String TRACE_TAG = "LocalAiNotif";
    static final boolean TRACE_LAYOUT = Log.isLoggable("LocalAiNotifZen", Log.DEBUG);
    private static final int TRACE_M = 0;
    private static final int TRACE_L = 1;
    private static final int TRACE_A = 2;
    private static final int TRACE_E = 3;

    private final Invoker<?, Method> render;
    private final Set<Object> nativeZenRows = Collections.newSetFromMap(new WeakHashMap<>());
    /** Rows carrying the divider-shift detach reset (weak, so recycled rows drop out). */
    private final Set<View> shiftRows = Collections.newSetFromMap(new WeakHashMap<>());
    /** A recycled row must not inherit our divider shift: zero it the moment the row detaches. */
    private final View.OnAttachStateChangeListener dividerDetachReset =
            new View.OnAttachStateChangeListener() {
                @Override
                public void onViewAttachedToWindow(View view) {
                    // Nothing to do: the next suppressed measure re-zeroes it.
                }

                @Override
                public void onViewDetachedFromWindow(View view) {
                    view.removeOnAttachStateChangeListener(this);
                    shiftRows.remove(view);
                    resetDividerShift(view);
                }
            };
    private volatile WeakReference<View> rowRef;
    private View stockRow;
    private final LockIslandPlacement stockPlacement = new LockIslandPlacement();
    private final ViewTreeObserver.OnPreDrawListener stockPreDraw = this::placeStockRow;
    private final View.OnAttachStateChangeListener stockAttach = new View.OnAttachStateChangeListener() {
        @Override public void onViewAttachedToWindow(View view) {
            view.getViewTreeObserver().addOnPreDrawListener(stockPreDraw);
        }
        @Override public void onViewDetachedFromWindow(View view) {
            view.getViewTreeObserver().removeOnPreDrawListener(stockPreDraw);
            stockPlacement.clearLift();
            view.removeOnAttachStateChangeListener(this);
            stockRow = null;
        }
    };
    private Method shrinkMethod;
    private boolean shrinkProbed;
    private static volatile boolean collapseInstalled;
    private static int[] cachedTrioIds;
    private boolean reduceActive;
    /** [ZenTrace] per-kind 100ms throttle clocks, plus the last printed state signature. */
    private final long[] traceAt = new long[4];
    private final String[] traceSig = {"", "", "", ""};
    /** Trace-only row handle so M/L/A/E lines correlate even without the collector $view field. */
    private WeakReference<View> traceRowRef;

    KeyguardZenRow(ModuleMain module, ClassLoader loader) throws Exception {
        // This optimized collector is shared by several flows. Branch zero is isZenModeEnabled.
        Class<?> collector = loader.loadClass("com.miui.systemui.notification.view.viewbinder."
                + "NotificationNumStateViewBinder$bind$1$1$1$1");
        Field branch = collector.getDeclaredField("$r8$classId");
        branch.setAccessible(true);
        Method emit = collector.getDeclaredMethod("emit", Object.class,
                loader.loadClass("kotlin.coroutines.Continuation"));
        render = module.getInvoker(emit).setType(Invoker.Type.ORIGIN);
        Field captured = null;
        try {
            // HyperCeiler-style side channel: the collector keeps the live row in $view.
            captured = collector.getDeclaredField("$view");
            captured.setAccessible(true);
        } catch (ReflectiveOperationException absent) {
            captured = null; // Placement then keeps using the module's own tree scan.
        }
        final Field viewField = captured;
        module.hook(emit).intercept(chain -> {
            Object row = chain.getThisObject();
            if (viewField != null) {
                try {
                    if (viewField.get(row) instanceof View view) rowRef = new WeakReference<>(view);
                } catch (ReflectiveOperationException | RuntimeException stale) {
                    // Ignore: the captured field simply failed this frame.
                }
            }
            // [ZenTrace] read-only record of every collector emission (DND and mute branches).
            if (TRACE_LAYOUT && !reduceActive) traceEmit(branch.getInt(row), chain.getArg(0));
            if (branch.getInt(row) == 0 && chain.getArg(0) instanceof Boolean enabled) {
                if (enabled) {
                    nativeZenRows.add(row);
                    if (reduceActive) return chain.proceed(new Object[]{false, chain.getArg(1)});
                } else {
                    nativeZenRows.remove(row);
                }
            }
            return chain.proceed();
        });
        try {
            // Community-standard measure-time fix: the row hand-measures its three children and
            // keeps the slot of suppressed (GONE) ones, so collapse the suppressed zen slot
            // after the origin.
            Class<?> rowClass = loader.loadClass("com.miui.systemui.notification.view"
                    + ".NotificationNumStateView");
            Method onMeasure = rowClass.getDeclaredMethod("onMeasure", int.class, int.class);
            module.hook(onMeasure).intercept(chain -> {
                Object result = chain.proceed();
                if (chain.getThisObject() instanceof View measured) {
                    watchStockRow(measured);
                    if (reduceActive) {
                        closeSuppressedSlots(measured);
                    } else if (TRACE_LAYOUT) {
                        // [ZenTrace] read-only trajectory sample taken after the official measure.
                        traceMeasure(measured, chain.getArg(0), chain.getArg(1));
                    }
                }
                return result;
            });
            // Tells the priority section its trio anchor may replace the suppressed zen seat.
            collapseInstalled = true;
            try {
                installTraceHooks(module, loader, rowClass);
            } catch (Throwable traceFailure) {
                // Diagnostic only: a failed tracer must never take the reduce hooks down with it.
                DiagnosticLog.w(TRACE_TAG, "[ZenTrace] trace hooks skipped", traceFailure);
            }
        } catch (ReflectiveOperationException | RuntimeException absent) {
            // No such row class on this ROM; the label keeps its slot-centre fallback.
            DiagnosticLog.w(TRACE_TAG, "[ZenTrace] NotificationNumStateView unavailable; "
                    + "measure/layout trace skipped", absent);
        }
    }

    void setReduceActive(boolean active) {
        if (active == reduceActive) return;
        reduceActive = active;
        if (active) stockPlacement.clearLift();
        // Reduce off returns the official separator to its own seat.
        if (!active) resetDividerShift(capturedRow());
        for (Object row : nativeZenRows) {
            try {
                // Branch zero updates the view, posts its native animation and returns Unit synchronously.
                render.invoke(row, !active, null);
            } catch (Throwable error) {
                DiagnosticLog.w("LocalAiNotif", "Could not refresh keyguard DND row", error);
            }
        }
    }

    private void watchStockRow(View row) {
        if (stockRow == row || !HyperMusicCoverDate.isModuleLoaded()) return;
        if (stockRow != null) {
            stockRow.getViewTreeObserver().removeOnPreDrawListener(stockPreDraw);
            stockRow.removeOnAttachStateChangeListener(stockAttach);
            stockPlacement.clearLift();
        }
        stockRow = row;
        row.addOnAttachStateChangeListener(stockAttach);
        if (row.isAttachedToWindow()) stockAttach.onViewAttachedToWindow(row);
    }

    private boolean placeStockRow() {
        View row = stockRow;
        if (reduceActive || !(row instanceof ViewGroup group) || !group.isShown()
                || group.getAlpha() <= 0f || group.getTransitionAlpha() <= 0f
                || !(group.getParent() instanceof ViewGroup host)) {
            stockPlacement.clearLift();
            return true;
        }
        // HyperMusicCover can intentionally hide each child with transitionAlpha. Preserve that.
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if (child.getVisibility() != View.VISIBLE || child.getWidth() == 0
                    || child.getAlpha() <= 0f || child.getTransitionAlpha() <= 0f) continue;
            stockPlacement.mapNativeRow(row, host);
            float y = stockPlacement.bounds.top;
            float safeY = stockPlacement.safeTop(host, stockPlacement.bounds.left,
                    stockPlacement.bounds.right, y, stockPlacement.bounds.height());
            stockPlacement.lift(row, host, safeY - y);
            return true;
        }
        stockPlacement.clearLift();
        return true;
    }

    /** The live row instance captured from the collector, null when detached or never seen. */
    View getRow() {
        WeakReference<View> ref = rowRef;
        View row = ref == null ? null : ref.get();
        return row != null && row.isAttachedToWindow() ? row : null;
    }

    /** The captured live row, null when it was never seen or already collected. */
    private View capturedRow() {
        WeakReference<View> ref = rowRef;
        return ref == null ? null : ref.get();
    }

    /** The divider (trio[1]) of the captured row; null when the row is gone, so never block. */
    private View dividerRef() {
        View row = capturedRow();
        return row == null ? null : findTrio(row)[1];
    }

    /** Zeroes the user-approved divider shift so the official separator seat returns. */
    private static void resetDividerShift(View row) {
        if (row == null) return;
        View divider = findTrio(row)[1];
        if (divider != null && divider.getTranslationX() != 0f) divider.setTranslationX(0f);
    }

    /** True once the NotificationNumStateView.onMeasure slot-collapse hook is registered. */
    static boolean isCollapseHookInstalled() {
        return collapseInstalled;
    }

    /**
     * Collapses ONLY the suppressed zen slot (trio[0]) to zero width and shrinks the row so
     * the count closes the DND gap. The divider is never collapsed: its official measure is
     * what keeps the "减少干扰 ｜ N个通知" separator and its 10dp spacing intact. The count
     * view is NEVER collapsed either: when hidden its text is empty anyway, and during its
     * fade-in animation isShown() reads false while the laid-out width stays live - collapsing
     * that transient state bakes a zero width the origin will not re-measure ("flashes then
     * vanishes"). The device log (09:21) proves official suppression parks zen in INVISIBLE,
     * never GONE; when reduce turns off zen flips VISIBLE, the row requests layout and the
     * next origin onMeasure restores the width naturally - nothing stays baked.
     * The only writes in this hook are the four user-approved restores of the official divider
     * (visibility, glyph, alpha/scale and the stale-translation reset on trio[1]) plus the
     * user-approved count translationX reset on trio[2]; zen stays write-free.
     */
    private void closeSuppressedSlots(View row) {
        // A fading or GONE row would get width~0 baked into its measurement and the origin
        // skips relayouts while its specs stay unchanged, stranding the count at zero width.
        if (!row.isShown()) return;
        View[] trio = findTrio(row);
        View zen = trio[0];
        View divider = trio[1];
        View count = trio[2];
        // Official suppression parks zen in INVISIBLE (device log 09:21). A VISIBLE zen means
        // the official DND state owns the row, so this hook must not write anything.
        if (zen == null || zen.getVisibility() == View.VISIBLE) return;
        int removed = 0;
        if (zen.getMeasuredWidth() > 0) {
            try {
                int width = zen.getMeasuredWidth();
                zen.measure(View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(zen.getMeasuredHeight(),
                                View.MeasureSpec.EXACTLY));
                removed = width;
            } catch (RuntimeException error) {
                // One hostile child must never crash systemui from inside a hook.
                DiagnosticLog.w("LocalAiNotif", "Failed to collapse suppressed slot", error);
            }
        }
        // User-approved exception to the zero-write rule: rather than faking a separator, put
        // the official divider itself back VISIBLE after the system parked it with zen. Guarded
        // by the suppressed-zen check above and by the visibility test, so a settled divider
        // costs no extra call. Reduce off never reaches this method, so the system owns the
        // divider again.
        if (divider != null && divider.getVisibility() != View.VISIBLE) {
            divider.setVisibility(View.VISIBLE);
        }
        // Second user-approved divider restore: the system also blanks the glyph while zen is
        // suppressed (device log 09:41: w=69, text empty, official dividing_line = "|"), which
        // leaves an empty 69px strip. Own guard, not the visibility one, so a later re-blank is
        // refilled on the next measure; when "|" is already there this costs one read. Official
        // glyph, width and padding are inherited untouched; reduce off never reaches this method.
        if (divider instanceof TextView text && text.getText().toString().trim().isEmpty()) {
            text.setText("|");
        }
        // Third user-approved divider restore: the system parks the separator at alpha 0 /
        // scale 0.85 (official hidden state per the MiuiSystemUI report), so VISIBLE alone still
        // draws nothing. Official show target is alpha 0.99 / scale 1.0; wave 18 blocks the hide
        // path, so aligning the show values is enough. Same suppressed-zen guard; each write is
        // skipped once the value matches.
        if (divider != null) {
            if (divider.getAlpha() != 0.99f) divider.setAlpha(0.99f);
            if (divider.getScaleX() != 1f) divider.setScaleX(1f);
            if (divider.getScaleY() != 1f) divider.setScaleY(1f);
            // Wave-19 offset retracted: the "+5.33dp divider shift" came from a 74/11 px reading
            // polluted by water-surface glare. Truth source = zoomed 10:28 official sample:
            // the bar reads balanced because the divider itself carries 10dp (30px) padding per
            // side, so the official seat needs no shift - this write only clears a stale value.
            if (divider.getTranslationX() != 0f) divider.setTranslationX(0f);
            if (shiftRows.add(row)) row.addOnAttachStateChangeListener(dividerDetachReset);
        }
        // User-approved count write (translationX only): the official count-only branch parks
        // count.tx at -count.getLeft()/2 (-34.5px once zen is collapsed to 0), which centres the
        // count alone. The group centre is our row slide's job, so cancel that leftover every
        // measure instead of letting it shift the composite left.
        if (count != null && count.getTranslationX() != 0f) count.setTranslationX(0f);
        if (removed <= 0) return;
        try {
            if (!shrinkProbed) {
                // Resolved once; a null outcome stays cached (fail-closed probe).
                shrinkProbed = true;
                shrinkMethod = ModuleMain.findMethod(row.getClass(), "setMeasuredDimension",
                        int.class, int.class);
            }
            Method shrink = shrinkMethod;
            if (shrink == null) return;
            shrink.invoke(row, Math.max(0, row.getMeasuredWidth() - removed),
                    row.getMeasuredHeight());
        } catch (ReflectiveOperationException | RuntimeException error) {
            DiagnosticLog.w("LocalAiNotif", "Could not shrink keyguard DND row slots", error);
        }
    }

    // -------------------------------------------------------------------------------------
    // [ZenTrace] instrument for the OFFICIAL DND/mute row trajectory.
    // The measure/layout hooks only read and log. The animate hook is the one write path:
    // while reduce is active it rewrites the official divider call to show=true (BLOCKED
    // line) so the official hide animation cannot overwrite our measure restore.
    // Nothing else is printed while reduce is active, so our pill's row is never mixed in.
    // -------------------------------------------------------------------------------------

    /** Registers the layout + animate trace hooks; a missing class/method is skipped. */
    private void installTraceHooks(ModuleMain module, ClassLoader loader, Class<?> rowClass) {
        try {
            Method onLayout = ModuleMain.findMethod(rowClass, "onLayout",
                    boolean.class, int.class, int.class, int.class, int.class);
            if (onLayout == null) {
                DiagnosticLog.w(TRACE_TAG, "[ZenTrace] NotificationNumStateView.onLayout "
                        + "missing; layout trace skipped");
            } else if (TRACE_LAYOUT) {
                module.hook(onLayout).intercept(chain -> {
                    Object result = chain.proceed();
                    if (!reduceActive && chain.getThisObject() instanceof View row) {
                        traceLayout(row, chain.getArg(0), chain.getArg(1), chain.getArg(2),
                                chain.getArg(3), chain.getArg(4));
                    }
                    return result;
                });
            }
        } catch (RuntimeException error) {
            DiagnosticLog.w(TRACE_TAG, "[ZenTrace] layout trace skipped", error);
        }
        try {
            Method animate = resolveAnimate(loader, rowClass);
            if (animate == null) {
                DiagnosticLog.w(TRACE_TAG, "[ZenTrace] NumStateViewAnimateExt"
                        + ".animateUpdateViewVisibility not found; animate trace skipped");
            } else {
                module.hook(animate).intercept(chain -> {
                    Object target = chain.getArg(0);
                    // Shape verified by [ZenTrace] kind=A on device:
                    // (View, ?, float, float, float, show, animate) -> show sits at index 5.
                    Object show = chain.getArg(5);
                    if (reduceActive && Boolean.FALSE.equals(show) && target == dividerRef()) {
                        // The official completion callback hides every !show view (INVISIBLE,
                        // alpha 0, scale 0.85) AFTER our measure restore, which is what erased
                        // the separator. Forcing show=true keeps the official divider drawn.
                        if (TRACE_LAYOUT) {
                            Log.i(TRACE_TAG, "[ZenTrace] BLOCKED show=false on divider"
                                    + " (forced shown) rowKey=" + traceRowKey());
                        }
                        return chain.proceed(new Object[]{target, chain.getArg(1),
                                chain.getArg(2), chain.getArg(3), chain.getArg(4),
                                Boolean.TRUE, chain.getArg(6)});
                    }
                    Object result = chain.proceed();
                    if (TRACE_LAYOUT && !reduceActive) {
                        traceAnimate(target, chain.getArg(1), chain.getArg(2),
                                chain.getArg(3), chain.getArg(4), show,
                                chain.getArg(6));
                    }
                    return result;
                });
            }
        } catch (RuntimeException error) {
            DiagnosticLog.w(TRACE_TAG, "[ZenTrace] animate trace skipped", error);
        }
    }

    /**
     * Loose resolve of animateUpdateViewVisibility(View, ?, float, float, float, boolean,
     * boolean) - the community-proven 7-arg shape. The reverse-engineering report fixes the
     * real owner at com.miui.systemui.notification.ext.NumStateViewAnimateExt, tried first;
     * the older guessed packages stay as harmless fallbacks, then the row's nested classes.
     */
    private static Method resolveAnimate(ClassLoader loader, Class<?> rowClass) {
        String[] candidates = {
                "com.miui.systemui.notification.ext.NumStateViewAnimateExt",
                "com.miui.systemui.notification.ext.NumStateViewAnimateExtKt",
                "com.miui.systemui.notification.view.NumStateViewAnimateExt",
                "com.miui.systemui.notification.view.NumStateViewAnimateExtKt",
                "com.miui.systemui.notification.view.viewbinder.NumStateViewAnimateExt",
                "com.miui.systemui.notification.view.viewbinder.NumStateViewAnimateExtKt"
        };
        for (String name : candidates) {
            try {
                Method animate = findAnimateShape(loader.loadClass(name));
                if (animate != null) return animate;
            } catch (Throwable absent) {
                // Candidate class simply does not exist on this build.
            }
        }
        try {
            for (Class<?> nested : rowClass.getDeclaredClasses()) {
                Method animate = findAnimateShape(nested);
                if (animate != null) return animate;
            }
        } catch (Throwable ignored) {
            // Nested enumeration is best-effort only.
        }
        return findAnimateShape(rowClass);
    }

    /** Matches by parameter count + the community shape, never by exact class identity. */
    private static Method findAnimateShape(Class<?> cls) {
        Class<?> current = cls;
        while (current != null) {
            for (Method candidate : current.getDeclaredMethods()) {
                if (!"animateUpdateViewVisibility".equals(candidate.getName())) continue;
                Class<?>[] types = candidate.getParameterTypes();
                if (types.length != 7) continue;
                if (!types[0].isAssignableFrom(View.class)) continue;
                if (types[2] != float.class || types[3] != float.class
                        || types[4] != float.class) continue;
                if (types[5] != boolean.class || types[6] != boolean.class) continue;
                try {
                    candidate.setAccessible(true);
                } catch (RuntimeException ignored) {
                    // The hook still resolves the method below.
                }
                return candidate;
            }
            current = current.getSuperclass();
        }
        return null;
    }

    /** kind=E: collector emission; branch 0 is the zen boolean, other branches keep classId. */
    private void traceEmit(int classId, Object arg0) {
        if (reduceActive) return;
        try {
            long now = SystemClock.uptimeMillis();
            String payload = classId == 0
                    ? "rowKey=" + traceRowKey() + " classId=0 zenEnabled=" + traceArg(arg0)
                    : "rowKey=" + traceRowKey() + " classId=" + classId + " arg0="
                            + traceArg(arg0);
            if (!traceDue(TRACE_E, now, payload)) return;
            Log.i(TRACE_TAG, "[ZenTrace] t=" + now + " kind=E " + payload);
        } catch (RuntimeException ignored) {
            // A tracer must never break the official collector path.
        }
    }

    /** kind=M: post-measure row + trio widths; specs are the raw onMeasure arguments. */
    private void traceMeasure(View row, Object widthSpec, Object heightSpec) {
        if (reduceActive) return;
        try {
            long now = SystemClock.uptimeMillis();
            setTraceRow(row);
            View[] trio = findTrio(row);
            String payload = "rowKey=" + System.identityHashCode(row)
                    + " wSpec=" + traceInt(widthSpec) + " hSpec=" + traceInt(heightSpec)
                    + " rowWxH=" + row.getMeasuredWidth() + "x" + row.getMeasuredHeight()
                    + " zenW=" + measuredWidth(trio[0])
                    + " divW=" + measuredWidth(trio[1])
                    + " cntW=" + measuredWidth(trio[2]);
            if (!traceDue(TRACE_M, now, payload)) return;
            Log.i(TRACE_TAG, "[ZenTrace] t=" + now + " kind=M " + payload);
        } catch (RuntimeException ignored) {
            // A tracer must never break the official measure path.
        }
    }

    /**
     * kind=L: full post-layout state. zenText / zenIconDesc are the two fields that tell the
     * official DND label ("勿扰") apart from the mute label sharing this same row.
     */
    private void traceLayout(View row, Object changed, Object left, Object top, Object right,
            Object bottom) {
        if (reduceActive) return;
        try {
            long now = SystemClock.uptimeMillis();
            setTraceRow(row);
            View[] trio = findTrio(row);
            View zenText = findZenPart(row, trio[0], false);
            if (zenText == null && trio[0] instanceof TextView zenLabel) zenText = zenLabel;
            View zenIcon = findZenPart(row, trio[0], true);
            String payload = "rowKey=" + System.identityHashCode(row)
                    + " changed=" + changed
                    + " ltrb=" + traceInt(left) + "," + traceInt(top) + ","
                    + traceInt(right) + "," + traceInt(bottom)
                    + " rowWxH=" + row.getWidth() + "x" + row.getHeight()
                    + " transA=" + f2(row.getTransitionAlpha()) + " alpha=" + f2(row.getAlpha())
                    + " zenText=" + (zenText instanceof TextView text
                            ? oneLine(text.getText()) : "?")
                    + " zenIconDesc="
                    + (zenIcon == null ? "?" : oneLine(zenIcon.getContentDescription()))
                    + " zen=[" + childState(trio[0]) + "]"
                    + " div=[" + childState(trio[1]) + "]"
                    + " cnt=[" + childState(trio[2]) + "]";
            if (!traceDue(TRACE_L, now, payload)) return;
            Log.i(TRACE_TAG, "[ZenTrace] t=" + now + " kind=L " + payload);
        } catch (RuntimeException ignored) {
            // A tracer must never break the official layout path.
        }
    }

    /** kind=A: animateUpdateViewVisibility target + all float/boolean arguments. */
    private void traceAnimate(Object target, Object arg1, Object f0, Object f1, Object f2,
            Object show, Object animate) {
        if (reduceActive) return;
        try {
            long now = SystemClock.uptimeMillis();
            View view = target instanceof View v ? v : null;
            String payload = "rowKey=" + traceRowKey()
                    + " view=" + (view == null ? "?" : view.getClass().getSimpleName())
                    + " viewKey=" + (view == null ? 0 : System.identityHashCode(view))
                    + " arg1=" + traceArg(arg1)
                    + " f=" + f3(asFloat(f0)) + "," + f3(asFloat(f1)) + ","
                    + f3(asFloat(f2)) + " show=" + show + " animate=" + animate;
            if (!traceDue(TRACE_A, now, payload)) return;
            Log.i(TRACE_TAG, "[ZenTrace] t=" + now + " kind=A " + payload);
        } catch (RuntimeException ignored) {
            // A tracer must never break the hooked animation.
        }
    }

    /** State changes always print; otherwise each kind is capped at one line per 100ms. */
    private boolean traceDue(int kind, long now, String signature) {
        boolean changed = !signature.equals(traceSig[kind]);
        if (!changed && now - traceAt[kind] < 100L) return false;
        traceSig[kind] = signature;
        traceAt[kind] = now;
        return true;
    }

    private int traceRowKey() {
        WeakReference<View> ref = rowRef;
        View row = ref == null ? null : ref.get();
        if (row == null) {
            ref = traceRowRef;
            row = ref == null ? null : ref.get();
        }
        return row == null ? 0 : System.identityHashCode(row);
    }

    /** Keeps a trace-only handle; getRow() stays driven by the collector capture alone. */
    private void setTraceRow(View row) {
        WeakReference<View> ref = traceRowRef;
        if (ref == null || ref.get() != row) traceRowRef = new WeakReference<>(row);
    }

    /** Resolves the zen label / icon: ids first, then field names, then a name-based DFS. */
    private static View findZenPart(View row, View zen, boolean icon) {
        String idName = icon ? "zen_icon" : "zen_text";
        View found = byIdName(row, idName);
        if (found == null) found = byIdName(zen, idName);
        if (found != null) return found;
        String[] fields = icon
                ? new String[]{"zenIcon", "mZenIcon", "zenIconView"}
                : new String[]{"zenText", "mZenText", "zenTxt", "mZenTxt", "zenTextView"};
        for (String name : fields) {
            found = byField(row, name);
            if (found == null && zen != null && zen != row) found = byField(zen, name);
            if (found != null) return found;
        }
        found = findZenPartByName(row, icon);
        if (found == null && zen != null && zen != row) found = findZenPartByName(zen, icon);
        return found;
    }

    private static View byIdName(View owner, String name) {
        if (owner == null) return null;
        int id = owner.getResources().getIdentifier(name, "id",
                owner.getContext().getPackageName());
        return id == 0 ? null : owner.findViewById(id);
    }

    private static View findZenPartByName(View root, boolean icon) {
        if (!(root instanceof ViewGroup group)) return null;
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if (child.getId() != 0) {
                try {
                    String name = child.getResources().getResourceEntryName(child.getId());
                    boolean zen = name.contains("zen");
                    boolean match = icon
                            ? zen && name.contains("icon")
                            : zen && (name.contains("text") || name.contains("txt"));
                    if (match) return child;
                } catch (RuntimeException ignored) {
                    // Id without an entry name: fall through to the subtree walk.
                }
            }
            View nested = findZenPartByName(child, icon);
            if (nested != null) return nested;
        }
        return null;
    }

    /** One compact child token: visibility|left,top,right,bottom|WxH|alpha|scale|text. */
    private static String childState(View child) {
        if (child == null) return "null";
        StringBuilder sb = new StringBuilder();
        sb.append(visName(child)).append('|')
                .append(child.getLeft()).append(',').append(child.getTop()).append(',')
                .append(child.getRight()).append(',').append(child.getBottom()).append('|')
                .append(child.getWidth()).append('x').append(child.getHeight())
                .append("|a=").append(f2(child.getAlpha()))
                .append("|s=").append(f2(child.getScaleX())).append(',')
                .append(f2(child.getScaleY()));
        if (child instanceof TextView text) {
            sb.append("|text=").append(oneLine(text.getText()))
                    .append('|').append(textMetrics(text));
        }
        return sb.toString();
    }

    /**
     * Read-only text metrics: paddings, gravity, first/last glyph x relative to the view's left
     * edge (layout offset + total padding left), text size px and typeface short form.
     */
    static String textMetrics(TextView text) {
        StringBuilder sb = new StringBuilder();
        sb.append("padL=").append(text.getPaddingLeft())
                .append("|padR=").append(text.getPaddingRight())
                .append("|grav=0x").append(Integer.toHexString(text.getGravity()));
        Layout layout = text.getLayout();
        if (layout != null && layout.getLineCount() > 0 && layout.getText() != null) {
            float base = text.getTotalPaddingLeft();
            int len = layout.getText().length();
            sb.append("|glyphL=").append(f2(base + layout.getPrimaryHorizontal(0)))
                    .append(" glyphR=").append(f2(base + layout.getPrimaryHorizontal(len)));
        }
        sb.append("|tsPx=").append(f2(text.getTextSize()))
                .append("|fw=").append(text.getTypeface() == null
                        ? "null" : String.valueOf(text.getTypeface()));
        return sb.toString();
    }

    private static String visName(View view) {
        int visibility = view.getVisibility();
        return visibility == View.VISIBLE ? "V" : visibility == View.INVISIBLE ? "I"
                : visibility == View.GONE ? "G" : String.valueOf(visibility);
    }

    private static int measuredWidth(View view) {
        return view == null ? -1 : view.getMeasuredWidth();
    }

    private static int traceInt(Object value) {
        return value instanceof Number number ? number.intValue() : -1;
    }

    private static float asFloat(Object value) {
        return value instanceof Number number ? number.floatValue() : Float.NaN;
    }

    /** Boolean and CharSequence arrive verbatim; other objects get a short toString. */
    private static String traceArg(Object value) {
        if (value == null) return "null";
        String text = value instanceof CharSequence cs ? cs.toString() : String.valueOf(value);
        return text.length() > 120 ? text.substring(0, 120) + "..." : text;
    }

    private static String oneLine(CharSequence text) {
        if (text == null) return "";
        String value = text.toString();
        if (value.indexOf('\n') < 0 && value.indexOf('\r') < 0) return value;
        return value.replace('\n', ' ').replace('\r', ' ');
    }

    private static String f2(float value) {
        return String.format(Locale.ROOT, "%.2f", value);
    }

    private static String f3(float value) {
        return String.format(Locale.ROOT, "%.3f", value);
    }

    /** The row's native trio [zen, dividing-line, count]: ids -> field names -> positions. */
    static View[] findTrio(View row) {
        View[] trio = new View[3];
        if (row == null) return trio;
        int[] ids = cachedTrioIds;
        if (ids == null) {
            // Resolved once per process: the names live in systemui's fixed package.
            ids = new int[3];
            String[] names = {"zen_view", "dividing_line", "notification_count_view"};
            for (int i = 0; i < names.length; i++) {
                ids[i] = row.getResources().getIdentifier(names[i], "id",
                        row.getContext().getPackageName());
            }
            cachedTrioIds = ids;
        }
        for (int i = 0; i < trio.length; i++) {
            if (ids[i] != 0) trio[i] = row.findViewById(ids[i]);
        }
        String[] fields = {"zenView", "dividingLine", "notificationCountView"};
        for (int i = 0; i < trio.length; i++) {
            if (trio[i] == null) trio[i] = byField(row, fields[i]);
        }
        // Positional mode identifies only the first two; the count stays null by design.
        if (row instanceof ViewGroup group && (trio[0] == null || trio[1] == null)) {
            if (trio[0] == null) trio[0] = group.getChildCount() > 0 ? group.getChildAt(0) : null;
            if (trio[1] == null && group.getChildCount() > 1) trio[1] = group.getChildAt(1);
        }
        return trio;
    }

    private static View byField(View owner, String name) {
        try {
            Field field = ModuleMain.findField(owner.getClass(), name);
            if (field == null) return null;
            field.setAccessible(true);
            return field.get(owner) instanceof View view ? view : null;
        } catch (ReflectiveOperationException | RuntimeException error) {
            return null;
        }
    }
}
