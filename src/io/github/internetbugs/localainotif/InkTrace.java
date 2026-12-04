package io.github.internetbugs.localainotif;

import android.os.SystemClock;
import java.util.concurrent.atomic.AtomicInteger;

/** Diagnostic branch only. Inputs are literal stage names and booleans encoded as bits. */
final class InkTrace {
    private static final AtomicInteger NEXT = new AtomicInteger();
    private static long since;
    private static int emitted;
    private final int id = NEXT.incrementAndGet();
    private final String path;
    private final String[] seen = new String[24];
    private final long[] bits = new long[24];
    private int count;
    InkTrace(String path) { this.path = path; }

    // Callers run on the UI thread. Compare literal keys with no string/collection allocation.
    void event(String stage, int flags) {
        int i = 0;
        while (i < count && seen[i] != stage) ++i;
        if (i == seen.length || flags < 0 || flags >= 64) return;
        long bit = 1L << flags;
        if (i < count && (bits[i] & bit) != 0) return;
        if (i == count) { seen[i] = stage; ++count; }
        // Config changes retain their order, even when switching back to an earlier mode.
        bits[i] = "config".equals(path) ? bit : (bits[i] | bit);
        synchronized (InkTrace.class) {
            long now = SystemClock.elapsedRealtime();
            if (since == 0 || now - since >= 60000) { since = now; emitted = 0; }
            if (emitted >= 120) return;
            ++emitted;
            if (emitted == 120) DiagnosticLog.i("InkTrace", "diag1 rate-limit reached; muted until next window");
        }
        DiagnosticLog.i("InkTrace", "diag1 path=" + path + " seq=" + id + " stage=" + stage + " flags=" + flags);
    }
}
