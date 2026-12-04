package io.github.internetbugs.localainotif;

import android.content.SharedPreferences;
import android.os.Bundle;

/** Two-field projection of the provider's existing preferences. No second store or cache. */
final class VisualSettings {
    static final String METHOD_GET = "get_visual_config";
    static final String METHOD_SET = "set_visual_config";
    private static final String LEGACY_INK_STYLE = "ink_shimmer";

    private VisualSettings() {}

    static boolean hasFields(Bundle delta) {
        return delta.containsKey(Config.KEY_GLOW_STYLE) || delta.containsKey(Config.KEY_INK_SHIMMER);
    }

    /** The narrow setter never accepts a full configuration, an empty delta or wrong types. */
    static boolean validDelta(Bundle delta) {
        if (delta == null || delta.isEmpty()) return false;
        for (String key : delta.keySet()) {
            if (Config.KEY_GLOW_STYLE.equals(key) && delta.get(key) instanceof String) continue;
            if (Config.KEY_INK_SHIMMER.equals(key) && delta.get(key) instanceof Boolean) continue;
            return false;
        }
        return true;
    }

    static void readInto(SharedPreferences prefs, Bundle out) {
        String raw = prefs.getString(Config.KEY_GLOW_STYLE, Config.DEFAULT_GLOW_STYLE);
        out.putString(Config.KEY_GLOW_STYLE, Config.sanitizeGlowStyle(raw));
        out.putBoolean(Config.KEY_INK_SHIMMER,
                prefs.getBoolean(Config.KEY_INK_SHIMMER, LEGACY_INK_STYLE.equals(raw)));
    }

    /** Stage into the caller's editor so mixed legacy set_config requests still commit once. */
    static void stage(SharedPreferences prefs, SharedPreferences.Editor editor, Bundle delta) {
        if (delta.containsKey(Config.KEY_INK_SHIMMER)) {
            editor.putBoolean(Config.KEY_INK_SHIMMER, delta.getBoolean(Config.KEY_INK_SHIMMER));
        } else if (delta.containsKey(Config.KEY_GLOW_STYLE) && !prefs.contains(Config.KEY_INK_SHIMMER)
                && LEGACY_INK_STYLE.equals(prefs.getString(Config.KEY_GLOW_STYLE, null))) {
            // Replacing the old combined value must not silently disable the independent ink option.
            editor.putBoolean(Config.KEY_INK_SHIMMER, true);
        }
        if (delta.containsKey(Config.KEY_GLOW_STYLE)) {
            editor.putString(Config.KEY_GLOW_STYLE,
                    Config.sanitizeGlowStyle(delta.getString(Config.KEY_GLOW_STYLE)));
        }
    }
}
