package io.github.internetbugs.localainotif;

import android.graphics.RectF;
import android.os.SystemClock;
import android.text.Layout;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.util.Locale;

import static io.github.internetbugs.localainotif.KeyguardZenRow.byField;
import static io.github.internetbugs.localainotif.KeyguardZenRow.findTrio;

/** Read-only diagnostics for the native count row and the floating lockscreen label. */
final class KeyguardRowTrace {
    private static final String TRACE_TAG = "LocalAiNotif";
    static final boolean ENABLED = Log.isLoggable("LocalAiNotifZen", Log.DEBUG);
    private static final int TRACE_M = 0;
    private static final int TRACE_L = 1;
    private static final int TRACE_A = 2;
    private static final int TRACE_E = 3;

    /** [ZenTrace] per-kind 100ms throttle clocks, plus the last printed state signature. */
    private final long[] traceAt = new long[4];
    private final String[] traceSig = {"", "", "", ""};
    /** Trace-only row handle so M/L/A/E lines correlate even without the collector $view field. */
    private WeakReference<View> traceRowRef;

    void traceDividerShown() {
        Log.i(TRACE_TAG, "[ZenTrace] BLOCKED show=false on divider (forced shown) rowKey=" + traceRowKey());
    }

    /** kind=E: collector emission; branch 0 is the zen boolean, other branches keep classId. */
    void traceEmit(View row, int classId, Object arg0) {
        try {
            if (row != null) setTraceRow(row);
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
    void traceMeasure(View row, Object widthSpec, Object heightSpec) {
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
    void traceLayout(View row, Object changed, Object left, Object top, Object right,
            Object bottom) {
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
    void traceAnimate(Object target, Object arg1, Object f0, Object f1, Object f2,
            Object show, Object animate) {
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
        View row = traceRowRef == null ? null : traceRowRef.get();
        return row == null ? 0 : System.identityHashCode(row);
    }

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
            if (child.getId() != View.NO_ID && child.getId() != 0) {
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
    private static String textMetrics(TextView text) {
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

    /** Field diagnostic: row + trio children + pill seat + media card, one log line. */
    static void tracePlacement(String branch, View row, View media, ViewGroup host,
            float x, float y, float gap, View label, float cachedOfficialGap) {
        LockIslandPlacement islands = new LockIslandPlacement();
        RectF placement = islands.bounds;
        StringBuilder sb = new StringBuilder("[ReduceRowDiag] branch=").append(branch);
        if (row != null) {
            sb.append(" row=").append(row.getClass().getName())
                    .append('|').append(row.getWidth()).append('x').append(row.getHeight())
                    .append("|shown=").append(row.isShown());
            islands.map(row, host, 0f, 0f, row.getWidth(), row.getHeight());
            sb.append(" rowTop=").append(Math.round(placement.top))
                    .append(" rowBottom=").append(Math.round(placement.bottom))
                    .append(" rowAbsLR=").append(Math.round(placement.left)).append('/')
                    .append(Math.round(placement.right))
                    .append(" rowTransX=").append(Math.round(row.getTranslationX()))
                    .append(" transA=").append(f2(row.getTransitionAlpha()));
            Class<?> rowSuper = row.getClass().getSuperclass();
            sb.append(" super=").append(rowSuper == null ? "?" : rowSuper.getSimpleName())
                    .append("|isLinear=").append(row instanceof LinearLayout)
                    .append("|childCount=")
                    .append(row instanceof ViewGroup rowGroup ? rowGroup.getChildCount() : -1);
            String[] names = {"zen", "divider", "count"};
            View[] trio = findTrio(row);
            for (int i = 0; i < trio.length; i++) {
                View child = trio[i];
                sb.append(' ').append(names[i]).append('=');
                if (child == null) {
                    sb.append("null");
                    continue;
                }
                sb.append(child.getClass().getSimpleName()).append('|').append(visName(child))
                        .append("|shown=").append(child.isShown())
                        .append("|left=").append(child.getLeft())
                        .append("|w=").append(child.getWidth());
                if (i == 1) {
                    sb.append("|alpha=").append(f2(child.getAlpha()))
                            .append(" scale=").append(f2(child.getScaleX()));
                }
                if (child instanceof TextView text) {
                    sb.append("|text=").append(text.getText());
                    if (i == 1) sb.append('|').append(textMetrics(text));
                    if (i == 2) {
                        sb.append("|scrollX=").append(text.getScrollX())
                                .append("|ellipsize=").append(text.getEllipsize())
                                .append("|textSizePx=")
                                .append(Math.round(text.getTextSize()))
                                .append("|padLR=").append(text.getPaddingLeft())
                                .append('/').append(text.getPaddingRight());
                    }
                }
            }
            if (trio[2] != null) {
                islands.map(trio[2], host, 0f, 0f, trio[2].getWidth(), trio[2].getHeight());
                sb.append(" countAbsLR=").append(Math.round(placement.left)).append('/')
                        .append(Math.round(placement.right));
            }
        } else {
            sb.append(" row=null");
        }
        sb.append(" pill=").append(Math.round(x)).append(',').append(Math.round(y))
                .append(' ').append(label.getLayoutParams().width).append('x').append(label.getLayoutParams().height)
                .append(" gap=").append(Math.round(gap))
                .append(" shownXY=").append(String.format(Locale.ROOT, "%.1f,%.1f", label.getX(), label.getY()));
        if (media != null) {
            islands.map(media, host, 0f, 0f, media.getWidth(), media.getHeight());
            sb.append(" mediaTop=").append(Math.round(placement.top))
                    .append(" mediaBottom=").append(Math.round(placement.bottom))
                    .append(" mediaShown=").append(media.isShown());
        } else {
            sb.append(" media=absent");
        }
        sb.append(" cachedGap=").append(Math.round(cachedOfficialGap));
        DiagnosticLog.i("LocalAiNotif", sb.toString());
    }
}
