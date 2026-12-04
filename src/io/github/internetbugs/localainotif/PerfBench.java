package io.github.internetbugs.localainotif;

import android.os.Process;
import android.os.SystemClock;
import java.util.concurrent.atomic.AtomicLongArray;

/** TEST BRANCH ONLY. In-memory counts; no worker, alarms, per-frame logging or notification identifiers. */
final class PerfBench {
    static final String VARIANT = "A-control";
    static final int FULL = 0, VISUAL = 1, WRITE = 2, OPEN = 3, BIND = 4, LOAD = 5,
            ACCEPT = 6, EMPTY = 7, CLAIM = 8, LAYOUT = 9, HWPROBE = 10, SOURCE = 11;
    private static final String[] NAMES = {"fullRead","visualRead","visualWrite","queueDbOpen","aiBindAttempt","mnnCreate","newRow","emptyClaim","claimed","glyphLayoutDraw","hwProbe","systemuiStyleFetch"};
    private static final AtomicLongArray counts = new AtomicLongArray(NAMES.length);
    private static final long[] last = new long[64];
    private static long samples, missingStamp;
    static void hit(int counter) { counts.incrementAndGet(counter); }
    static synchronized void firstClaim(long queuedAtNs) {
        long ms = queuedAtNs <= 0 ? -1 : (SystemClock.elapsedRealtimeNanos()-queuedAtNs)/1_000_000L;
        if (ms < 0) { missingStamp++; return; }
        last[(int)(samples++ % last.length)] = ms;
    }
    static synchronized String snapshot() {
        StringBuilder s = new StringBuilder("PerfBench variant=").append(VARIANT).append(" pid=").append(Process.myPid())
                .append(" elapsedMs=").append(SystemClock.elapsedRealtime());
        for (int i=0;i<NAMES.length;i++) s.append(' ').append(NAMES[i]).append('=').append(counts.get(i));
        s.append(" totalLagSamples=").append(samples).append(" noStamp=").append(missingStamp).append(" lastLagMs=[");
        for (long i=Math.max(0,samples-last.length);i<samples;i++) {
            if (i != Math.max(0,samples-last.length)) s.append(',');
            s.append(last[(int)(i%last.length)]);
        }
        return s.append(']').toString();
    }
    private PerfBench() {}
}
