package io.github.internetbugs.localainotif;

import android.os.Build;
import org.json.JSONException;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntFunction;

import io.github.internetbugs.localainotif.TextGenerator.Target;

/** Batch classification; only authorized rows enter an online prompt. */
final class Classifier {
    private static final String TAG = "LocalAiNotif";

    static final String CLASS_IMPORTANT = "important";
    static final String CLASS_NORMAL = "normal";
    static final String CLASS_NOISE = "noise";

    /** 每条正文截断长度,防 prompt 爆炸。 */
    private static final int TEXT_CLIP = 256;
    /** 固定 JSON 外层开销。 */
    private static final int BASE_OUTPUT_TOKENS = 24;
    /** 每条预留的输出 token 数(含 JSON 括号开销)。 */
    private static final int TOKENS_PER_ITEM = 24;
    /** 小模型在无思考模式下的安全上限；每批最多 5 条。 */
    private static final int MAX_OUTPUT_TOKENS = 160;
    /** Reasoning models spend completion tokens on hidden work before writing the JSON. */
    private static final int ONLINE_BASE_OUTPUT_TOKENS = 256;
    private static final int ONLINE_TOKENS_PER_ITEM = 128;
    private static final int ONLINE_MAX_OUTPUT_TOKENS = 1024;

    private static final java.util.regex.Pattern ITEMS_ENVELOPE =
            java.util.regex.Pattern.compile("\\{\\s*\"items\"\\s*:\\s*\\[");

    private Classifier() {}

    /** Input slice is at most five rows. Remap each subset's 1-based ids back to the caller's order. */
    static String[][] routed(OnlineRouter.Session route, int offset, double temperature,
            IntFunction<TextGenerator> local, List<String> titles, List<String> messages,
            List<String> packages, List<String> channels, LivePrompts.Snapshot prompts, boolean mimo) {
        int n = messages.size();
        String[][] result = new String[n][2];
        List<Integer> remote = new ArrayList<>();
        for (int i = 0; route != null && i < n; i++) {
            if (route.eligible(offset + i, titles.get(i), messages.get(i), packages.get(i), channelAt(channels, i)))
                remote.add(i);
        }
        if (!remote.isEmpty()) {
            String prompt;
            try {
                prompt = buildUserPrompt(select(titles, remote), select(messages, remote),
                        select(packages, remote), select(channels, remote), prompts, Target.ONLINE);
            } catch (IllegalArgumentException invalidOnlineTemplate) {
                prompt = null; // Let the local model handle the missing rows without a network call.
            }
            String raw = prompt == null ? null : route.generator(temperature).generate("", prompt,
                    Math.min(ONLINE_BASE_OUTPUT_TOKENS + ONLINE_TOKENS_PER_ITEM * remote.size(),
                            ONLINE_MAX_OUTPUT_TOKENS));
            String[][] predictions = new String[remote.size()][2];
            parseJson(raw, predictions, true, false);
            boolean complete = true;
            for (String[] prediction : predictions) if (prediction[0] == null) complete = false;
            route.accepted(complete);
            if (route.receipt() >= 0) {
                for (int i = 0; i < remote.size(); i++) result[remote.get(i)] = predictions[i];
            }
        }

        List<Integer> missing = new ArrayList<>();
        int mask = 0;
        for (int i = 0; i < n; i++) {
            if (result[i][0] != null) continue;
            missing.add(i);
            mask |= 1 << i;
        }
        if (missing.isEmpty()) return result;
        TextGenerator generator = local.apply(mask);
        if (generator == null) return result;
        if (missing.size() == n) return llm(generator, titles, messages, packages, channels, prompts, mimo);
        String[][] supplement = llm(generator, select(titles, missing), select(messages, missing),
                select(packages, missing), select(channels, missing), prompts, mimo);
        for (int i = 0; i < missing.size(); i++) result[missing.get(i)] = supplement[i];
        return result;
    }

    private static List<String> select(List<String> values, List<Integer> indices) {
        if (values == null) return null;
        List<String> selected = new ArrayList<>(indices.size());
        for (int i : indices) selected.add(values.get(i));
        return selected;
    }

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
        boolean qnn = mimo && Target.MIMO.usesBuiltin(prompts, TaskPromptDefaults.CLASSIFY_BATCH)
                && Config.usesQualcommMimoClassifier(Build.MANUFACTURER, Build.DEVICE,
                        Build.SOC_MODEL, Build.HARDWARE, Build.BOARD);
        String raw;
        try {
            int maxTokens = Math.min(BASE_OUTPUT_TOKENS + TOKENS_PER_ITEM * n, MAX_OUTPUT_TOKENS);
            String prompt = buildUserPrompt(titles, messages, packages, channels, prompts, Target.local(mimo));
            if (qnn) prompt = "分类示例（无需输出这些示例）：话费不足将停机、取件码附广告归 normal 且 vip=false；"
                    + "包裹派送延误归 important 且 vip=false；会议确认改期归 important 且 vip=true；"
                    + "优惠券到期催用归 noise 且 vip=false。\n" + prompt;
            raw = engine.generateJsonItems("", prompt, maxTokens, n);
        } catch (Throwable t) {
            DiagnosticLog.e(TAG, "Classification generation failed");
            return result;
        }
        parseJson(raw, result, false, qnn);
        return result;
    }

    private static String buildUserPrompt(List<String> titles, List<String> messages,
            List<String> packages, List<String> channels, LivePrompts.Snapshot prompts, Target target) {
        int n = messages.size();
        String count = Integer.toString(n);
        StringBuilder items = new StringBuilder();
        for (int i = 0; i < n; i++) {
            items.append("id:").append(i + 1)
                    .append(" | 包名:").append(safe(packages.get(i)))
                    .append(" | 通道:").append(safe(channelAt(channels, i))).append('\n')
                    .append("标题:").append(safe(titles.get(i))).append('\n')
                    .append("内容:").append(LlmEngine.clip(safe(messages.get(i)), TEXT_CLIP)).append('\n');
        }
        return target.message(prompts, TaskPromptDefaults.CLASSIFY_BATCH,
                "count", count, "items", items.toString());
    }

    static void parseJson(String raw, String[][] result) {
        parseJson(raw, result, false, false);
    }

    static boolean isNoiseVipFlagAcceptable(Object vip, boolean qualcommMimo) {
        if (!qualcommMimo) return "false".equals(String.valueOf(vip));
        return vip == null || "false".equalsIgnoreCase(String.valueOf(vip).trim());
    }

    private static void parseJson(String raw, String[][] result, boolean online, boolean qnn) {
        if (raw == null) return;
        if (online) raw = onlineJson(raw);
        if (online && (!raw.startsWith("{") || !OnlineClient.validJson(raw))) return;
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
                if (!online && ITEMS_ENVELOPE.matcher(body).lookingAt()) items = salvageItems(body);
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
            if (online && (!(item.opt("vip") instanceof Boolean)
                    || (!CLASS_IMPORTANT.equals(cls) && item.optBoolean("vip", false)))) continue;
            if (CLASS_NOISE.equals(cls) && !isNoiseVipFlagAcceptable(item.opt("vip"), qnn)) continue;
            // vip 只在 important 时允许 true
            boolean vip = CLASS_IMPORTANT.equals(cls) && item.optBoolean("vip", false);
            result[idx][0] = cls;
            result[idx][1] = vip ? "true" : "false";
        }
    }

    /** Remove exactly one markdown fence; never salvage prose around the object. */
    private static String onlineJson(String raw) {
        String text = raw.trim();
        if (!text.startsWith("```")) return text;
        int line = text.indexOf('\n'), end = text.lastIndexOf("```");
        return line < 0 || end <= line ? text : text.substring(line + 1, end).trim();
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
