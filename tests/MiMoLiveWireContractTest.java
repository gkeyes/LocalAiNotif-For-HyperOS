package io.github.internetbugs.localainotif;

/** MiMo receives one complete user message; nothing is re-framed or re-wrapped by the queue path. */
public final class MiMoLiveWireContractTest {
    private static int assertions;

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
        assertions++;
    }

    public static void main(String[] args) {
        require(MiMoProtocol.LIVE_WIRE_SYSTEM.isEmpty(), "empty system is the raw-forward sentinel");

        String text = "完整模板文本\n<notif>\n正文\n</notif>\n摘要：";
        MiMoWorker.GenerationOptions options = new MiMoWorker.GenerationOptions(0.18d, 72, false, "");
        MiMoWorker.MessagePlan plan = MiMoWorker.buildClaimMessagePlan("req-recap-1", text, options);
        require("user".equals(plan.role), "only a user message is sent");
        require(text.equals(plan.content), "the rendered template is forwarded byte for byte");
        require(!plan.content.contains("【系统规则】") && !plan.content.contains("【用户任务】"),
                "no module-side framing is added");

        String first = MiMoBroker.liveRowId("stable", 1);
        require(first.equals(MiMoBroker.liveRowId("stable", 1)), "same revision joins its row");
        require(!first.equals(MiMoBroker.liveRowId("stable", 2)), "saving a new revision uses a new row");
        require(first.startsWith(MiMoProtocol.LIVE_ROW_PREFIX), "live rows keep their private prefix");

        for (LivePrompts.Entry entry : LivePrompts.entries()) {
            String builtin = entry.builtin(LivePrompts.Profile.LOCAL);
            require(!builtin.contains("【系统规则】") && !builtin.contains("MiMo兼容约束"),
                    entry.id + " has no legacy wrapper");
            require(!builtin.contains("/no_think"), entry.id + " leaves thinking-off to transport");
        }

        System.out.println("MiMoLiveWireContractTest OK assertions=" + assertions);
    }
}
