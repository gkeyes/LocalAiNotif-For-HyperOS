package io.github.internetbugs.localainotif;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Set;

/** Deterministic interleavings against the production drain, link and hint budget. No Android/SDK. */
public final class MiMoDoorbellContractTest {
    private static void check(boolean value, String why) {
        if (!value) throw new AssertionError(why);
    }

    // The two boundaries we fake are committed SQLite rows and Handler scheduling. No sleeps:
    // onReply can interpose a commit/edge *after* the SELECT snapshot but before the empty reply.
    private static final class Drain {
        final MiMoDoorbell gate = new MiMoDoorbell();
        final ArrayDeque<Integer> rows = new ArrayDeque<>();
        final Set<Integer> done = new HashSet<>();
        boolean posted;
        Integer running;
        int claims;

        void ring() {
            if (gate.ring()) {
                check(!posted && running == null, "second drain owner");
                posted = true;
            }
        }

        void commit(int id, boolean deliver) {
            rows.add(id);
            if (deliver) { gate.workKnown(); ring(); }
        }

        void claim(Runnable onReply) {
            check(posted && running == null, "claim while idle or another lease running");
            posted = false;
            claims++;
            gate.beforeClaim();
            Integer snapshot = rows.pollFirst();
            if (onReply != null) onReply.run();
            if (snapshot != null) {
                running = snapshot;
                gate.workKnown();
            } else {
                long next = gate.empty(10_000, 0);
                check(next == MiMoDoorbell.QUIET || next == 0, "empty DB requested a timer");
                if (next == 0) ring();
            }
        }

        void finish() {
            check(running != null && !posted, "parallel/broken generation state");
            check(done.add(running), "duplicate inference for one row");
            running = null;
            posted = true; // normal retirement drains through the final empty SELECT
        }
    }

    private static void racingEdges() {
        Drain d = new Drain();
        d.commit(1, false);            // the host had not registered its receiver
        d.ring();                      // successful hello also checks earlier commits
        for (int i = 0; i < 20; i++) d.ring();
        d.claim(null);
        d.commit(2, true);             // while job 1 owns the vendor
        for (int i = 0; i < 20; i++) d.ring();
        check(!d.posted, "busy rings must not submit parallel claims");
        d.finish(); d.claim(null); d.finish();
        d.claim(() -> {                // saw empty, then an insert commits
            d.commit(3, true);
            for (int i = 0; i < 50; i++) d.ring();
        });
        check(d.posted, "edge racing empty reply disappeared");
        d.claim(null); d.finish(); d.claim(null);
        check(!d.posted && d.rows.isEmpty() && d.done.equals(Set.of(1, 2, 3)) && d.claims == 5,
                "duplicates, lost work, or an idle probe remained");
        d.commit(4, true);             // inverse ordering: already consumed the empty reply
        d.claim(null); d.finish(); d.claim(null);
        check(!d.posted && d.done.contains(4) && d.claims == 7, "commit after idle was missed");
    }

    private static void expiryAndQuiescence() {
        MiMoDoorbell g = new MiMoDoorbell();
        check(g.ring(), "initial hello owns drain");
        g.beforeClaim();
        check(g.empty(1, 0) == MiMoDoorbell.QUIET, "idle hello scheduled another claim");
        check(g.ring(), "register after provider restart");
        g.beforeClaim();
        check(g.empty(10_000, 12_345) == 2_345, "did not target the orphan's lease expiry");
        // The lease was consumed by another worker before that recovery check.
        check(g.ring(), "lease expiry did not recover");
        g.beforeClaim();
        check(g.empty(12_345, 0) == MiMoDoorbell.QUIET, "recovery became periodic");
        check(g.ring(), "fresh probe");
        g.beforeClaim();
        check(g.failed() == MiMoDoorbell.QUIET, "idle registration failure spins");
        g.workKnown();
        for (int i = 0; i < 3; i++) {
            check(g.ring(), "no retry owner");
            g.beforeClaim();
            long delay = g.failed();
            check(i < 2 ? delay > 0 : delay == MiMoDoorbell.QUIET, "unbounded or missing work retry");
        }
        g.workKnown(); g.ring(); g.pause();
        check(g.failed() == MiMoDoorbell.QUIET && g.ring(), "paused backend retained work/retry debt");
    }

    private static void connectionLifecycle() {
        MiMoDoorbell.Link<Object> link = new MiMoDoorbell.Link<>();
        Object old = new Object(), replacement = new Object();
        link.replace(old);
        check(link.current() == old && !link.verified(), "hello is not verified inference");
        link.result(old, true);
        link.replace(old);
        check(link.current() == old && link.verified(), "repeat hello erased long-idle verified session");
        link.replace(replacement);
        check(!link.verified() && !link.forget(old), "stale death disconnected replacement");
        link.result(old, true);
        check(!link.verified(), "stale terminal callback verified replacement");
        link.result(replacement, true);
        check(link.forget(replacement) && link.current() == null && !link.verified(),
                "dead worker still ready or verified");
        check(!link.forget(replacement), "duplicate death changed state");
    }

    private static void committedHintBudget() {
        MiMoDoorbell.Hints hints = new MiMoDoorbell.Hints();
        long deadline = 90_000, baseElapsed = 10_000;
        check(hints.due(baseElapsed, 0, deadline, 0), "first committed job had no edge");
        int sent = 1;
        for (int t = 0; t < 16_000; t += 100) { // dropped broadcast, four active waiters
            for (int w = 0; w < 4; w++) if (hints.due(baseElapsed + t, t, deadline, 0)) sent++;
        }
        check(sent == 2, "lost-edge recovery either flooded or never retried");
        // Durable claim + 8-second renewals. Continuously enqueue/check different pending rows;
        // not one reminder should be sent behind this live drain, even across reminder windows.
        hints.acknowledged();
        long until = 40_000;
        for (int t = 16_000; t < 60_000; t += 100) {
            if (t % 8_000 == 0) until = t + 24_000;
            check(!hints.due(baseElapsed + t, t, deadline, until), "healthy busy worker got another bell");
        }
        check(hints.due(baseElapsed + until, until, deadline, until), "stale lease hid other pending rows");
        hints.acknowledged();
        check(hints.due(baseElapsed + until + 1, until + 1, deadline, 0), "death/empty hid a new edge");
        hints.acknowledged();
        check(!hints.due(baseElapsed + deadline, deadline, deadline, 0), "rang at hard deadline");
        check(!hints.due(baseElapsed + deadline + 1, deadline + 1, deadline, 0), "rang after hard deadline");
    }

    public static void main(String[] args) {
        racingEdges(); expiryAndQuiescence(); connectionLifecycle(); committedHintBudget();
        System.out.println("OK MiMo doorbell contracts");
    }
}
