package io.github.internetbugs.localainotif;

import org.json.JSONException;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;

/** Pass1 端侧模型批量分类。 */
final class Classifier {
    private static final String TAG = "LocalAiNotif";
    private static final String NO_THINK = "\n" + TaskPromptDefaults.BUILTIN_MNN_SUFFIX;

    static final String CLASS_IMPORTANT = "important";
    static final String CLASS_NORMAL = "normal";
    static final String CLASS_NOISE = "noise";

    // Default-only alias for pre-existing reflection/offline fixtures.
    private static final String SYSTEM_PROMPT = TaskPromptDefaults.BUILTIN_CLASS_SYSTEM;

    /** 每条正文截断长度,防 prompt 爆炸。 */
    private static final int TEXT_CLIP = 256;
    /** 固定外层包裹与可选空思考块开销。 */
    private static final int BASE_OUTPUT_TOKENS = 20;
    /** 每条预留的输出 token 数(含 JSON 括号开销)。 */
    private static final int TOKENS_PER_ITEM = 24;
    private static final int MAX_OUTPUT_TOKENS = 320;

    private static final java.util.regex.Pattern ITEMS_ENVELOPE =
            java.util.regex.Pattern.compile("\\{\\s*\"items\"\\s*:\\s*\\[");

    private Classifier() {}

    /**
     * 按输入顺序返回 [n][2](class/vip)，缺失或无效的结果不填充。
     */
    static String[][] llm(TextGenerator engine, List<String> titles, List<String> messages,
            List<String> packages, List<String> channels) {
        return llm(engine, titles, messages, packages, channels, LivePrompts.current(), false);
    }

    static String[][] llm(TextGenerator engine, List<String> titles, List<String> messages,
            List<String> packages, List<String> channels, LivePrompts.Snapshot prompts, boolean mimo) {
        int n = messages.size();
        String[][] result = new String[n][2];
        if (n == 0) return result;
        String raw;
        try {
            int maxTokens = Math.min(BASE_OUTPUT_TOKENS + TOKENS_PER_ITEM * n, MAX_OUTPUT_TOKENS);
            raw = engine.generateJsonItems(
                    prompts.text(TaskPromptDefaults.CLASS_RULES) + prompts.text(TaskPromptDefaults.CLASS_EXAMPLES)
                            + prompts.text(TaskPromptDefaults.CLASS_VIP) + prompts.text(TaskPromptDefaults.CLASS_FORMAT),
                    buildUserPrompt(titles, messages, packages, channels, prompts, mimo),
                    maxTokens,
                    n);
        } catch (Throwable t) {
            DiagnosticLog.e(TAG, "Classification generation failed");
            return result;
        }
        parseJson(raw, result);
        return result;
    }

    /** Legacy MNN-format helper; direct contract calls use the default snapshot unless scoped. */
    private static String buildUserPrompt(List<String> titles, List<String> messages,
            List<String> packages, List<String> channels) {
        return buildUserPrompt(titles, messages, packages, channels, LivePrompts.current(), false);
    }

    private static String buildUserPrompt(List<String> titles, List<String> messages,
            List<String> packages, List<String> channels, LivePrompts.Snapshot prompts, boolean mimo) {
        int n = messages.size();
        String count = Integer.toString(n);
        StringBuilder items = new StringBuilder();
        for (int i = 0; i < n; i++) {
            items.append(prompts.render(TaskPromptDefaults.CLASS_ITEM,
                    "id", Integer.toString(i + 1), "package", safe(packages.get(i)),
                    "channel", safe(channelAt(channels, i)), "title", safe(titles.get(i)),
                    "body", LlmEngine.clip(safe(messages.get(i)), TEXT_CLIP))).append('\n');
        }
        String outputRule = n == 1 ? prompts.text(TaskPromptDefaults.CLASS_ONE)
                : prompts.render(TaskPromptDefaults.CLASS_MANY, "count", count);
        String task = prompts.render(TaskPromptDefaults.CLASS_BATCH,
                "count", count, "items", items.toString(), "output_rule", outputRule);
        return TaskPromptDefaults.finishUser(prompts, task, mimo);
    }

    static void parseJson(String raw, String[][] result) {
        if (raw == null) return;
        int close = raw.lastIndexOf("</think>");
        if (close >= 0) raw = raw.substring(close + "</think>".length());
        if (raw.contains("<think>")) return;
        JSONArray items = null;
        for (int start = raw.indexOf('{'); start >= 0; ) {
            int end = objectEnd(raw, start);
            String body = raw.substring(start, end);
            try {
                items = new JSONObject(body).optJSONArray("items");
            } catch (JSONException malformed) {
                // Salvage only an identifiable items envelope, never unrelated prose.
                if (ITEMS_ENVELOPE.matcher(body).lookingAt()) items = salvageItems(body);
            }
            if (items != null) break;
            start = raw.indexOf('{', end);
        }
        if (items == null) return;
        boolean[] seen = new boolean[result.length];
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null) continue;
            int idx = idToIndex(item.opt("id"), result.length);
            if (idx < 0) continue;
            if (seen[idx]) {
                result[idx][0] = null;
                result[idx][1] = null;
                continue;
            }
            seen[idx] = true;
            String cls = item.optString("class", "");
            if (!CLASS_IMPORTANT.equals(cls) && !CLASS_NORMAL.equals(cls)
                    && !CLASS_NOISE.equals(cls)) continue;
            if (CLASS_NOISE.equals(cls) && !"false".equals(String.valueOf(item.opt("vip")))) continue;
            // vip 只在 important 时允许 true
            boolean vip = CLASS_IMPORTANT.equals(cls) && item.optBoolean("vip", false);
            result[idx][0] = cls;
            result[idx][1] = vip ? "true" : "false";
        }
    }

    /** Exclusive end of one object, or the end of a truncated response. */
    private static int objectEnd(String raw, int start) {
        boolean quoted = false;
        int depth = 0;
        for (int i = start; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (quoted && c == '\\') i++;
            else if (c == '"') quoted = !quoted;
            else if (!quoted && c == '{') depth++;
            else if (!quoted && c == '}' && --depth == 0) return i + 1;
        }
        return raw.length();
    }

    /** 从截断的条目数组里取出已闭合的对象,忽略尾部半截项;字符串内的括号不计数。 */
    private static JSONArray salvageItems(String body) {
        JSONArray items = new JSONArray();
        int depth = 0;
        int itemStart = -1;
        boolean inString = false;
        boolean escaped = false;
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (inString) {
                if (escaped) escaped = false;
                else if (c == '\\') escaped = true;
                else if (c == '"') inString = false;
                continue;
            }
            if (c == '"') {
                inString = true;
            } else if (c == '{') {
                depth++;
                if (depth == 2) itemStart = i;
            } else if (c == '}') {
                if (depth == 2 && itemStart >= 0) {
                    try {
                        items.put(new JSONObject(body.substring(itemStart, i + 1)));
                    } catch (Throwable ignored) {
                    }
                    itemStart = -1;
                }
                if (--depth <= 0) break;
            }
        }
        return items;
    }

    /** id 字段容忍字符串或整数,1-based;越界返回 -1。 */
    private static int idToIndex(Object id, int n) {
        if (id == null) return -1;
        int v;
        try {
            v = (id instanceof Integer) ? (Integer) id : Integer.parseInt(String.valueOf(id).trim());
        } catch (NumberFormatException e) {
            return -1;
        }
        int idx = v - 1;
        return idx >= 0 && idx < n ? idx : -1;
    }

    private static String safe(String s) { return s == null ? "" : s.trim(); }

    private static String channelAt(List<String> channels, int i) {
        return channels != null && i < channels.size() ? channels.get(i) : null;
    }
}
