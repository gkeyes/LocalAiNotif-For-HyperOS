package io.github.internetbugs.localainotif;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** Fixed-vocabulary evidence for the experimental local MiMo path. Never accepts model/notification text. */
final class MiMoProbeLog {
    static final String TAG = "MiMo思考测试";
    private static final String SALT = UUID.randomUUID().toString();
    private static volatile String latestTerminal;
    private MiMoProbeLog() {}

    // Only a correlation handle, not a device/user identifier. Renewed with the inference process.
    static String sample(String id) {
        return UUID.nameUUIDFromBytes((SALT + id).getBytes(StandardCharsets.UTF_8)).toString().substring(0, 8);
    }

    static String terminal(String id, Object reported, Object fieldState, Object tokenCount, Object prefill, Object decode, boolean committedAnswer) {
        String evidence = reported instanceof String s ? switch (s) {
            case "paired_nonempty", "paired_empty", "unmarked", "malformed", "unchecked" -> s;
            default -> "unrecognized";
        } : "unreported";
        String field = "present_nonempty".equals(fieldState) ? "present_nonempty"
                : "present_empty".equals(fieldState) ? "present_empty" : "not_reported";
        int tokens = tokenCount instanceof Integer n && n >= 0 && n <= MiMoProtocol.MAX_MAX_TOKENS ? n : -1;
        String verdict = "paired_nonempty".equals(evidence) ? "已观察到非空思考段"
                : "present_nonempty".equals(field) ? "回包报告非空思考字段"
                : tokens > 0 ? "回包报告正数思考计数" : tokens == 0 ? "回包报告思考计数为0" : "无法判断";
        return "sample=" + sample(id) + " phase=terminal requested=true evidence=" + evidence
                + " reasoning_field=" + field + " reasoning_tokens=" + (tokens < 0 ? "not_reported" : Integer.toString(tokens))
                + " prefillTime_raw=" + rawTiming(prefill) + " decodeTime_raw=" + rawTiming(decode)
                + " final_committed=" + committedAnswer + " 结论=" + verdict;
    }

    private static String rawTiming(Object v) {
        return v instanceof Long n && n >= 0 ? Long.toString(n) : "not_reported";
    }

    static void recordTerminal(String id, Object reported, Object fieldState, Object tokenCount,
            Object prefill, Object decode, boolean success) {
        String line = terminal(id, reported, fieldState, tokenCount, prefill, decode, success);
        latestTerminal = line;
        DiagnosticLog.i(TAG, line);
    }

    static String latest() {
        String line = latestTerminal;
        return line == null ? "本次推理进程尚未收到实验请求的终态回执；更早记录见持久化历史。" : line;
    }

    static void requested(String id, MiMoComparison.Kind kind) {
        DiagnosticLog.i(TAG, "sample=" + sample(id) + " phase=request requested=true task="
                + (kind == null ? "unknown" : kind.name()));
    }

    static void noReply(String id) {
        DiagnosticLog.i(TAG, "sample=" + sample(id) + " phase=wait_failed 说明=本次调用没有拿到成功答案；以同编号终态回执判断，不能据此判定未思考。");
    }
}
