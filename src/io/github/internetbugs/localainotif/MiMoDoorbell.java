package io.github.internetbugs.localainotif;

/** Edge-triggered drain. Owned by the worker Handler; no timers/threads or queue of its own. */
final class MiMoDoorbell {
    static final long QUIET = -1L;
    private boolean draining;
    private boolean pending;
    private int retries;

    /** Only a work edge, a claimed job or a known recoverable lease earns a retry budget. */
    void workKnown() { retries = 2; }

    /** Only the first edge posts a drain. Further edges are folded into the same owner. */
    boolean ring() {
        pending = true;
        if (draining) return false;
        draining = true;
        return true;
    }

    /** Consume the edge *before* asking SQLite, never when its reply comes back. */
    void beforeClaim() { pending = false; }

    /** Release the owner. A retained edge still gets another pass despite an empty/failed reply. */
    private boolean release() {
        boolean edge = pending;
        draining = pending = false;
        return edge;
    }

    /** Return a delay for one more ring, or QUIET. Only an actual orphan lease earns a timer. */
    long empty(long now, long nextLeaseAt) {
        if (release()) return 0;
        retries = 0;
        if (nextLeaseAt <= 0) return QUIET;
        workKnown();
        return Math.max(0L, nextLeaseAt - now);
    }

    long failed() {
        if (release()) return 0;
        if (retries == 0) return QUIET;
        retries--;
        return 1_000L;
    }

    void pause() { draining = pending = false; retries = 0; }

    /** The broker serializes all uses. Old death recipients cannot clear their replacement. */
    static final class Link<T> {
        private T current;
        private boolean verified;

        T current() { return current; }
        boolean verified() { return current != null && verified; }

        void replace(T value) {
            if (value != current) {
                current = value;
                verified = false;
            }
        }

        boolean forget(T expected) {
            if (expected == null || expected != current) return false;
            replace(null);
            return true;
        }

        void result(T owner, boolean success) {
            if (owner != null && owner == current) verified = success;
        }
    }

    /** Shared by active SQLite waiters. This budget never schedules a timer on its own. */
    static final class Hints {
        static final long REMIND_MS = 8_000L;
        private long next;

        void acknowledged() { next = 0; }

        boolean due(long elapsed, long now, long deadline, long liveLeaseUntil) {
            // A registered owner always claims again after its current job. Do not send an
            // extra broadcast for each waiter behind it. Expiry must lift this suppression.
            if (now >= deadline || now < liveLeaseUntil || elapsed < next) return false;
            next = elapsed + REMIND_MS;
            return true;
        }
    }
}
