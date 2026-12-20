package io.github.internetbugs.localainotif;

import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.json.JSONObject;

import static io.github.internetbugs.localainotif.OnlineClientContractTest.*;

/** Production routing, rendering, parsing and cancellation with an in-memory connection factory. */
public final class OnlineRouterContractTest {
    private static final String URL = "https://gateway.invalid/v1/chat/completions";
    private static final String SINGLE = "事项提醒正文";
    private static final String LONG = "为便于大家参加本周例会，原定周一上午在西楼举办的会议将移至东楼，请提前十分钟到达，会前请准备好讨论提纲。";
    private static final LivePrompts.Templates LOCAL = new LivePrompts.Templates(LivePrompts.Profile.LOCAL, 7, Map.of(
            TaskPromptDefaults.CLASSIFY_BATCH, "本地分类|{{count}}|{{items}}",
            TaskPromptDefaults.SINGLE_SHORT, "本地单条|{{app}}|{{title}}|{{body}}",
            TaskPromptDefaults.RECAP_FIRST, "本地首次|{{app}}|{{title}}|{{body}}",
            TaskPromptDefaults.RECAP_RETRY, "本地压缩|{{app}}|{{title}}|{{body}}",
            TaskPromptDefaults.GROUP_SHORT, "本地短组|{{items}}",
            TaskPromptDefaults.GROUP_LONG, "本地长组|{{window}}|{{items}}"));
    private static final LivePrompts.Templates ONLINE = new LivePrompts.Templates(LivePrompts.Profile.ONLINE, 14, Map.of(
            TaskPromptDefaults.CLASSIFY_BATCH, "分类验证码示例|{{count}}|{{items}}",
            TaskPromptDefaults.SINGLE_SHORT, "单条|{{app}}|{{title}}|{{body}}",
            TaskPromptDefaults.RECAP_FIRST, "首次|{{app}}|{{title}}|{{body}}",
            TaskPromptDefaults.RECAP_RETRY, "压缩|{{app}}|{{title}}|{{body}}",
            TaskPromptDefaults.GROUP_SHORT, "短组|{{items}}",
            TaskPromptDefaults.GROUP_LONG, "长组|{{window}}|{{items}}"));
    private static final LivePrompts.Snapshot PROMPTS = new LivePrompts.Snapshot(LOCAL, ONLINE);
    private static int checks;
    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
        checks++;
    }

    private static class Fixture implements OnlineStore.Secrets {
        final AtomicLong now = new AtomicLong(100);
        final ConcurrentLinkedQueue<FakeConnection> next = new ConcurrentLinkedQueue<>();
        final AtomicInteger requests = new AtomicInteger(), locals = new AtomicInteger();
        final OnlineRouter router = new OnlineRouter(settings(1, true, true), this, now::get,
                () -> new OnlineClient(endpoint -> {
                    requests.incrementAndGet();
                    FakeConnection connection = next.poll();
                    if (connection == null) throw new IOException("simulated offline");
                    return connection;
                }));
        boolean locked;
        @Override public String open(String url, String sealed) throws Exception {
            if (locked) throw new IOException("mock-sensitive-value");
            return "fixture-key";
        }
        @Override public String seal(String url, String key) { throw new AssertionError(); }
        OnlineStore.Settings settings(int revision, boolean enabled, boolean protect) {
            return new OnlineStore.Settings(revision, enabled ? 100 : 0, enabled, protect, URL, "fixture", "sealed",
                    OnlineStore.Effort.OFF);
        }
        OnlineRouter.Session task(boolean classify, long... times) {
            return router.new Session(router.settings().routeVersion(), times, classify, false);
        }
        FakeConnection enqueue(int code, String answer) throws Exception {
            FakeConnection mock = fake(code, reply("stop", answer));
            next.add(mock);
            return mock;
        }
        String single(boolean mimo, boolean ready, String body) {
            var route = task(false, 201);
            return InferenceProvider.routedSummary(route.eligible(0, "应用", "标题", body) ? route : null, 0.1,
                    () -> {
                        locals.incrementAndGet();
                        if (!ready) return null;
                        return (sys, text, tokens) -> {
                            check(sys.isEmpty() && text.startsWith("本地单条|应用|标题|")
                                    && text.endsWith("/no_think") != mimo, "selected local template and framing");
                            return body.equals("取件码 1234") ? "本地取件码 1234" : "本地答案";
                        };
                    }, mimo, (gen, target) -> InferenceProvider.generateSingle(gen, "应用", "标题", body, PROMPTS, target));
        }
    }

    private static String user(FakeConnection mock) throws Exception {
        var messages = new JSONObject(mock.output.toString(StandardCharsets.UTF_8)).getJSONArray("messages");
        JSONObject first = messages.getJSONObject(0);
        String content = first.getString("content");
        check(messages.length() == 1 && first.getString("role").equals("user") && !content.contains("/no_think")
                        && !content.contains("本地"), "online must be one user message without any local-only markers");
        return content;
    }

    public static void main(String[] args) throws Exception {
        switchesAndFallback();
        classification();
        summaries();
        profileFallback();
        openCodeSession();
        invalidOnlineExpansion();
        cooldownAndTests();
        cancellationAndBudget();
        saturationAndTimeout();
        System.out.println("PASS online-first routing, fallback and privacy checks=" + checks);
    }

    private static void switchesAndFallback() throws Exception {
        Fixture f = new Fixture();
        FakeConnection ok = f.enqueue(200, "在线答案");
        check("✨在线答案".equals(f.single(false, false, SINGLE)) && f.locals.get() == 0, "success without local");
        check(user(ok).equals("单条|应用|标题|" + SINGLE), "only the online single template");
        check("✨本地取件码 1234".equals(f.single(true, true, "取件码 1234")) && f.requests.get() == 1 && f.locals.get() == 1, "sensitive local");
        check(f.single(false, false, "取件码 1234") == null && f.requests.get() == 1, "no widening without local");
        f.router.replace(f.settings(2, true, false));
        FakeConnection allowed = f.enqueue(200, "取件码 1234");
        check("✨取件码 1234".equals(f.single(true, false, "取件码 1234")) && user(allowed).contains("1234"), "explicit all");
        f.router.replace(f.settings(3, false, false));
        check("✨本地答案".equals(f.single(true, true, SINGLE)) && f.requests.get() == 2, "off always local");
        for (int status : new int[]{200, 302, 401, 403, 429, 503, -1}) {
            f.router.replace(f.settings(7, true, false));
            if (status > 0) f.enqueue(status, "");
            int before = f.requests.get();
            check("✨本地答案".equals(f.single(status % 2 == 0, true, SINGLE)), "fallback " + status);
            check(f.requests.get() == before + 1 && f.router.last().contains("本地"), "no re-send " + status);
        }
        f.router.replace(f.settings(8, true, false));
        f.enqueue(200, "验证码 1234");
        int sent = f.requests.get();
        check("✨本地取件码 1234".equals(f.single(false, true, "取件码 1234"))
                && f.requests.get() == sent + 1, "wrong online code purpose falls back once");
        f.locked = true;
        int before = f.requests.get();
        check(f.single(false, false, SINGLE) == null && f.requests.get() == before
                && !f.router.last().contains("mock-sensitive"), "keystore failure remains offline");
    }

    private static void classification() throws Exception {
        Fixture f = new Fixture();
        FakeConnection mock = f.enqueue(200, """
                {"items":[{"id":3,"class":"noise","vip":false},{"id":"1","class":"important","vip":true},
                          {"id":2,"class":"normal","vip":true}]}""");
        AtomicReference<String> local = new AtomicReference<>();
        var session = f.task(true, 0, 201, 202, 203, 204, 205);
        String[][] rows = Classifier.routed(session, 1, 0.1, mask -> {
            check(mask == 0b10101, "only sensitive and invalid rows go local");
            return (sys, text, tokens) -> {
                local.set(text);
                return """
                    {"items":[{"id":1,"class":"important","vip":false},{"id":2,"class":"normal","vip":false},
                              {"id":3,"class":"important","vip":true}]}""";
            };
        }, List.of("付款", "普通", "摘要", "商场", "私密"),
                List.of("验证码 992812", "A-body", "B-body", "C-body", "D-hidden"),
                List.of("secret1", "p2", "p3", "p4", "secret2"),
                List.of("private-channel", "c2", "c3", "c4", "otp"), PROMPTS, false);
        String wire = user(mock);
        check(wire.startsWith("分类验证码示例|3|") && wire.contains("A-body") && wire.contains("B-body") && wire.contains("C-body"),
                "inspect inputs not the template, compact authorized rows");
        check(!wire.contains("992812") && !wire.contains("D-hidden") && !wire.contains("secret")
                && !wire.contains("private-channel") && !wire.contains("私密"), "sensitive fields never included");
        check(local.get().startsWith("本地分类|3|") && local.get().endsWith("/no_think"), "MNN supplement has its own prompt");
        check(local.get().contains("992812") && local.get().contains("B-body") && local.get().contains("D-hidden")
                && !local.get().contains("A-body") && !local.get().contains("C-body"), "no second generation of valid ids");
        check(new JSONObject(mock.output.toString(StandardCharsets.UTF_8)).getInt("max_tokens") > 160,
                "reasoning models get online headroom");
        check(rows[0][1].equals("false") && rows[1][1].equals("true") && rows[2][0].equals("normal")
                && rows[3][0].equals("noise") && rows[4][1].equals("true"), "merged in original order");
        f.enqueue(200, "```json\n{\"items\":[{\"id\":1,\"class\":\"important\",\"vip\":true}]}\n```");
        String[][] fenced = Classifier.routed(f.task(true, 211), 0, 0.1,
                mask -> {throw new AssertionError("loaded local");}, List.of("a"), List.of("b"),
                List.of("c"), null, PROMPTS, true);
        check("true".equals(fenced[0][1]), "one fenced JSON object is accepted online");
        String one = "{\"id\":1,\"class\":\"important\",\"vip\":true}";
        f.enqueue(200, "{\"items\":[" + one + "]}");
        String[][] complete = Classifier.routed(f.task(true, 211), 0, 0.1, mask -> {throw new AssertionError("loaded local");},
                List.of("a"), List.of("b"), List.of("c"), null, PROMPTS, true);
        check("true".equals(complete[0][1]), "no local on complete success");
        for (String invalid : List.of("no response", "[{\"items\":[" + one + "]}]", "{\"items\":[" + one, "{\"items\":[" + one + "," + one + "]}",
                "{\"items\":[{\"id\":1,\"class\":\"important\"}]}", "[".repeat(200) + "]".repeat(200))) {
            f.enqueue(200, invalid);
            String[][] empty = Classifier.routed(f.task(true, 211), 0, 0.1, mask -> null,
                    List.of("a"), List.of("b"), List.of("c"), null, PROMPTS, true);
            check(empty[0][0] == null && empty[0][1] == null, "no fake class or VIP from invalid JSON");
        }
    }

    private static void summaries() throws Exception {
        Fixture f = new Fixture();
        FakeConnection first = f.enqueue(200, "原定周一上午在西楼举办的会议需要大家参加，现在改到东楼，开会前还需要准备提纲并且请提前十分钟到达");
        FakeConnection second = f.enqueue(200, "周一例会改到东楼，请提前十分钟到达");
        String result = InferenceProvider.onlineRecap(f.task(false, 201), PROMPTS, "日历", "开会", LONG);
        check(result != null && result.contains("周一例会") && f.requests.get() == 2, "one compression pass");
        check(user(first).startsWith("首次|") && user(second).startsWith("压缩|"), "separate custom recap templates");
        f.enqueue(200, "只输出摘要正文");
        check(InferenceProvider.onlineRecap(f.task(false, 201), PROMPTS, "日历", "开会", LONG) == null
                && f.requests.get() == 3, "prompt leak rejected without second online attempt");
        f.enqueue(503, "server data");
        check(InferenceProvider.onlineRecap(f.task(false, 201), PROMPTS, "日历", "开会", LONG) == null
                && f.requests.get() == 4, "HTTP failure does not request compression");
        for (int count : new int[]{2, 4}) {
            List<String> text = List.of("明天上午九点开会", "请携带讨论提纲", "今天晚上有雨", "出门请记得带伞").subList(0, count);
            List<String> titles = List.of("日程", "日程", "天气", "天气").subList(0, count);
            long[] times = new long[count];
            java.util.Arrays.fill(times, 210L);
            var group = f.task(false, times);
            check(group.group("日历", titles, text), "ordinary group eligible");
            FakeConnection mock = f.enqueue(200, count == 2 ? "明早九点开会，请带提纲" : "明早九点开会带提纲；今晚下雨记得带伞");
            String answer = InferenceProvider.routedSummary(group, 0.1, () -> null, false, (gen, target) -> {
                String prompt = InferenceProvider.buildGroupUserPrompt("日历", count, text, titles, null, PROMPTS, target);
                return InferenceProvider.finalizeGroupSummary(gen.generate("", prompt, 100), "日历", count, 2, text, titles);
            });
            check(answer != null && answer.contains("开会") && user(mock).startsWith(count == 2 ? "短组|" : "长组|"), "group task");
        }
        f.enqueue(200, "不符合业务规则");
        String local = InferenceProvider.routedSummary(f.task(false, 210), 0.1, () -> (sys, text, n) -> "valid", true,
                (gen, target) -> "valid".equals(gen.generate("", "mock", 8)) ? "accepted" : null);
        check("accepted".equals(local), "HTTP success must still pass task guard");
    }

    private static void profileFallback() throws Exception {
        for (boolean mimo : new boolean[]{true, false}) {
            var f = new Fixture();
            for (int count : new int[]{3, 4}) {
                List<String> bodies = List.of("甲单已接单", "乙单已接单", "乙单已取货", "乙单已送达").subList(0, count);
                List<String> titles = java.util.Collections.nCopies(count, "同店");
                String expected = count == 3 ? "短组|" : "长组|";
                FakeConnection mock = f.enqueue(503, "");
                var route = f.task(false, java.util.Arrays.copyOf(new long[]{201, 202, 203, 204}, count));
                check(route.group("同店", titles, bodies), "both test groups can attempt online first");
                String got = InferenceProvider.routedSummary(route, 0.1,
                        () -> (sys, user, n) -> {
                            check(user.startsWith("本地" + expected) && user.endsWith("/no_think") != mimo,
                                    "group fallback re-renders the correct local template");
                            return "本地结果";
                        }, mimo, (gen, target) -> gen.generate("", InferenceProvider.buildGroupUserPrompt(
                                "同店", count, bodies, titles, null, PROMPTS, target), 100));
                check("本地结果".equals(got) && user(mock).startsWith(expected), "group failed online then local");
            }
            for (boolean retry : new boolean[]{false, true}) {
                String got = InferenceProvider.generateRecap((sys, user, n) -> user, retry, PROMPTS,
                        TextGenerator.Target.local(mimo), "日历", "开会", LONG);
                check(got.startsWith(retry ? "本地压缩|" : "本地首次|") && got.endsWith("/no_think") != mimo,
                        "both local recap stages honor the selected model");
            }
        }
        Fixture f = new Fixture();
        var session = f.task(false, 201, 202);
        List<String> titles = List.of("订单进度", "退款到账");
        List<String> texts = List.of("普通通知", "已到账18元");
        String got = InferenceProvider.routedSummary(session.group("测试", titles, texts) ? session : null,
                0.1, () -> (sys, user, n) -> user, true, (gen, target) -> gen.generate("",
                        InferenceProvider.buildGroupUserPrompt("测试", 2, texts, titles, null, PROMPTS, target), 100));
        check(got.startsWith("本地短组|") && got.contains("已到账18元") && f.requests.get() == 0,
                "one sensitive item routes the entire group to the local template");
    }

    private static void invalidOnlineExpansion() {
        var oversized = new LivePrompts.Snapshot(LOCAL, new LivePrompts.Templates(LivePrompts.Profile.ONLINE, 1,
                Map.of(TaskPromptDefaults.RECAP_FIRST, "{{app}}{{title}}" + "{{body}}".repeat(40),
                        TaskPromptDefaults.CLASSIFY_BATCH, "{{count}}" + "{{items}}".repeat(300),
                        TaskPromptDefaults.SINGLE_SHORT, "{{app}}{{title}}" + "{{body}}".repeat(40))));
        Fixture f = new Fixture();
        String large = "x".repeat(2100);
        check(InferenceProvider.onlineRecap(f.task(false, 201), oversized, "a", "t", large) == null,
                "oversized recap requests local fallback");
        String single = InferenceProvider.routedSummary(f.task(false, 201), 0.1,
                () -> (sys, user, n) -> user.startsWith("本地单条|") ? "本地结果" : "", true,
                (gen, target) -> InferenceProvider.generateSingle(gen, "a", "t", large, oversized, target));
        check("✨本地结果".equals(single), "oversized online expansion does not disable local single summary");
        String[][] rows = Classifier.routed(f.task(true, 201), 0, 0.1, mask -> (sys, user, n) -> {
            check(user.startsWith("本地分类|1|") && !user.contains("/no_think"), "local MiMo classification");
            return "{\"items\":[{\"id\":1,\"class\":\"normal\",\"vip\":false}]}";
        }, List.of("a"), List.of(large), List.of("p"), null, oversized, true);
        check("normal".equals(rows[0][0]) && f.requests.get() == 0, "invalid expansions never sent");
    }

    private static void openCodeSession() throws Exception {
        Fixture f = new Fixture();
        f.router.replace(new OnlineStore.Settings(1, 100, true, true,
                "https://opencode.ai/inference/go", "fixture", "sealed", OnlineStore.Effort.LOW));
        FakeConnection first = f.enqueue(200, "第一次");
        FakeConnection second = f.enqueue(200, "第二次");
        var task = f.task(false, 201);
        check("第一次".equals(task.generator(0.1).generate("", "one", 10)), "first OpenCode answer");
        check("第二次".equals(task.generator(0.1).generate("", "two", 10)), "second OpenCode answer");
        String session = first.getRequestProperty("x-opencode-session");
        check(session != null && session.matches("nf_[0-9a-f]{32}"), "opaque session id");
        check(session.equals(second.getRequestProperty("x-opencode-session")), "stable within one task");
        check(first.getRequestProperty("User-Agent").startsWith("LocalAiNotif/"), "own user agent");
        check(!new JSONObject(first.output.toString(StandardCharsets.UTF_8)).has("temperature"),
                "official endpoint receives no sampling field");

        f.next.add(fake(403, "{\"error\":{\"type\":\"EntitlementError\",\"message\":\"private provider detail\"}}"));
        var denied = f.task(false, 202);
        check(denied.generator(0.1).generate("", "three", 10).isEmpty() && !denied.accepted(true),
                "entitlement falls back");
        check(f.router.last().contains("订阅权限") && !f.router.last().contains("private"),
                "only the safe reason is shown");

        f.next.add(fake(200, reply("length", "   ")));
        var cut = f.task(false, 203);
        check(cut.generator(0.1).generate("", "four", 10).isEmpty() && !cut.accepted(true),
                "a length-limited answer is not accepted");
        check(f.router.last().contains("截断"), "truncation has its own reason");

        f.enqueue(200, "半句也可用");
        var partial = f.task(false, 204);
        check("半句也可用".equals(partial.generator(0.1).generate("", "five", 10)) && partial.accepted(true),
                "non-blank truncated text is still validated and used");
    }

    private static void cooldownAndTests() throws Exception {
        Fixture f = new Fixture();
        for (int i = 0; i < 3; i++) { f.enqueue(500, ""); f.single(true, false, SINGLE); }
        f.now.addAndGet(59_999);
        f.single(true, false, SINGLE);
        check(f.requests.get() == 3, "no traffic during cooldown");
        f.now.incrementAndGet();
        f.enqueue(200, "已恢复");
        check("✨已恢复".equals(f.single(false, false, SINGLE)), "new task recovers without probing");
        f.enqueue(429, "denied");
        f.single(true, false, SINGLE);
        f.single(true, false, SINGLE);
        check(f.requests.get() == 5, "respect rate limit");
        f.now.addAndGet(60_000);
        f.enqueue(401, "server text");
        f.single(true, false, SINGLE);
        f.now.addAndGet(100_000);
        f.single(true, false, SINGLE);
        check(f.requests.get() == 6 && f.router.last().contains("鉴权"), "auth pause");
        FakeConnection test = f.enqueue(200, "OK");
        OnlineRouter.TestReport report = f.router.test(f.router.settings());
        check(report.ok() && report.answer().equals("OK") && report.reasoning().equals("not an answer")
                && report.request().contains("测试通知") && user(test).contains("测试通知")
                && report.elapsedMs() >= 0, "explicit synthetic notification test with full detail");
        f.enqueue(200, "已恢复");
        check("✨已恢复".equals(f.single(false, false, SINGLE)), "test clears auth pause");
        f.router.replace(f.settings(5, false, true));
        f.enqueue(503, "private server message");
        OnlineRouter.TestReport failed = f.router.test(f.router.settings());
        check(!failed.ok() && !failed.request().isEmpty() && !f.router.last().contains("private")
                && !f.router.settings().enabled(),
                "test failure not hidden by fallback, test does not opt in");
    }

    private static void cancellationAndBudget() throws Exception {
        Fixture f = new Fixture();
        var classify = f.task(true, 201);
        f.now.addAndGet(3000);
        check(classify.generator(0).generate("", "mock", 1).isEmpty() && f.requests.get() == 0, "classification deadline");
        var summary = f.task(false, 201);
        f.now.addAndGet(7900);
        FakeConnection first = f.enqueue(200, "answer");
        check("answer".equals(summary.generator(0).generate("", "mock", 10)) && first.getConnectTimeout() <= 100,
                "consume only remaining summary budget");
        f.now.addAndGet(100);
        check(summary.generator(0).generate("", "compression", 10).isEmpty() && f.requests.get() == 1, "no new budget");
        CountDownLatch inRead = new CountDownLatch(1), release = new CountDownLatch(1);
        f.next.add(blocked(inRead, release));
        var old = f.task(false, 220);
        FutureTask<String> future = new FutureTask<>(() -> old.generator(0).generate("", "mock", 12));
        new Thread(future).start();
        try {
            check(inRead.await(2, TimeUnit.SECONDS), "pending online request");
            f.router.replace(f.settings(2, false, true));
            check(future.get(1, TimeUnit.SECONDS).isEmpty() && !old.accepted(true) && old.receipt() < 0, "cancel late answer on disable");
        } finally { release.countDown(); }
    }

    private static void saturationAndTimeout() throws Exception {
        Fixture f = new Fixture();
        CountDownLatch reading = new CountDownLatch(3), release = new CountDownLatch(1);
        List<FutureTask<String>> tasks = new java.util.ArrayList<>();
        try {
            for (int i = 0; i < 3; i++) {
                f.next.add(blocked(reading, release));
                FutureTask<String> task = new FutureTask<>(() -> f.task(false, 210).generator(0).generate("", "mock", 12));
                tasks.add(task);
                new Thread(task).start();
            }
            check(reading.await(2, TimeUnit.SECONDS), "three bounded workers in use");
            check("✨本地答案".equals(f.single(true, true, SINGLE)) && f.requests.get() == 3,
                    "busy falls back without enqueuing another request");
        } finally { release.countDown(); }
        for (FutureTask<String> task : tasks) check("late".equals(task.get(2, TimeUnit.SECONDS)), "release occupied worker");

        Fixture slow = new Fixture();
        CountDownLatch finish = new CountDownLatch(1);
        try {
            slow.next.add(blocked(new CountDownLatch(1), finish));
            var session = slow.task(false, 210);
            slow.now.addAndGet(7800);
            String value = InferenceProvider.routedSummary(session, 0.1, () -> (sys, text, n) -> "local", false,
                    (gen, target) -> gen.generate("", "mock", 12));
            check("local".equals(value) && slow.router.last().contains("超时"), "timeout cancels wait and keeps local answer");
        } finally { finish.countDown(); }
    }

    private static FakeConnection blocked(CountDownLatch reading, CountDownLatch release) throws Exception {
        return new FakeConnection(new URL(URL), 200, reply("stop", "late").getBytes(StandardCharsets.UTF_8)) {
            @Override public int getResponseCode() {
                reading.countDown();
                try { release.await(3, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
                return 200;
            }
        };
    }
}
