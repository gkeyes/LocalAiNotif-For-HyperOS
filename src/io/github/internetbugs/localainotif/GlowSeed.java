package io.github.internetbugs.localainotif;

/** Main-looper bookkeeping for the initial two-field SystemUI settings snapshot. */
final class GlowSeed {
    static final int INK = 1, COLOUR = 2, BOTH = INK | COLOUR;
    private int known, attempts;
    private boolean running;
    boolean pending() { return known != BOTH; }
    boolean start() {
        if (running || !pending()) return false;
        running = true;
        return true;
    }
    void live(int fields) { known |= fields; }
    // Live broadcasts win independently over a snapshot taken before their delivery.
    int finish(int present) {
        running = false;
        int apply = present & ~known;
        known |= present;
        return apply;
    }
    long retryDelay() {
        int shift = Math.min(attempts, 6);
        if (attempts < 6) attempts++;
        return Math.min(60000L, 1000L << shift);
    }
}
