package io.github.internetbugs.localainotif;

import java.util.Locale;

/** Six last round-trip durations, no identifiers, text, reasoning or persistent storage. */
final class MiMoComparison {
    enum Kind { SINGLE("短摘要"), GROUP("组摘要"), RECAP("单条概括");
        final String label;
        Kind(String label) { this.label = label; }
    }
    private final long[][] ms = {{-1,-1},{-1,-1},{-1,-1}};
    private Kind last;
    synchronized void reply(Kind kind, boolean requested, long elapsed) {
        if (kind == null || elapsed < 0) return;
        ms[kind.ordinal()][requested ? 1 : 0] = elapsed;
        last = kind;
    }
    synchronized String display() {
        if (last == null) return "";
        long[] pair = ms[last.ordinal()];
        return "最近返回（" + last.label + "，含排队）：关 " + format(pair[0]) + "；开 " + format(pair[1]);
    }
    private static String format(long n) {
        return n < 0 ? "暂无" : String.format(Locale.ROOT, "%.1f 秒", n / 1000.0);
    }
}
