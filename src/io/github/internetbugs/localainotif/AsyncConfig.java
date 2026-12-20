package io.github.internetbugs.localainotif;

import android.os.Bundle;
import android.os.Handler;
import android.util.Log;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

/** State is owned by the handler; only the provider query runs on the executor. */
final class AsyncConfig implements Supplier<Bundle> {
    private static final String TAG = "LocalAiNotif";
    private final Handler handler;
    private final Executor executor;
    private final Supplier<Bundle> query;
    private final Runnable updated;
    private Bundle cached = new Bundle();
    private boolean loading;
    private boolean dirty;
    private static final long[] RETRY_DELAYS_MS = {2_000L, 5_000L, 15_000L};
    private int retryIndex;
    private final Runnable retry = this::refresh;
    /** Locally mirrored values that win over provider snapshots until their sync is acknowledged. */
    private final Map<String, Boolean> localOverrides = new HashMap<>();
    private final Map<String, Long> overrideTokens = new HashMap<>();
    private long nextOverrideToken;

    AsyncConfig(Handler handler, Executor executor, Supplier<Bundle> query, Runnable updated) {
        this.handler = handler;
        this.executor = executor;
        this.query = query;
        this.updated = updated;
    }

    @Override
    public Bundle get() {
        return cached;
    }

    /**
     * Updates an entry in the handler-owned snapshot when system_server mirrors state locally.
     * The value also overrides provider snapshots (including queries already in flight) until the
     * returned callback runs; call it from any thread once the provider write has been attempted.
     */
    Runnable putBooleanLocal(String key, boolean value) {
        long token = ++nextOverrideToken;
        cached.putBoolean(key, value);
        localOverrides.put(key, value);
        overrideTokens.put(key, token);
        return () -> handler.post(() -> {
            Long current = overrideTokens.get(key);
            if (current == null || current != token) return;
            overrideTokens.remove(key);
            localOverrides.remove(key);
            // Any query already in flight may have read the provider before our sync committed.
            if (loading) dirty = true;
        });
    }

    void refresh() {
        handler.removeCallbacks(retry);
        if (loading) {
            dirty = true;
            return;
        }
        loading = true;
        executor.execute(() -> {
            Bundle result = null;
            try {
                result = query.get();
            } catch (Exception e) {
                DiagnosticLog.w(TAG, "Failed to refresh configuration", e);
            }
            Bundle value = result;
            handler.post(() -> {
                loading = false;
                if (dirty) {
                    dirty = false;
                    refresh();
                    return;
                }
                if (value == null) {
                    handler.postDelayed(retry, RETRY_DELAYS_MS[retryIndex]);
                    retryIndex = Math.min(retryIndex + 1, RETRY_DELAYS_MS.length - 1);
                    return;
                }
                retryIndex = 0;
                Bundle next = new Bundle(value);
                for (Map.Entry<String, Boolean> local : localOverrides.entrySet()) {
                    next.putBoolean(local.getKey(), local.getValue());
                }
                cached = next;
                updated.run();
            });
        });
    }
}
