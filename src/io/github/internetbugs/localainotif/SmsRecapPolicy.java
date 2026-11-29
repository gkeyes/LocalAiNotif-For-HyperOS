package io.github.internetbugs.localainotif;

import android.app.Notification;
import android.os.Bundle;
import android.service.notification.StatusBarNotification;

import org.json.JSONException;
import org.json.JSONObject;

/** The SMS exception applies to single recaps only, never to priority or group eligibility. */
final class SmsRecapPolicy {
    static final String SMS_PACKAGE = "com.android.mms";
    private static final String NATIVE_SMS_RECEIVER = "com.android.mms.ai.MmsLLMReceiver";
    private static final int FLAG_COMPLETE_LLM = 0x10000000;

    private SmsRecapPolicy() {}

    static boolean allowModuleRecap(String pkg, int flags, boolean compat, boolean nativeSelected) {
        if (!SMS_PACKAGE.equals(pkg)) return PriorityNotification.isEligibleFlags(flags);
        if ((flags & FLAG_COMPLETE_LLM) != 0 || nativeSelected) return false;
        // This is a local eligibility check only. Keep the actual Notification.flags intact.
        int recapFlags = compat ? flags & ~PriorityNotification.FLAG_SKIP_LLM : flags;
        return PriorityNotification.isEligibleFlags(recapFlags);
    }

    static boolean nativeCandidate(String pkg, int flags) {
        return SMS_PACKAGE.equals(pkg) && (flags & FLAG_COMPLETE_LLM) == 0
                && PriorityNotification.isEligibleFlags(flags);
    }

    static boolean preferNative(Boolean compat, boolean nativeEnabled, boolean inNativeAllowList) {
        // Until our saved config has arrived, do not hand the post to a second backend.
        return Boolean.FALSE.equals(compat) && nativeEnabled && inNativeAllowList;
    }

    static boolean nativePayloadMatches(String callback, boolean hasMessageId,
            boolean hasMessageType, boolean hasMessageCategory, int plainTextLength) {
        return NATIVE_SMS_RECEIVER.equals(callback) && hasMessageId && hasMessageType
                && hasMessageCategory && plainTextLength > 36;
    }

    /** Only pass through real opt-in metadata already attached by the ROM's SMS app. */
    static boolean isNativeRequest(StatusBarNotification item) {
        if (item == null || !SMS_PACKAGE.equals(item.getPackageName())) return false;
        Notification notification = item.getNotification();
        if (!nativeCandidate(item.getPackageName(), notification.flags)) return false;
        Bundle extras = notification.extras;
        if (extras == null) return false;
        try {
            CharSequence info = extras.getCharSequence(Notification.EXTRA_INFO_TEXT);
            String text = extras.getString(Notification.EXTRA_TEXT);
            if (info == null || text == null || text.length() <= 36) return false;
            JSONObject descriptor = new JSONObject(info.toString());
            return nativePayloadMatches(descriptor.optString("mmsReceiver", ""),
                    descriptor.has("msgId") && !descriptor.isNull("msgId"),
                    descriptor.has("msgType") && !descriptor.isNull("msgType"),
                    descriptor.has("msgCategory") && !descriptor.isNull("msgCategory"), text.length());
        } catch (JSONException | RuntimeException ignored) {
            return false;
        }
    }
}
