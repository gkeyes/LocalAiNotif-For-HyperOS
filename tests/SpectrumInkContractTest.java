package io.github.internetbugs.localainotif;

/** JVM-only contracts for the repeating fill and its narrower, co-moving rim. */
public final class SpectrumInkContractTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void near(float actual, float expected, String message) {
        check(Math.abs(actual - expected) < .001f, message);
    }

    private static float alphaAt(float[] stops, int[] colors, float tileX) {
        float x = tileX - (float) Math.floor(tileX);
        for (int i = 1; i < stops.length; i++) {
            if (x <= stops[i]) {
                int a = colors[i - 1] >>> 24, b = colors[i] >>> 24;
                return a + (b - a) * ((x - stops[i - 1]) / (stops[i] - stops[i - 1]));
            }
        }
        throw new AssertionError("missing tile endpoint");
    }

    private static void travel() {
        float left = -7.25f;
        for (float width : new float[]{1f, 24f, 91.5f, 360f, 1440f}) {
            for (float phase : new float[]{0f, .125f, .33f, .5f, .975f, 1f}) {
                float ltr = SpectrumInk.origin(left, width, phase, false);
                float rtl = SpectrumInk.origin(left, width, phase, true);
                near(ltr - left, phase * width, "LTR covers one whole width at constant speed");
                near(left + width - rtl, ltr - left, "RTL mirrors LTR around line center");
            }
        }
    }

    private static void theme(boolean dark, boolean xiao) {
        float[] s = SpectrumInk.positions(), r = SpectrumInk.rimPositions();
        int[] c = SpectrumInk.colors(dark, xiao), rim = SpectrumInk.rimColors(dark, xiao);
        check(s == SpectrumInk.positions() && r == SpectrumInk.rimPositions()
                && c == SpectrumInk.colors(dark, xiao) && rim == SpectrumInk.rimColors(dark, xiao),
                "shared shader inputs, no per-frame array allocation");
        float[] stops = {0f,.045f,.11f,.22f,.35f,.47f,.515f,.54f,.575f,.607f,.621f,.632f,.649f,.688f,.735f,1f};
        int[] alpha = {0,84,235,255,255,255,255,255,255,255,255,255,230,112,0,0};
        check(s.length == stops.length && c.length == stops.length, "one fill color per stop");
        for (int i = 0; i < s.length; i++) {
            check(s[i] == stops[i] && (c[i] >>> 24) == alpha[i], "approved fill stop " + i);
        }
        check(c[0] == c[c.length - 1] && (c[0] >>> 24) == 0, "fill tiles join transparent");
        for (int i = 50; i <= 680; i++) check(alphaAt(s, c, i / 1000f) > 80, "broad visible band");
        // The blue-violet middle bends away from both endpoints, unlike a two-hue crossfade.
        int mid = c[5], head = c[10];
        check((mid & 255) > ((mid >>> 8) & 255), "blue-violet middle");
        check(xiao ? ((head >>> 16) & 255) > (head & 255) : ((head >>> 16) & 255) < (head & 255),
                "distinct gold vs ice head");
        check(mid == (xiao ? (dark ? 0xffb599ee : 0xff7654b0) : (dark ? 0xff90a5ee : 0xff485ab3)),
                "approved nonlinear middle hue");
        check(head == (xiao ? (dark ? 0xfffff0c6 : 0xffd4a967) : (dark ? 0xffe4fff7 : 0xff74bdcb)),
                "approved head hue");
        float[] mask = {0f,.53f,.57f,.618f,.63f,.65f,.68f,1f};
        int[] weight = dark ? new int[]{0,0,39,117,117,55,0,0} : new int[]{0,0,31,94,94,44,0,0};
        int tint = xiao ? (dark ? 0xfbe2b5 : 0xc59268) : (dark ? 0xbef2f1 : 0x61a5bc);
        check(r.length == mask.length && rim.length == mask.length, "one rim color per stop");
        for (int i = 0; i < r.length; i++) {
            check(r[i] == mask[i] && rim[i] == ((weight[i] << 24) | tint), "approved rim stop " + i);
        }
        for (int tile = -1; tile <= 1; tile++) {
            near(alphaAt(r, rim, tile + .52f), 0f, "no rim before head");
            near(alphaAt(r, rim, tile + .625f), dark ? 117f : 94f, "rim plateau repeats");
            near(alphaAt(r, rim, tile + .69f), 0f, "no rim after head");
            near(alphaAt(r, rim, tile), 0f, "rim tile seam stays transparent");
        }
    }

    public static void main(String[] args) {
        travel();
        for (boolean dark : new boolean[]{false,true})
            for (boolean xiao : new boolean[]{false,true}) theme(dark, xiao);
        System.out.println("PASS spectrum ink: one-width travel, four broad palettes, repeating head-only rim");
    }
}
