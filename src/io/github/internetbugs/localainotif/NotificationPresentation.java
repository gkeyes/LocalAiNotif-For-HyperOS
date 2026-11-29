package io.github.internetbugs.localainotif;

import android.content.Context;
import android.content.Intent;
import android.service.notification.StatusBarNotification;
import android.view.View;
import android.view.ViewTreeObserver;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.function.Function;
import java.util.function.ToLongFunction;

final class NotificationPresentation {
    static final String ACTION = "io.github.internetbugs.localainotif.NOTIFICATIONS_PRESENTED";
    static final String KEYS = "keys";
    static final String TIMES = "post_times";
    static final String GROUPS = "rendered_groups";
    static final String STANDALONE = "";
    private final Map<String, Placement> sent = new HashMap<>();
    private Map<String, Placement> latest = Map.of();
    private final Executor sender = Executors.newSingleThreadExecutor();

    /** null group means the renderer did not report a reliable group for this row. */
    record Placement(long postTime, String groupKey) {
        boolean outsideGroup(String expectedGroup, long expectedTime) {
            return groupKey != null && postTime == expectedTime && !groupKey.equals(expectedGroup);
        }
    }

    /** Remove only rows known to be elsewhere in the current render version. */
    static <T> List<T> shadeGroupChildren(List<T> children, String groupKey,
            ToLongFunction<? super T> postTime, Function<? super T, Placement> rendered) {
        ArrayList<T> attached = new ArrayList<>(children.size());
        for (T child : children) {
            Placement row = rendered.apply(child);
            if (row == null || !row.outsideGroup(groupKey, postTime.applyAsLong(child))) attached.add(child);
        }
        return attached;
    }

    void afterRender(View root, Map<String, Placement> versions) {
        latest = versions;
        sent.keySet().retainAll(versions.keySet());
        if (sent.equals(versions)) return;
        Context context = root.getContext();
        Runnable report = () -> send(context, versions);
        if (!root.isShown() || root.getWindowVisibility() != View.VISIBLE) {
            report.run();
            return;
        }
        ViewTreeObserver observer = root.getViewTreeObserver();
        if (root.isHardwareAccelerated()) {
            observer.registerFrameCommitCallback(report);
        } else {
            observer.addOnDrawListener(new ViewTreeObserver.OnDrawListener() {
                private boolean drawn;

                @Override public void onDraw() {
                    if (drawn) return;
                    drawn = true;
                    root.post(() -> {
                        if (observer.isAlive()) observer.removeOnDrawListener(this);
                        report.run();
                    });
                }
            });
        }
        root.invalidate();
    }

    private void send(Context context, Map<String, Placement> versions) {
        List<String> changed = new ArrayList<>();
        for (Map.Entry<String, Placement> entry : versions.entrySet()) {
            if (entry.getValue().equals(latest.get(entry.getKey()))
                    && !entry.getValue().equals(sent.put(entry.getKey(), entry.getValue()))) {
                changed.add(entry.getKey());
            }
        }
        for (int start = 0; start < changed.size(); start += 64) {
            ArrayList<String> keys = new ArrayList<>(changed.subList(start, Math.min(start + 64, changed.size())));
            long[] times = new long[keys.size()];
            ArrayList<String> groups = new ArrayList<>(keys.size());
            for (int index = 0; index < keys.size(); index++) {
                Placement row = versions.get(keys.get(index));
                times[index] = row.postTime();
                groups.add(row.groupKey());
            }
            Intent receipt = new Intent(ACTION).setPackage("android").addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY)
                    .putStringArrayListExtra(KEYS, keys).putExtra(TIMES, times)
                    .putStringArrayListExtra(GROUPS, groups);
            sender.execute(() -> context.sendBroadcast(receipt));
        }
    }

    static void add(Map<String, Placement> versions, StatusBarNotification notification, String groupKey) {
        if (notification != null) {
            versions.put(notification.getKey(), new Placement(notification.getPostTime(), groupKey));
        }
    }
}
