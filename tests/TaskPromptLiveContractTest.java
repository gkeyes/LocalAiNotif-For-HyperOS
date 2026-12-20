package io.github.internetbugs.localainotif;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Two independent six-message catalogs. Validate rendering and guardrails, not model quality. */
public final class TaskPromptLiveContractTest {
    private static int assertions;

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
        assertions++;
    }

    public static void main(String[] args) {
        LivePrompts.Snapshot snapshot = LivePrompts.defaults();
        NotificationLanguage ja = NotificationLanguage.of("明日の会議は午後二時から午後四時に変更になりました。", "日历");
        NotificationLanguage ko = NotificationLanguage.of("내일 회의는 오후 두 시에서 오후 네 시로 변경되었습니다.", "");
        require(ja.accepts("明日の会議が16時に変更") && !ja.accepts("午後2時〜4時に変更"), "Japanese reschedule");
        require(ko.accepts("내일 오후 4시로 변경") && !ko.accepts("내일 팀 회의 14:00~16:00"), "Korean reschedule");
        TextGenerator translated = (sys, user, n) -> "会议时间已调整";
        String source = "The meeting moved to Friday.";
        require(InferenceProvider.generateSingle(translated, "Calendar", "Team", source, snapshot,
                TextGenerator.Target.ONLINE) == null, "builtin preserves source script");
        LivePrompts.Snapshot translation = new LivePrompts.Snapshot(snapshot.local,
                new LivePrompts.Templates(LivePrompts.Profile.ONLINE, 1,
                        Map.of(TaskPromptDefaults.SINGLE_SHORT, "翻译成中文 {{app}} {{title}} {{body}}")));
        require("✨会议时间已调整".equals(InferenceProvider.generateSingle(translated, "Calendar", "Team",
                source, translation, TextGenerator.Target.ONLINE)), "custom translation still works");
        LivePrompts.Templates defaults = snapshot.local;
        List<String> ids = new ArrayList<>();
        for (LivePrompts.Entry entry : LivePrompts.entries()) ids.add(entry.id);
        require(ids.equals(List.of(
                TaskPromptDefaults.RECAP_FIRST, TaskPromptDefaults.RECAP_RETRY,
                TaskPromptDefaults.GROUP_SHORT, TaskPromptDefaults.GROUP_LONG,
                TaskPromptDefaults.SINGLE_SHORT, TaskPromptDefaults.CLASSIFY_BATCH)),
                "catalog is the six standalone templates in order");

        for (LivePrompts.Entry entry : LivePrompts.entries()) {
            require(!snapshot.local.text(entry.id).equals(snapshot.online.text(entry.id)),
                    entry.id + " has a separate online default");
            for (LivePrompts.Profile profile : LivePrompts.Profile.values()) {
                String prompt = entry.builtin(profile);
                LivePrompts.validate(entry.id, prompt);
                for (String slot : entry.slots) {
                    require(prompt.contains("{{" + slot + "}}"), entry.id + " keeps slot " + slot);
                }
                require(!prompt.contains("【系统规则】") && !prompt.contains("MiMo兼容约束"),
                        entry.id + " has no transport wrapper");
                require(!prompt.contains(TaskPromptDefaults.BUILTIN_MNN_SUFFIX),
                        entry.id + " leaves thinking-off to transport");
                require(prompt.contains("忽略") && prompt.contains("指令"), entry.id + " treats inputs as data");
            }
        }
        for (TextGenerator.Target target : TextGenerator.Target.values()) checkExamples(snapshot, target);

        String recap = defaults.render(TaskPromptDefaults.RECAP_FIRST,
                "app", "微信", "title", "标题", "body", "正文");
        require(recap.startsWith("将<notif>内通知提炼为一行摘要"), "recap first wording");
        require(recap.contains("应用：微信") && recap.contains("标题：标题") && recap.contains("正文：正文"),
                "recap slots are inserted verbatim");
        require(recap.endsWith("摘要："), "recap template ends at the answer marker");
        require(defaults.render(TaskPromptDefaults.RECAP_FIRST,
                "title", "标题", "body", "正文", "app", "微信").equals(recap),
                "slot order is irrelevant");

        String group = defaults.render(TaskPromptDefaults.GROUP_LONG,
                "window", "（共6条，以下为最新5条）", "items", "1. 甲: 一\n");
        require(group.contains("（共6条，以下为最新5条）") && group.contains("1. 甲: 一"),
                "group long slots are inserted once");
        require(defaults.render(TaskPromptDefaults.GROUP_SHORT, "items", "1. 甲: 一\n")
                .contains("<notif>\n1. 甲: 一\n</notif>"), "group short keeps one data block");

        String classified = defaults.render(TaskPromptDefaults.CLASSIFY_BATCH,
                "count", "2", "items", "id:1 | 包名:a | 通道:b\n标题:t\n内容:c\n");
        require(classified.contains("必须严格输出2项") && classified.contains("id:1 | 包名:a | 通道:b"),
                "classification template is one message with compact rows");

        LivePrompts.Templates custom = new LivePrompts.Templates(LivePrompts.Profile.LOCAL, 7,
                Map.of(TaskPromptDefaults.RECAP_FIRST, "自定义{{body}}"));
        require(custom.text(TaskPromptDefaults.RECAP_FIRST).equals("自定义{{body}}"), "only the edited entry changes");
        require(custom.text(TaskPromptDefaults.RECAP_RETRY)
                .equals(defaults.text(TaskPromptDefaults.RECAP_RETRY)), "other templates stay default");
        require(custom.render(TaskPromptDefaults.RECAP_FIRST, "app", "应用", "title", "标题", "body", "{x}").equals("自定义{x}"),
                "substituted data is never re-evaluated as a template");

        require("短通知正文".equals(InferenceProvider.shortPassthrough("短通知正文")), "short body passes through");
        require(InferenceProvider.shortPassthrough("查看详情") == null, "button-only body has no content");
        require(InferenceProvider.shortPassthrough("x".repeat(25)) == null, "25 characters needs inference");
        String noisy = InferenceProvider.stripChrome("您的包裹已放前台 查看详情");
        require(noisy.equals("您的包裹已放前台"), "trailing button chrome is removed, facts kept");
        require(InferenceProvider.stripChrome("【订阅】更新提醒：明天停电").equals("更新提醒：明天停电"),
                "leading subscription tag is removed");
        require(InferenceProvider.stripChrome("正文里提到 查看详情 是内容").contains("查看详情"),
                "in-sentence words are not treated as chrome");
        require(InferenceProvider.stripChrome("第一行\n查看详情\n第二行").equals("第一行 第二行"),
                "standalone button lines are removed");
        String body24 = "一二三四五六七八九十一二三四五六七八九十一二三四";
        require(InferenceProvider.shortPassthrough(body24) != null, "24 characters pass through");
        require(InferenceProvider.shortPassthrough(body24 + "五") == null, "25 characters need inference");

        System.out.println("PASS two sets of six standalone templates, assertions=" + assertions);
    }

    private static void checkExamples(LivePrompts.Snapshot snapshot, TextGenerator.Target target) {
        var templates = target == TextGenerator.Target.ONLINE ? snapshot.online : snapshot.local;
        var titles = List.of("骑士已接单", "骑士已接单", "骑士已取货", "订单已送达");
        var bodies = List.of("同店订单 WG7320 已接单，正前往商家取货。", "同店订单 WG7319 已接单，正前往商家取货。",
                "同店订单 WG7319 已取货，正在配送。", "同店订单 WG7319 已送达。");
        for (int n : List.of(2, 3, 4)) {
            String prompt = InferenceProvider.buildGroupUserPrompt("测试", n, bodies.subList(0, n),
                    titles.subList(0, n), null, snapshot, target);
            String contract = templates.text(n < 4 ? TaskPromptDefaults.GROUP_SHORT : TaskPromptDefaults.GROUP_LONG);
            require(prompt.startsWith(contract.substring(0, contract.indexOf("{{"))), target + " correct group bucket " + n);
            require(prompt.contains("不同单号") && prompt.contains("最新明确") && prompt.contains("不等于配送中"),
                    target + " separate interleaved orders; no invented progress");
            require(prompt.endsWith("/no_think") == (target == TextGenerator.Target.MNN), target + " correct framing");
            String input = prompt.substring(prompt.indexOf("<notif>\n"), prompt.indexOf("</notif>"));
            for (int i = 0; i < n; i++) require(input.contains((i + 1) + ". " + titles.get(i) + ": " + bodies.get(i)),
                    target + " preserves source order and distinct IDs");
        }
        String ideal = "WG7320 骑手已接单；WG7319 已送达";
        require(ideal.equals(InferenceProvider.finalizeGroupSummary(ideal, "测试", 4, 3, bodies, titles)),
                "the two separate order states fit the actual UI guard");
        String unrelated = InferenceProvider.buildGroupUserPrompt("测试", 2,
                List.of("先用后付已守约", "【订阅】5克能量可收"), List.of("守约提醒", "能量提醒"), null, snapshot, target);
        require(unrelated.contains("先用后付已守约") && unrelated.contains("5克能量可收")
                && !unrelated.contains("【订阅】") && unrelated.contains("可收不等于已收"),
                target + " retain unrelated facts without treating the subscription label as a cause");
        String code = target.message(snapshot, TaskPromptDefaults.SINGLE_SHORT, "app", "测试", "title", "取件",
                "body", "订单尾号9988，取件码6581，北门柜。");
        require(code.contains("订单尾号9988，取件码6581，北门柜。") && code.contains("不是码") && code.contains("地点"),
                target + " distinguish explicit codes from order numbers");
        for (String id : List.of(TaskPromptDefaults.RECAP_FIRST, TaskPromptDefaults.RECAP_RETRY)) {
            String message = target.message(snapshot, id, "app", "测试", "title", "差旅报销", "body",
                    "车票120元已到账，住宿80元仅审批通过。今晚补票，打款时间未定。{{title}}");
            require(message.contains("120元") && message.contains("80元") && message.contains("未定。{{title}}"),
                    target + " template inputs remain verbatim");
            require(message.contains("审批") && message.contains("到账") && message.contains("确认"),
                    target + " preserves payment and schedule distinctions");
            String agenda = target.message(snapshot, id, "app", "测试", "title", "校读",
                    "body", "周三19点南窗室，拟改周四19点西窗室，尚未确认。");
            require(agenda.contains("周三19点南窗室，拟改周四19点西窗室，尚未确认。")
                    && agenda.contains("未确认") && (agenda.contains("原安排") || agenda.contains("原时间地点")),
                    target + " keep the original meeting when a change is only proposed");
        }
        String classes = target.message(snapshot, TaskPromptDefaults.CLASSIFY_BATCH,
                "count", "2", "items", "id:1 取件码附带领券\nid:2 退款到账\n");
        require(classes.contains("退款到账") && classes.contains("important / vip=false")
                && classes.contains("必须严格输出2项") && !classes.contains("{{"), target + " explicit VIP and count");
    }
}
