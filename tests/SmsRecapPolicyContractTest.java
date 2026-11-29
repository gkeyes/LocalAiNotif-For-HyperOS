package io.github.internetbugs.localainotif;

import android.app.Notification;

/** SMS compatibility must not change the shared priority/group eligibility mask. */
public final class SmsRecapPolicyContractTest {
    private static final String SMS = "com.android.mms";
    private static final String AMAP = "com.autonavi.minimap";
    private static final int SKIP_LLM = 0x08000000;
    private static final int COMPLETE_LLM = 0x10000000;
    private static final int AUTO_CANCEL = Notification.FLAG_AUTO_CANCEL;

    private static void check(String label, boolean ok) {
        if (!ok) throw new AssertionError(label);
        System.out.println("PASS " + label);
    }

    public static void main(String[] args) {
        check("SMS compatibility is off on upgrade and first install", !Config.DEFAULT_SMS_RECAP_COMPAT);
        check("SMS with the skip flag still needs the opt-in",
                !SmsRecapPolicy.allowModuleRecap(SMS, AUTO_CANCEL | SKIP_LLM, false, false));
        check("opted-in ordinary long SMS can enter the existing single recap path",
                SmsRecapPolicy.allowModuleRecap(SMS, AUTO_CANCEL | SKIP_LLM, true, false));
        check("unsupported flags are never ignored for other apps",
                !SmsRecapPolicy.allowModuleRecap(AMAP, AUTO_CANCEL | SKIP_LLM, true, false)
                && SmsRecapPolicy.allowModuleRecap(AMAP, AUTO_CANCEL, true, false));
        check("the same SMS is still excluded from original priority and group eligibility",
                !PriorityNotification.isEligibleFlags(AUTO_CANCEL | SKIP_LLM));
        for (int blocked : new int[] {Notification.FLAG_GROUP_SUMMARY, Notification.FLAG_ONGOING_EVENT,
                Notification.FLAG_FOREGROUND_SERVICE, COMPLETE_LLM}) {
            check("compatibility preserves SMS exclusions " + blocked,
                    !SmsRecapPolicy.allowModuleRecap(SMS, SKIP_LLM | blocked, true, false)
                    && !SmsRecapPolicy.nativeCandidate(SMS, blocked));
        }
        check("SMS with no skip flag retains the original module behavior when native is unavailable",
                SmsRecapPolicy.allowModuleRecap(SMS, AUTO_CANCEL, false, false));
        check("a native-selected posting doesn't also get a module recap after toggling",
                !SmsRecapPolicy.allowModuleRecap(SMS, AUTO_CANCEL, false, true)
                && !SmsRecapPolicy.allowModuleRecap(SMS, AUTO_CANCEL, true, true));
        check("native handoff never broadens beyond ordinary stock SMS",
                SmsRecapPolicy.nativeCandidate(SMS, AUTO_CANCEL)
                && !SmsRecapPolicy.nativeCandidate(SMS, AUTO_CANCEL | SKIP_LLM)
                && !SmsRecapPolicy.nativeCandidate(AMAP, AUTO_CANCEL));
        check("native queue requires the saved switch off and genuine ROM enable plus allowlist",
                SmsRecapPolicy.preferNative(false, true, true)
                && !SmsRecapPolicy.preferNative(false, false, true)
                && !SmsRecapPolicy.preferNative(false, true, false)
                && !SmsRecapPolicy.preferNative(true, true, true)
                && !SmsRecapPolicy.preferNative(null, true, true));
        String callback = "com.android.mms.ai.MmsLLMReceiver";
        check("SMS native payload must match the ROM callback and text threshold",
                SmsRecapPolicy.nativePayloadMatches(callback, true, true, true, 37)
                && !SmsRecapPolicy.nativePayloadMatches(callback, true, true, true, 36)
                && !SmsRecapPolicy.nativePayloadMatches(callback, false, true, true, 37)
                && !SmsRecapPolicy.nativePayloadMatches(callback, true, false, true, 37)
                && !SmsRecapPolicy.nativePayloadMatches(callback, true, true, false, 37)
                && !SmsRecapPolicy.nativePayloadMatches("other.callback", true, true, true, 37));
    }
}
