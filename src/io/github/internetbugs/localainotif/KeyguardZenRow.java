package io.github.internetbugs.localainotif;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.view.Display;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;

import io.github.libxposed.api.XposedInterface.Invoker;

/** Integrates Reduce Interruptions with the native HyperOS keyguard notification count. */
final class KeyguardZenRow {
    private static final String TAG = "LocalAiNotif";
    private final KeyguardRowTrace trace = KeyguardRowTrace.ENABLED ? new KeyguardRowTrace() : null;
    private final Invoker<?, Method> render;
    private final Set<Object> nativeZenRows = Collections.newSetFromMap(new WeakHashMap<>());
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
            stockPlacement.clearRowOffset();
            view.removeOnAttachStateChangeListener(this);
            stockRow = null;
        }
    };
    private Method shrinkMethod;
    private boolean shrinkProbed;
    private boolean collapseInstalled;
    private static final String[] TRIO_FIELDS = {"zenView", "dividingLine", "notificationCountView"};
    private KeyguardCount activeCount;
    private final View.OnAttachStateChangeListener countAttach = new View.OnAttachStateChangeListener() {
        @Override public void onViewAttachedToWindow(View view) {}
        @Override public void onViewDetachedFromWindow(View view) {
            if (activeCount != null && activeCount.row == view) releaseCount();
        }
    };
    private static int[] cachedTrioIds;
    private boolean reduceActive;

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
                    if (viewField.get(row) instanceof View view && view != capturedRow()) {
                        releaseCount();
                        rowRef = new WeakReference<>(view);
                    }
                } catch (ReflectiveOperationException | RuntimeException stale) {
                    // Ignore: the captured field simply failed this frame.
                }
            }
            int classId = branch.getInt(row);
            if (trace != null && !reduceActive) trace.traceEmit(capturedRow(), classId, chain.getArg(0));
            if (classId == 0 && chain.getArg(0) instanceof Boolean enabled) {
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
            Class<?> rowClass = loader.loadClass("com.miui.systemui.notification.view"
                    + ".NotificationNumStateView");
            Method onMeasure = rowClass.getDeclaredMethod("onMeasure", int.class, int.class);
            module.hook(onMeasure).intercept(chain -> {
                Object result = chain.proceed();
                if (chain.getThisObject() instanceof View measured) {
                    watchStockRow(measured);
                    if (activeCount != null && measured == activeCount.row) {
                        closeSuppressedSlots(measured);
                    } else if (trace != null && !reduceActive) {
                        trace.traceMeasure(measured, chain.getArg(0), chain.getArg(1));
                    }
                }
                return result;
            });
            collapseInstalled = true;
            hookDividerAnimation(module, loader, rowClass);
            if (trace != null) hookLayoutTrace(module, rowClass);
        } catch (ReflectiveOperationException | RuntimeException absent) {
            DiagnosticLog.w(TAG, "Could not hook keyguard notification count measurement", absent);
        }
    }

    void setReduceActive(boolean active) {
        if (active == reduceActive) return;
        reduceActive = active;
        if (active) stockPlacement.clearRowOffset();
        else releaseCount();
        for (Object row : nativeZenRows) {
            try {
                // Branch zero updates the view, posts its native animation and returns Unit synchronously.
                render.invoke(row, !active, null);
            } catch (Throwable error) {
                DiagnosticLog.w(TAG, "Could not refresh keyguard DND row", error);
            }
        }
    }

    private void watchStockRow(View row) {
        if (stockRow == row || !HyperMusicCoverDate.hasIsland(row)) return;
        if (stockRow != null) {
            stockRow.getViewTreeObserver().removeOnPreDrawListener(stockPreDraw);
            stockRow.removeOnAttachStateChangeListener(stockAttach);
            stockPlacement.clearRowOffset();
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
            stockPlacement.clearRowOffset();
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
            stockPlacement.offsetRow(row, 0f, safeY - y);
            return true;
        }
        stockPlacement.clearRowOffset();
        return true;
    }

    /** The live row instance captured from the collector, null when detached or never seen. */
    View getRow() {
        View row = capturedRow();
        return row != null && row.isAttachedToWindow() ? row : null;
    }

    /** The captured live row, null when it was never seen or already collected. */
    private View capturedRow() {
        WeakReference<View> ref = rowRef;
        return ref == null ? null : ref.get();
    }

    boolean isCollapseHookInstalled() {
        return collapseInstalled;
    }

    void updateCount(View owner, View row, View[] trio) {
        int value = SystemUiReduceInterruptions.lockQuietCount();
        if (!collapseInstalled || !reduceActive || !SystemUiReduceInterruptions.lockQuietHiddenActive()
                || value <= 0 || !(trio[2] instanceof TextView count)) {
            releaseCount(owner);
            return;
        }
        if (activeCount == null || activeCount.owner != owner || activeCount.row != row
                || activeCount.count != count || activeCount.divider != trio[1]) {
            releaseCount();
            activeCount = new KeyguardCount(owner, row, count, trio[1]);
            row.addOnAttachStateChangeListener(countAttach);
            row.requestLayout();
        }
        activeCount.show(value, isAod(row));
    }

    void releaseCount(View owner) {
        if (activeCount != null && activeCount.owner == owner) releaseCount();
    }

    void releaseCount() {
        KeyguardCount previous = activeCount;
        if (previous == null) return;
        activeCount = null;
        previous.row.removeOnAttachStateChangeListener(countAttach);
        previous.restore();
        previous.row.requestLayout();
    }

    private static boolean isAod(View row) {
        Display display = row.getDisplay();
        if (display == null) {
            DisplayManager manager = (DisplayManager) row.getContext()
                    .getSystemService(Context.DISPLAY_SERVICE);
            if (manager != null) display = manager.getDisplay(Display.DEFAULT_DISPLAY);
        }
        if (display == null) return false;
        int state = display.getState();
        return state == Display.STATE_DOZE || state == Display.STATE_DOZE_SUSPEND;
    }

    /**
     * HyperOS measures the invisible zen slot. Collapse it after native measurement,
     * preserving the divider padding and the count width even during a fade-in.
     */
    private void closeSuppressedSlots(View row) {
        if (!row.isShown()) return;
        View[] trio = findTrio(row);
        View zen = trio[0];
        if (zen == null || zen.getVisibility() == View.VISIBLE) return;

        if (trio[2] != activeCount.count || trio[1] != activeCount.divider) {
            releaseCount();
            return;
        }
        int width = zen.getMeasuredWidth();
        int dividerWidth = measureCollapsedDivider(trio[1]);
        if (width <= 0 && dividerWidth <= 0) return;
        try {
            if (!shrinkProbed) {
                shrinkProbed = true;
                shrinkMethod = ModuleMain.findMethod(row.getClass(), "setMeasuredDimension",
                        int.class, int.class);
            }
            if (shrinkMethod == null) return;
            zen.measure(View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(zen.getMeasuredHeight(), View.MeasureSpec.EXACTLY));
            int rowWidth = Math.max(0, row.getMeasuredWidth() - Math.max(0, width)) + dividerWidth;
            shrinkMethod.invoke(row, rowWidth, row.getMeasuredHeight());
        } catch (ReflectiveOperationException | RuntimeException error) {
            DiagnosticLog.w(TAG, "Could not collapse the keyguard DND slot", error);
        }
    }

    // A collapsed TextView still knows its glyph and padding. Measure those in place,
    // leaving the ROM's layout params (including zero and both negative constants) intact.
    private static int measureCollapsedDivider(View divider) {
        if (divider == null || divider.getMeasuredWidth() > 0) return 0;
        ViewGroup.LayoutParams params = divider.getLayoutParams();
        int width = params == null ? 0 : Math.max(0, params.width);
        int height = Math.max(divider.getMeasuredHeight(), divider.getHeight());
        int heightSpec = View.MeasureSpec.makeMeasureSpec(height,
                height > 0 ? View.MeasureSpec.EXACTLY : View.MeasureSpec.UNSPECIFIED);
        divider.measure(View.MeasureSpec.makeMeasureSpec(width,
                width > 0 ? View.MeasureSpec.EXACTLY : View.MeasureSpec.UNSPECIFIED), heightSpec);
        if (divider.getMeasuredWidth() == 0) {
            int stroke = Math.max(1, Math.round(divider.getResources().getDisplayMetrics().density));
            int padded = divider.getPaddingLeft() + stroke + divider.getPaddingRight();
            divider.measure(View.MeasureSpec.makeMeasureSpec(padded, View.MeasureSpec.EXACTLY), heightSpec);
        }
        return divider.getMeasuredWidth();
    }

    private void hookLayoutTrace(ModuleMain module, Class<?> rowClass) {
        try {
            Method onLayout = ModuleMain.findMethod(rowClass, "onLayout",
                    boolean.class, int.class, int.class, int.class, int.class);
            if (onLayout == null) {
                DiagnosticLog.w(TAG, "[ZenTrace] NotificationNumStateView.onLayout "
                        + "missing; layout trace skipped");
            } else {
                module.hook(onLayout).intercept(chain -> {
                    Object result = chain.proceed();
                    if (!reduceActive && chain.getThisObject() instanceof View row) {
                        trace.traceLayout(row, chain.getArg(0), chain.getArg(1), chain.getArg(2),
                                chain.getArg(3), chain.getArg(4));
                    }
                    return result;
                });
            }
        } catch (RuntimeException | LinkageError error) {
            DiagnosticLog.w(TAG, "[ZenTrace] layout trace skipped", error);
        }
    }

    /** The native hide animation would make the restored separator invisible after measure. */
    private void hookDividerAnimation(ModuleMain module, ClassLoader loader, Class<?> rowClass) {
        try {
            Method animate = resolveAnimate(loader, rowClass);
            if (animate == null) {
                DiagnosticLog.w(TAG, "Keyguard divider animation method unavailable");
                return;
            }
            module.hook(animate).intercept(chain -> {
                Object target = chain.getArg(0);
                Object show = chain.getArg(5);
                if (activeCount != null && target instanceof View && target == activeCount.divider
                        && Boolean.FALSE.equals(show)) {
                    if (trace != null) trace.traceDividerShown();
                    return chain.proceed(new Object[]{target, chain.getArg(1), chain.getArg(2),
                            chain.getArg(3), chain.getArg(4), Boolean.TRUE, chain.getArg(6)});
                }
                Object result = chain.proceed();
                if (trace != null && !reduceActive) {
                    trace.traceAnimate(target, chain.getArg(1), chain.getArg(2),
                            chain.getArg(3), chain.getArg(4), show, chain.getArg(6));
                }
                return result;
            });
        } catch (RuntimeException | LinkageError error) {
            DiagnosticLog.w(TAG, "Could not hook keyguard divider animation", error);
        }
    }

    /** ROMs place the animation helper in different packages or inside the count view. */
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
            if (trio[i] == null) trio[i] = byField(row, TRIO_FIELDS[i]);
        }
        // Positional mode identifies only the first two; the count stays null by design.
        if (row instanceof ViewGroup group && (trio[0] == null || trio[1] == null)) {
            if (trio[0] == null) trio[0] = group.getChildCount() > 0 ? group.getChildAt(0) : null;
            if (trio[1] == null && group.getChildCount() > 1) trio[1] = group.getChildAt(1);
        }
        return trio;
    }

    static View byField(View owner, String name) {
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
