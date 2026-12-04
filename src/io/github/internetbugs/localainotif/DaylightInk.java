package io.github.internetbugs.localainotif;

/** Light-card, glyph-only thinking profile. The result wash and dark/whole-row scans never use it. */
final class DaylightInk {
    private DaylightInk() {}

    // Stop-local alpha, in tail-to-leading-edge order. Most of the moving stroke is solid ink.
    private static final int[] NEBULA = {
        0x007304F1, 0x607304F1, 0xF77304F1, 0xFF1A25F2,
        0xFF0050FF, 0xFF0050FF, 0xFF006FC8, 0xFF007B95, 0xFF007B95,
        0xFF42CEEE, 0xFF42CEEE, 0xFF17113F, 0xFF17113F,
        0xF80050FF, 0xCC1A25F2, 0x401A25F2, 0x001A25F2
    };
    private static final int[] XIAO_AI = {
        0x004117DE, 0x604117DE, 0xF74117DE, 0xFF7B09E8,
        0xFFC60079, 0xFFC60079, 0xFFD41C50, 0xFFC34A00, 0xFFC34A00,
        0xFFFFAA32, 0xFFFFAA32, 0xFF380D2C, 0xFF380D2C,
        0xF8C60079, 0xCC7B09E8, 0x407B09E8, 0x007B09E8
    };

    static int[] colors(boolean xiaoAi) { return xiaoAi ? XIAO_AI : NEBULA; }

    static float bandWidth(float width, float density) { return Math.max(114f * density, .72f * width); }

    // Widen the coloured field, not the distance travelled or the cycle time.
    static float center(float width, float density, float phase, boolean rtl) {
        float ref = Math.max(76f * density, .46f * width);
        float x = -.4f * ref + (width + .8f * ref) * phase;
        return rtl ? width - x : x;
    }

    /** Called on shader creation only. Cap the bright seam in dp even on very wide cards. */
    static float[] stops(float bandDp) {
        float seam = Math.min(8f, Math.max(3f, bandDp * .033f)) / bandDp;
        float lip = Math.min(10f, Math.max(5f, bandDp * .044f)) / bandDp;
        return new float[]{0f, .035f, .105f, .24f, .38f, .53f, .59f, .68f, .71f,
                .714f, .714f + seam, .722f + seam, .722f + seam + lip,
                .74f + seam + lip, .92f, .975f, 1f};
    }

    static float gate(float phase) {
        float x = Math.max(0f, Math.min(1f, Math.min(phase, 1f - phase) / .065f));
        return x * x * (3f - 2f * x);
    }

    // Stencil the shape, not the opacity of e.g. a secondary grey TextView. A deliberately
    // transparent base must stay invisible; span colours and ancestor alpha are not changed.
    static int coverageColor(int color) { return (color >>> 24) == 0 ? color : color | 0xff000000; }
}
