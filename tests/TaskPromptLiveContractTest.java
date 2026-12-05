package io.github.internetbugs.localainotif;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** The editable catalog is exactly six standalone messages, rendered once, with no cross-entry glue. */
public final class TaskPromptLiveContractTest {
    private static int assertions;

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
        assertions++;
    }

    public static void main(String[] args) {
        LivePrompts.Snapshot defaults = LivePrompts.defaults();
        List<String> ids = new ArrayList<>();
        for (LivePrompts.Entry entry : LivePrompts.entries()) ids.add(entry.id);
        require(ids.equals(List.of(
                TaskPromptDefaults.RECAP_FIRST, TaskPromptDefaults.RECAP_RETRY,
                TaskPromptDefaults.GROUP_SHORT, TaskPromptDefaults.GROUP_LONG,
                TaskPromptDefaults.SINGLE_SHORT, TaskPromptDefaults.CLASSIFY_BATCH)),
                "catalog is the six standalone templates in order");

        for (LivePrompts.Entry entry : LivePrompts.entries()) {
            LivePrompts.validate(entry.id, entry.builtin);
            for (String slot : entry.slots) {
                require(entry.builtin.contains("{{" + slot + "}}"), entry.id + " keeps slot " + slot);
            }
            require(!entry.builtin.contains("【系统规则】") && !entry.builtin.contains("MiMo兼容约束"),
                    entry.id + " has no transport wrapper");
            require(!entry.builtin.contains(TaskPromptDefaults.BUILTIN_MNN_SUFFIX),
                    entry.id + " never embeds the thinking-off marker");
        }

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

        LivePrompts.Snapshot custom = new LivePrompts.Snapshot(7,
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

        System.out.println("PASS six standalone templates, assertions=" + assertions);
    }
}
