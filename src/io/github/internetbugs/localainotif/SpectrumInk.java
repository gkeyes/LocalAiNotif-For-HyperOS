package io.github.internetbugs.localainotif;

/** One normalized LinearFlow tile. Returned shader inputs are shared; do not mutate them. */
public final class SpectrumInk {
    private SpectrumInk() {}

    private static final float[] STOPS = {
        0f, .045f, .11f, .22f, .35f, .47f, .515f, .54f, .575f, .607f, .621f, .632f, .649f, .688f, .735f, 1f
    };
    // ARGB alpha bytes are the LinearFlow stop opacities rounded to the nearest byte.
    private static final int[] XIAO_DAY = {
        0x00177c85, 0x54177c85, 0xeb16778c, 0xff286caf, 0xff485bb6, 0xff7654b0, 0xff9162ac, 0xffb96980,
        0xffa87249, 0xffa27732, 0xffd4a967, 0xffb68b4d, 0xe6ad793d, 0x709e6e3a, 0x00177c85, 0x00177c85
    };
    private static final int[] XIAO_NIGHT = {
        0x0084d4d5, 0x5484d4d5, 0xeb76d5e3, 0xff82baff, 0xff9ca7f5, 0xffb599ee, 0xffc2a3e2, 0xffe9a8b0,
        0xffe2b58c, 0xfff3c484, 0xfffff0c6, 0xfff6d4a1, 0xe6e6b98d, 0x70d2b2a7, 0x0084d4d5, 0x0084d4d5
    };
    private static final int[] NEBULA_DAY = {
        0x00167564, 0x54167564, 0xeb187b67, 0xff087b8f, 0xff236eae, 0xff485ab3, 0xff665cb5, 0xff8068b2,
        0xff6b6fae, 0xff468390, 0xff74bdcb, 0xff4e9da8, 0xe64e8da5, 0x70447d8e, 0x00167564, 0x00167564
    };
    private static final int[] NEBULA_NIGHT = {
        0x008be0bd, 0x548be0bd, 0xeb76dec5, 0xff6dd8de, 0xff72c2f3, 0xff90a5ee, 0xffaa9be7, 0xffc0a9e9,
        0xffadbbe6, 0xff8dd4de, 0xffe4fff7, 0xffbcf6ee, 0xe6a7e1e8, 0x708ad3de, 0x008be0bd, 0x008be0bd
    };

    private static final float[] RIM_STOPS = {0f, .53f, .57f, .618f, .63f, .65f, .68f, 1f};
    // Mask the renderer's native feather and thin stroke with the same repeating head window.
    private static final int[] XIAO_DAY_RIM = rim(0xc59268, .37f);
    private static final int[] XIAO_NIGHT_RIM = rim(0xfbe2b5, .46f);
    private static final int[] NEBULA_DAY_RIM = rim(0x61a5bc, .37f);
    private static final int[] NEBULA_NIGHT_RIM = rim(0xbef2f1, .46f);

    private static int[] rim(int rgb, float opacity) {
        // CSS mask alpha: transparent, #0005, #000f, #000f, #0007, transparent.
        int rise = rgb | (Math.round(0x55 * opacity) << 24);
        int peak = rgb | (Math.round(0xff * opacity) << 24);
        int fall = rgb | (Math.round(0x77 * opacity) << 24);
        return new int[]{rgb, rgb, rise, peak, peak, fall, rgb, rgb};
    }

    public static float[] positions() { return STOPS; }
    public static int[] colors(boolean dark, boolean xiao) {
        return xiao ? (dark ? XIAO_NIGHT : XIAO_DAY) : (dark ? NEBULA_NIGHT : NEBULA_DAY);
    }
    public static float[] rimPositions() { return RIM_STOPS; }
    public static int[] rimColors(boolean dark, boolean xiao) {
        return xiao ? (dark ? XIAO_NIGHT_RIM : XIAO_DAY_RIM) : (dark ? NEBULA_NIGHT_RIM : NEBULA_DAY_RIM);
    }

    /** The renderer points the gradient left in RTL and repeats it every line width. */
    public static float origin(float left, float width, float phase, boolean rtl) {
        return rtl ? left + width - width * phase : left + width * phase;
    }
}
