package io.github.internetbugs.localainotif;

public final class GlowSeedContractTest {
    static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    public static void main(String[] args) {
        // Fail at boot, partially load, then recover the missing preference; no reads after success.
        GlowSeed s = new GlowSeed();
        check(s.start() && !s.start()); check(s.finish(0) == 0 && s.pending());
        long prev = 0;
        for (int i = 0; i < 32; i++) { long d=s.retryDelay(); check(d >= prev && d <= 60000L); prev=d; }
        check(s.start() && s.finish(GlowSeed.INK) == GlowSeed.INK && s.pending());
        check(s.start() && s.finish(GlowSeed.BOTH) == GlowSeed.COLOUR && !s.start());
        for (int live : new int[]{GlowSeed.INK, GlowSeed.COLOUR, GlowSeed.BOTH}) {
            s = new GlowSeed(); check(s.start()); s.live(live);
            check(s.finish(GlowSeed.BOTH) == (GlowSeed.BOTH & ~live)); check(!s.pending() && !s.start());
        }
        System.out.println("PASS cold-start retry, partial snapshots, independent live fields, single-flight and idle after success");
    }
}
