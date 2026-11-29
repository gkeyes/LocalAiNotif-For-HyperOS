package io.github.internetbugs.localainotif;

import android.app.Notification;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

public final class NativeSummaryScopeContractTest {
    private static final String SMS = "com.android.mms";
    private static final String MAPS = "com.autonavi.minimap";
    private static final String OUTSIDE = "example.outside";
    private static final String CLOUD_ADDED = "example.cloud.added";
    private static final int SKIP = 0x08000000;
    private static final int COMPLETE = 0x10000000;
    private static final int NORMAL = Notification.FLAG_AUTO_CANCEL;

    private static void check(String label, boolean ok) {
        if (!ok) throw new AssertionError(label);
        System.out.println("PASS " + label);
    }

    public static void main(String[] args) {
        Map<Object, Object> vendorMap = new HashMap<>();
        vendorMap.put(SMS, "sms-category");
        vendorMap.put(MAPS, "travel-category");
        vendorMap.put(123, "not-a-package");
        vendorMap.put("", "not-a-package");
        Set<String> packages = NativeSummaryScope.copyPackages(vendorMap);
        NativeSummaryScope on = new NativeSummaryScope(packages, true);
        NativeSummaryScope off = new NativeSummaryScope(packages, false);
        check("only ROM package keys become the scope", packages.equals(Set.of(SMS, MAPS)));
        check("the default retains current coverage for ordinary notifications",
                Config.DEFAULT_INCLUDE_NATIVE_SUMMARY_APPS && on.allowsPackage(SMS) && on.allowsPackage(OUTSIDE));
        check("turning off drops all module summaries for exactly the listed apps",
                !off.allowsPackage(SMS) && !off.allowsPackage(MAPS) && off.allowsPackage(OUTSIDE)
                && !off.allowsRecap(MAPS, NORMAL) && off.allowsRecap(OUTSIDE, NORMAL));
        check("opted-in listed apps can have single recaps for ordinary skipped cards",
                on.allowsRecap(SMS, NORMAL | SKIP) && on.allowsRecap(MAPS, NORMAL | SKIP)
                && !off.allowsRecap(SMS, NORMAL | SKIP));
        check("unlisted apps retain the original flag rules on either setting",
                on.allowsRecap(OUTSIDE, NORMAL) && off.allowsRecap(OUTSIDE, NORMAL)
                && !on.allowsRecap(OUTSIDE, NORMAL | SKIP) && !off.allowsRecap(OUTSIDE, NORMAL | SKIP));
        check("classification and original group input flags are unchanged",
                !PriorityNotification.isEligibleFlags(NORMAL | SKIP));
        for (int blocked : new int[] {Notification.FLAG_ONGOING_EVENT,
                Notification.FLAG_FOREGROUND_SERVICE, Notification.FLAG_GROUP_SUMMARY, COMPLETE}) {
            check("skip compatibility keeps other blocking bits " + blocked,
                    !on.allowsRecap(SMS, SKIP | blocked)
                    && !NativeSummaryScope.allowsRecapDisplay(SKIP | blocked, true));
        }
        check("the renderer requires a compatibility marker for skipped recaps",
                NativeSummaryScope.allowsRecapDisplay(NORMAL | SKIP, true)
                && !NativeSummaryScope.allowsRecapDisplay(NORMAL | SKIP, false));
        vendorMap.remove(MAPS);
        vendorMap.put(CLOUD_ADDED, "replacement-category");
        NativeSummaryScope updatedOff = new NativeSummaryScope(NativeSummaryScope.copyPackages(vendorMap), false);
        check("a ROM refresh replaces rather than merges stale packages",
                updatedOff.allowsPackage(MAPS) && !updatedOff.allowsPackage(CLOUD_ADDED)
                && packages.contains(MAPS) && !packages.contains(CLOUD_ADDED));
        check("a missing ROM snapshot does not guess membership or bypass skip",
                new NativeSummaryScope(Set.of(), false).allowsRecap(SMS, NORMAL)
                && !new NativeSummaryScope(Set.of(), true).allowsRecap(SMS, NORMAL | SKIP));
        NativeSummaryScope onAgain = new NativeSummaryScope(packages, true);
        check("queued listed results are discarded on close and across close-then-open",
                !off.allowsPending(on, SMS) && !onAgain.allowsPending(on, SMS)
                && onAgain.allowsPending(onAgain, SMS));
        check("queued work from unrelated unlisted apps survives changes",
                off.allowsPending(on, OUTSIDE) && onAgain.allowsPending(on, OUTSIDE)
                && !updatedOff.allowsPending(off, CLOUD_ADDED));
    }
}
