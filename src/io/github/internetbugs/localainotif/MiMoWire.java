package io.github.internetbugs.localainotif;

/**
 * Fixed transport framing for the system MiMo backend.
 *
 * <p>The shared, editable business rules are never duplicated or extended here. MNN sends the
 * product of the shared catalog as separate system and user messages; the MiMo service accepts a
 * single user message, so the same two strings are labelled and concatenated. Nothing else is
 * appended, and no current edit can change the framing.</p>
 */
final class MiMoWire {
    static final String SUMMARY = "summary";
    static final String RECAP = "recap";
    static final String CLASSIFICATION = "classification";

    /** @param kind the caller's explicit task, validated but never used to pick extra wording */
    static String render(String kind, String system, String task) {
        if (kind == null || system == null || task == null) {
            throw new IllegalArgumentException("incomplete MiMo prompt");
        }
        if (!SUMMARY.equals(kind) && !RECAP.equals(kind) && !CLASSIFICATION.equals(kind)) {
            throw new IllegalArgumentException("invalid MiMo task kind");
        }
        return "【系统规则】\n" + system + "\n\n【用户任务】\n" + task;
    }

    private MiMoWire() { }
}
