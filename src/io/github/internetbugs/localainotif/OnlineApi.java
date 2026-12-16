package io.github.internetbugs.localainotif;

import android.os.Bundle;
import android.os.SystemClock;

import java.io.IOException;

/** The three private RPCs are owner-only; the scheduler receives only the public projection. */
final class OnlineApi {
    static final String GET = "get_api_config", SET = "set_api_config", TEST = "test_api";
    static final String ENABLED = "api_enabled", AVAILABLE = "api_available", REVISION = "api_revision";
    static final String URL = "api_url", MODEL = "api_model", KEY = "api_key", KEY_SET = "api_key_set";
    static final String SENSITIVE_LOCAL = "api_sensitive_local", CONFIRMED = "api_confirmed";
    static final String LAST = "api_last", LOCAL_AVAILABLE = "api_local_available";
    static final String POSTED = "api_post_times", SENSITIVE_SOURCE = "api_sensitive_source";

    private final OnlineStore store;
    private final OnlineRouter router;

    OnlineApi(OnlineStore store) throws IOException {
        this.store = store;
        this.router = new OnlineRouter(store.read(), store.secrets, SystemClock::elapsedRealtime, OnlineClient::new);
    }

    void project(Bundle out) {
        OnlineStore.Settings s = router.settings();
        out.putBoolean(ENABLED, s.enabled());
        out.putBoolean(AVAILABLE, s.enabled() && s.configured());
        out.putLong(REVISION, s.routeVersion());
    }

    OnlineRouter.Session begin(Bundle input, boolean classification) {
        return router.new Session(input == null ? -1 : input.getLong(REVISION, -1),
                input == null ? null : input.getLongArray(POSTED), classification,
                input != null && input.getBoolean(SENSITIVE_SOURCE));
    }

    Bundle call(String method, Bundle input, Runnable changed) {
        if (TEST.equals(method)) {
            OnlineStore.Settings snapshot = router.settings();
            if (input == null || input.getLong(REVISION, -1) != snapshot.revision())
                return error("配置已变更，请刷新重试");
            String failure = router.test(snapshot);
            return failure == null ? success() : error(failure);
        }
        synchronized (this) {
            OnlineStore.Settings s = router.settings();
            if (SET.equals(method)) {
                if (input == null) return error("缺少配置");
                try {
                    OnlineStore.Settings next = store.save(s, input.getLong(REVISION, -1),
                            input.containsKey(ENABLED) ? input.getBoolean(ENABLED) : null,
                            input.containsKey(SENSITIVE_LOCAL) ? input.getBoolean(SENSITIVE_LOCAL, true) : null,
                            input.getBoolean(CONFIRMED), input.getString(URL), input.getString(MODEL),
                            input.getString(KEY), System.currentTimeMillis());
                    if (s != next) {
                        router.replace(next);
                        s = next;
                        changed.run();
                    }
                } catch (IllegalArgumentException invalid) {
                    return error(invalid.getMessage());
                } catch (IOException | SecurityException failure) { return error("无法保存在线配置"); }
            }
            Bundle out = success();
            out.putLong(REVISION, s.revision());
            out.putBoolean(ENABLED, s.enabled());
            out.putBoolean(SENSITIVE_LOCAL, s.sensitiveLocal());
            out.putString(URL, s.url());
            out.putString(MODEL, s.model());
            out.putBoolean(KEY_SET, !s.sealed().isEmpty());
            out.putString(LAST, router.last());
            return out;
        }
    }

    private static Bundle success() {
        Bundle out = new Bundle();
        out.putString("status", "0");
        return out;
    }

    private static Bundle error(String message) {
        Bundle out = new Bundle();
        out.putString("status", "1");
        out.putString("reason", message);
        return out;
    }
}
