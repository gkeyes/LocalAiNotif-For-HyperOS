package io.github.internetbugs.localainotif;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** Process-local authorization, deadlines and connection budget. No notification data is persisted. */
final class OnlineRouter {
    private static final int CLASSIFY_MS = 3_000, SUMMARY_MS = 8_000;
    private static final int COOLDOWN_MS = 60_000;

    private final LongSupplier clock;
    private final Supplier<OnlineClient> clients;
    private final OnlineStore.Secrets secrets;
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(0, 3, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), task -> {
                Thread worker = new Thread(task, "LocalAiNotif-online");
                worker.setDaemon(true);
                return worker;
            });
    private final Map<OnlineClient, FutureTask<Response>> pending = new HashMap<>();
    private volatile OnlineStore.Settings settings;
    private int failures;
    private long resumeAt;
    private volatile String last = "暂无调用记录";

    OnlineRouter(OnlineStore.Settings settings, OnlineStore.Secrets secrets,
                 LongSupplier clock, Supplier<OnlineClient> clients) {
        this.settings = settings;
        this.secrets = secrets;
        this.clock = clock;
        this.clients = clients;
    }

    OnlineStore.Settings settings() { return settings; }
    String last() { return last; }

    synchronized void replace(OnlineStore.Settings next) {
        if (settings == next) return;
        settings = next;
        failures = 0;
        resumeAt = 0;
        last = "暂无调用记录";
        pending.forEach((client, work) -> {
            client.cancel();
            work.cancel(true);
        });
        pending.clear();
    }

    /** One per provider invocation, including all classification chunks and any recap compression. */
    final class Session {
        private final OnlineStore.Settings snapshot = settings;
        private final long[] posted;
        private final long deadline;
        private final boolean sensitiveSource;
        private final String sessionId = OnlineClient.newSessionId();
        private String failure;

        Session(long authorizedRevision, long[] posted, boolean classification, boolean sensitiveSource) {
            this.posted = snapshot.enabled() && snapshot.revision() == authorizedRevision ? posted : null;
            this.sensitiveSource = sensitiveSource;
            deadline = clock.getAsLong() + (classification ? CLASSIFY_MS : SUMMARY_MS);
        }

        long receipt() {
            // Edits to a disabled API's draft settings leave ongoing local jobs untouched.
            long revision = snapshot.routeVersion();
            return revision == settings.routeVersion() ? revision : -1;
        }

        boolean eligible(int index, String... fields) {
            if (posted == null || index < 0 || index >= posted.length || posted[index] <= snapshot.since()
                    || snapshot != settings || failure != null) return false;
            if (snapshot.sensitiveLocal() && (sensitiveSource || SensitiveNotification.matches(fields))) {
                note(snapshot, "敏感通知，仅本地处理");
                return false;
            }
            return true;
        }

        boolean group(String app, List<String> titles, List<String> messages) {
            if (posted == null || posted.length != messages.size() || titles.size() != messages.size()) return false;
            for (int i = 0; i < messages.size(); i++) {
                if (!eligible(i, app, titles.get(i), messages.get(i))) return false;
            }
            return !messages.isEmpty();
        }

        TextGenerator generator(double temperature) {
            return (system, user, tokens) -> {
                if (failure != null || posted == null || snapshot != settings) return "";
                Response response = request(snapshot, user, tokens, temperature, deadline, false, sessionId);
                failure = response.error;
                return response.text;
            };
        }

        /** Only the caller knows whether a 200 response passed its task's content checks. */
        boolean accepted(boolean valid) {
            if (snapshot != settings) return false;
            if (failure == null && !valid) failure = "invalid";
            if (failure != null) {
                note(snapshot, reason(failure) + "，转本地处理");
                return false;
            }
            note(snapshot, "在线推理成功");
            return true;
        }
    }

    /** Synthetic notification round trip; contains no real notification or credential. */
    record TestReport(boolean ok, String status, String request, String reasoning,
                      String answer, long elapsedMs) {}

    TestReport test(OnlineStore.Settings snapshot) {
        if (!snapshot.configured()) {
            return new TestReport(false, "请先填写地址、模型名称和密钥", "", "", "", 0);
        }
        long started = clock.getAsLong();
        String items = "id:1 | 包名:com.example.test | 通道:测试\n"
                + "标题:测试通知\n内容:今晚 8 点在三楼开会，请提前十分钟到达。\n";
        String prompt = TextGenerator.Target.ONLINE.message(LivePrompts.defaults(),
                TaskPromptDefaults.CLASSIFY_BATCH, "count", "1", "items", items);
        Response reply = request(snapshot, prompt, 512, 0,
                started + SUMMARY_MS, true, OnlineClient.newSessionId());
        String error = snapshot == settings ? reply.error : "cancelled";
        note(snapshot, error == null ? "测试连接成功" : "测试失败：" + reason(error));
        return new TestReport(error == null, error == null ? "成功" : reason(error),
                reply.request, reply.reasoning, reply.text, clock.getAsLong() - started);
    }

    private synchronized void note(OnlineStore.Settings snapshot, String message) {
        if (snapshot == settings && snapshot.configured()) last = message;
    }

    private static String reason(String code) {
        return switch (code) {
            case "auth" -> "鉴权失败，请检查密钥";
            case "entitlement" -> "无此模型或订阅权限";
            case "session" -> "服务未接受会话标识";
            case "rejected" -> "模型拒绝了请求参数";
            case "truncated" -> "在线返回被截断";
            case "empty" -> "在线返回为空";
            case "format" -> "在线返回格式不符";
            case "rate" -> "请求受限或额度不足";
            case "server" -> "服务暂不可用";
            case "network" -> "网络连接失败";
            case "timeout" -> "在线请求超时";
            case "busy" -> "在线请求繁忙";
            case "cooldown" -> "在线服务冷却中";
            case "config" -> "配置或密钥不可用";
            case "cancelled" -> "配置已变更或请求已取消";
            default -> "在线结果无效";
        };
    }

    private record Response(String text, String error, String request, String reasoning) {
        static Response failed(String code) { return new Response("", code, "", ""); }
    }

    private Response request(OnlineStore.Settings snapshot, String prompt, int tokens, double temperature,
                             long deadline, boolean test, String sessionId) {
        OnlineClient client = clients.get();
        FutureTask<Response> work = new FutureTask<>(() -> {
            String key;
            try { key = secrets.open(snapshot.url(), snapshot.sealed()); }
            catch (Exception e) { return Response.failed("config"); }
            long remaining = deadline - clock.getAsLong();
            if (remaining <= 0) return Response.failed("timeout");
            if (settings != snapshot || Thread.currentThread().isInterrupted()) return Response.failed("cancelled");
            try {
                OnlineClient.Probe probe = client.probe(snapshot.url(), snapshot.model(), key, prompt, tokens,
                        temperature, (int) remaining, sessionId, snapshot.effort());
                return new Response(probe.answer(), probe.failure(), probe.request(), probe.reasoning());
            } catch (RuntimeException failure) { return Response.failed("invalid"); }
        });
        synchronized (this) {
            if (settings != snapshot || (!test && !snapshot.enabled())) return Response.failed("cancelled");
            long now = clock.getAsLong();
            if (deadline <= now) return Response.failed("timeout");
            if (!test && now < resumeAt) return Response.failed(resumeAt == Long.MAX_VALUE ? "auth" : "cooldown");
            try { workers.execute(work); }
            catch (RejectedExecutionException full) { return Response.failed("busy"); }
            pending.put(client, work);
            if (!test && resumeAt != 0) resumeAt = now + COOLDOWN_MS; // one recovery probe
        }
        Response response;
        try {
            response = work.get(Math.max(0L, deadline - clock.getAsLong()), TimeUnit.MILLISECONDS);
            if (clock.getAsLong() >= deadline) response = Response.failed("timeout");
        } catch (TimeoutException e) {
            response = Response.failed("timeout");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            response = Response.failed("cancelled");
        } catch (CancellationException | ExecutionException e) {
            response = Response.failed("cancelled");
        } finally {
            if (!work.isDone()) {
                client.cancel();
                work.cancel(true);
            }
            synchronized (this) { pending.remove(client); }
        }
        synchronized (this) {
            if (settings != snapshot) return Response.failed("cancelled");
            String code = response.error;
            if (code == null) {
                if (test || resumeAt != Long.MAX_VALUE) { failures = 0; resumeAt = 0; }
            } else if (code.equals("auth")) {
                resumeAt = Long.MAX_VALUE;
            } else if (resumeAt != Long.MAX_VALUE) {
                if (code.equals("rate")) {
                    resumeAt = clock.getAsLong() + COOLDOWN_MS;
                } else if (code.equals("timeout") || code.equals("network") || code.equals("server")) {
                    if (++failures >= 3) resumeAt = clock.getAsLong() + COOLDOWN_MS;
                } else if (code.equals("invalid")) {
                    failures = 0;
                }
            }
        }
        return response;
    }
}
