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

        require("short IPC logs are unchanged", "hello".equals(DiagnosticLog.ipcTail("hello")));
        String marker = "... (truncated) ...\n";
        String large = "a".repeat(1000 + marker.length() - 1) + "😀"
                + "z".repeat(32 * 1024 - marker.length() - 1);
        String tail = DiagnosticLog.ipcTail(large);
        require("large IPC logs keep a bounded tail without splitting a surrogate pair",
                tail.length() <= 32 * 1024 && tail.startsWith(marker + "z") && tail.endsWith("zzz"));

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
