package io.github.internetbugs.localainotif;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Only summary generation uses this scope; priority, promotion and alerts keep their own rules. */
record NativeSummaryScope(Set<String> packages, boolean includeNativeApps) {
    boolean allowsPackage(String pkg) {
        return includeNativeApps || !packages.contains(pkg);
    }

    /** Discard in-flight work for affected apps across a scope change, not unrelated apps. */
    boolean allowsPending(NativeSummaryScope previous, String pkg) {
        return allowsPackage(pkg) && (this == previous
                || (!packages.contains(pkg) && !previous.packages.contains(pkg)));
    }

    boolean allowsRecap(String pkg, int flags) {
        return allowsPackage(pkg) && allowsRecapDisplay(flags, includeNativeApps && packages.contains(pkg));
    }

    static boolean allowsRecapDisplay(int flags, boolean allowSkipCompatibility) {
        // Ignore only the skip bit, and only in our local summary predicate. Never rewrite flags.
        if (allowSkipCompatibility && (flags & GroupSummaryData.AI_FLAG) == 0) {
            flags &= ~PriorityNotification.FLAG_SKIP_LLM;
        }
        return PriorityNotification.isEligibleFlags(flags);
    }

    /** Copy only the package keys, not the ROM's categories or a bundled factory list. */
    static Set<String> copyPackages(Map<?, ?> romMap) {
        Set<String> result = new HashSet<>();
        for (Object key : romMap.keySet()) {
            if (key instanceof String pkg && !pkg.isEmpty()) result.add(pkg);
        }
        return Set.copyOf(result);
    }
}
