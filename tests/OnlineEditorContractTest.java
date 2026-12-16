package io.github.internetbugs.localainotif;

/** Exercise the actual editor's scrolling and validation decisions, without an IME or real settings. */
public final class OnlineEditorContractTest {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static int verifyLayout(int fieldTop, int fieldHeight, int actionHeight, int errorTop) {
        int bottom = fieldTop + fieldHeight, content = bottom + actionHeight;
        // Sweep from fully open to a landscape keyboard, then back to a hardware keyboard.
        for (int i = -content; i <= content; i++) {
            int available = Math.abs(i) + 1;
            int y = OnlineApiActivity.editorScrollY(available, content, fieldTop, bottom, errorTop);
            check(y >= 0 && y <= Math.max(0, content - available), "scroll bounds");
            if (available < fieldHeight) {
                int middle = (fieldTop + bottom) / 2;
                check(y <= middle && middle < y + available, "caret remains on screen");
                continue;
            }
            check(y <= fieldTop && y + available >= bottom, "field visible");
            int first = errorTop >= 0 ? errorTop : fieldTop;
            if (available >= bottom - first) check(y <= first, "validation message visible");
            if (available >= content - first) check(y + available >= content, "actions visible");
            if (available >= content) check(y == 0, "no gap after keyboard closes");
        }
        return content * 2 + 1;
    }

    public static void main(String[] args) {
        int sizes = verifyLayout(54, 48, 70, -1) + verifyLayout(114, 48, 70, -1)
                + verifyLayout(146, 65, 92, 52) + verifyLayout(627, 141, 210, -1);
        check(OnlineApiActivity.editorError(OnlineApi.MODEL, "model-a") == null, "model");
        check(OnlineApiActivity.editorError(OnlineApi.MODEL, "a\nb") != null, "multiline paste");
        check(OnlineApiActivity.editorError(OnlineApi.MODEL, "a".repeat(257)) != null, "long model");
        check(OnlineApiActivity.editorError(OnlineApi.URL, "https://example.invalid/v1") == null, "HTTPS");
        check(OnlineApiActivity.editorError(OnlineApi.URL, "http://example.invalid") != null, "HTTPS only");
        check(OnlineApiActivity.editorError(OnlineApi.URL, "https://example.invalid/?token=sample") != null, "query");
        check(OnlineApiActivity.editorError(OnlineApi.KEY, "fake-value") == null, "key format");
        String bad = "invalid test value";
        String error = OnlineApiActivity.editorError(OnlineApi.KEY, bad);
        check(error != null && !error.contains(bad), "never echo rejected input");
        System.out.println("PASS editor scrolling at " + sizes + " viewport steps and field validation");
    }
}
