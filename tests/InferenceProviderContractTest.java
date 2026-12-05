package io.github.internetbugs.localainotif;

/** Pure-JVM regression tests for summary/recap guardrails that do not call Android APIs. */
public final class InferenceProviderContractTest {
    private static int assertions;

    private static void require(String name, boolean condition) {
        assertions++;
        if (!condition) throw new AssertionError(name);
        System.out.println("PASS " + name);
    }

    public static void main(String[] args) {
        if (Config.KEY_INFERENCE_BACKEND.equals(Config.KEY_MNN_BACKEND)
                || !Config.isMimoBackend(null)
                || Config.isMimoBackend("mnn")
                || !Config.BACKEND_AUTO.equals(Config.sanitizeMnnBackend("mimo"))
                || !Config.BACKEND_HEXAGON.equals(Config.sanitizeMnnBackend("hexagon"))) {
            throw new AssertionError("Personal engine and MNN hardware preferences must be independent");
        }

        require("only the exact local MiMo backend supports the thinking experiment",
                Config.mimoThinkingEligible("mimo") && !Config.mimoThinkingEligible("mnn")
                && !Config.mimoThinkingEligible(null) && !Config.mimoThinkingEligible("remote-mimo")
                && !Config.mimoThinkingEligible("unknown"));
        String probe = "private-notification-id-group-think";
        String missing = MiMoProbeLog.terminal(probe, null, null, null, null, null, true);
        require("old worker is unreported, not zero or confirmed", missing.contains("evidence=unreported")
                && missing.contains("reasoning_tokens=not_reported") && missing.endsWith("无法判断"));
        require("only measured nonempty thinking is confirmed",
                MiMoProbeLog.terminal(probe, "paired_nonempty", null, null, null, null, true).endsWith("已观察到非空思考段"));
        require("empty frame and measured engine time do not establish thinking",
                MiMoProbeLog.terminal(probe, "paired_empty", "present_empty", null, 0L, 932L, true).endsWith("无法判断"));
        require("reported zero/positive tokens are distinct from missing",
                MiMoProbeLog.terminal(probe, "unmarked", null, 0, null, null, true).endsWith("计数为0")
                && MiMoProbeLog.terminal(probe, "unmarked", null, 14, null, null, true).endsWith("正数思考计数"));
        String invalid = MiMoProbeLog.terminal(probe, "PRIVATE", "PRIVATE", 999999, "PRIVATE", -1L, false);
        require("never relay raw labels, ID or unbounded counts", !invalid.contains(probe) && !invalid.contains("PRIVATE")
                && invalid.contains("reasoning_tokens=not_reported") && invalid.endsWith("无法判断"));
        require("only aliases correlate events", invalid.contains("sample=" + MiMoProbeLog.sample(probe)));
        MiMoComparison timings = new MiMoComparison();
        require("no private timing history at startup", timings.display().isEmpty());
        timings.reply(MiMoComparison.Kind.GROUP, true, 5100);
        timings.reply(MiMoComparison.Kind.RECAP, false, 3100);
        require("do not compare different task types", timings.display().contains("关 3.1 秒；开 暂无"));
        timings.reply(MiMoComparison.Kind.GROUP, false, 2300);
        timings.reply(null, false, 1000);
        require("new group reply pairs only its own on/off timings, excludes classification",
                timings.display().contains("组摘要，含排队）：关 2.3 秒；开 5.1 秒"));
        require("short IPC logs are unchanged", "hello".equals(DiagnosticLog.ipcTail("hello")));
        String marker = "... (truncated) ...\n";
        String large = "a".repeat(1000 + marker.length() - 1) + "😀"
                + "z".repeat(32 * 1024 - marker.length() - 1);
        String tail = DiagnosticLog.ipcTail(large);
        require("large IPC logs keep a bounded tail without splitting a surrogate pair",
                tail.length() <= 32 * 1024 && tail.startsWith(marker + "z") && tail.endsWith("zzz"));

        var senders = java.util.List.of("银行", "银行");
        for (var pair : java.util.List.of(
                java.util.List.of("到账1.23元", "到账123元"),
                java.util.List.of("变动+100元", "变动-100元"),
                java.util.List.of("验证码0123", "验证码123"),
                java.util.List.of("来过啦", "来过啦，点击查看详情"),
                java.util.List.of("甲".repeat(130) + "A", "甲".repeat(130) + "B"))) {
            require("different full bodies remain separate", GroupRepeats.count(pair, senders, 8) == null);
        }
        var same = java.util.List.of("来过啦", "来过啦");
        require("different or unknown senders remain separate",
                GroupRepeats.count(same, java.util.List.of("甲", "乙"), 8) == null
                && GroupRepeats.count(same, java.util.List.of("", ""), 8) == null);
        var bodies = java.util.List.of("甲消息", "甲消息", "乙消息", "甲消息");
        var titles = java.util.List.of("甲", "甲", "乙", "甲");
        int[] counts = GroupRepeats.count(bodies, titles, 3);
        require("count only the window and retain latest position",
                java.util.Arrays.equals(counts, new int[]{0, 1, 2}));
        String merged = InferenceProvider.buildGroupUserPrompt("应用", 4, bodies, titles,
                GroupRepeats.count(bodies, titles, 8));
        require("both backend prompts retain repeat count",
                merged.contains("2. 甲（相同提醒共3条）")
                && MiMoWorker.compactSummaryTask(merged).contains("2. 甲（相同提醒共3条）"));
        require("disabled mode preserves all rows",
                InferenceProvider.buildGroupUserPrompt("应用", 4, bodies, titles, null).contains("4. 甲: 甲消息"));
        String title = "登录验证更新";
        String body = "旧验证码123456已失效，新验证码839201，10分钟内有效，请使用新验证码完成登录。";
        require("latest verification code is accepted",
                "新验证码839201，10分钟内有效。".equals(
                        InferenceProvider.finalizeRecap("新验证码839201，10分钟内有效。", title, body)));
        require("obsolete code cannot replace the active code",
                InferenceProvider.finalizeRecap("旧验证码123456已失效。", title, body).isEmpty());
        require("mutated active code is rejected",
                InferenceProvider.finalizeRecap("新验证码839202，10分钟内有效。", title, body).isEmpty());

        String activeOnly = "登录验证码483921，5分钟内有效，请勿泄露。";
        require("active-only source still requires its code",
                InferenceProvider.finalizeRecap("验证码5分钟内有效。", "登录验证码", activeOnly).isEmpty());
        require("active-only code remains accepted",
                !InferenceProvider.finalizeRecap("验证码483921，5分钟内有效。", "登录验证码", activeOnly)
                        .isEmpty());

        String overflowing = "国内重点新闻：非遗保护、物流增长、神舟交接、智慧农业、高交会成交。";
        String clipped = InferenceProvider.clipNatural(overflowing, 62);
        require("recap clipping uses the ideographic list delimiter",
                InferenceProvider.displayUnits(clipped) <= 62
                        && !clipped.endsWith("…")
                        && !InferenceProvider.finalizeRecap(clipped, "元宝",
                        "国内重点新闻包括非遗保护、物流增长、神舟交接、智慧农业和高交会成交。")
                        .isEmpty());

        System.out.println("OK assertions=" + assertions);
    }
}
