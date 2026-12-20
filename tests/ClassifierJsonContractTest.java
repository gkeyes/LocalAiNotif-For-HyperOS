package io.github.internetbugs.localainotif;

/** Runs on a host JVM with Android libcore org.json implementations on the classpath. */
public final class ClassifierJsonContractTest {
    private static String item(String cls, String vip) {
        return "{\"id\":1,\"class\":\"" + cls + "\"" + vip + "}";
    }

    private static String envelope(String item) {
        return "{\"items\":[" + item + "]}";
    }

    private static void check(String raw, String expected) {
        String[][] result = new String[1][2];
        Classifier.parseJson(raw, result);
        if (!java.util.Objects.equals(expected, result[0][0])) throw new AssertionError(raw);
    }

    public static void main(String[] args) {
        if (!Config.usesQualcommMimoClassifier("Xiaomi", "hongkong", "art")
                || !Config.usesQualcommMimoClassifier("Xiaomi", "unknown", "SM8975")
                || Config.usesQualcommMimoClassifier("Xiaomi", "lhasa", "SM8975")
                || Config.usesQualcommMimoClassifier("Xiaomi", "dada", "SM8750")
                || Config.usesQualcommMimoClassifier("other", "madrid", "SM8975"))
            throw new AssertionError("QNN device gate");
        if (!Classifier.isNoiseVipFlagAcceptable(null, true)
                || Classifier.isNoiseVipFlagAcceptable(null, false)
                || Classifier.isNoiseVipFlagAcceptable(org.json.JSONObject.NULL, true)
                || Classifier.isNoiseVipFlagAcceptable(true, true))
            throw new AssertionError("only compact QNN output may omit vip");
        String noise = item("noise", ",\"vip\":false");
        String normal = item("normal", "");
        check("<think>" + envelope(noise) + "</think>" + envelope(normal), "normal");
        check("<think>" + envelope(noise), null);
        check("说明 {样例} " + envelope(normal) + " 尾注 {其他}", "normal");
        check("{\"other\":\"}\\\"\"}" + envelope(normal), "normal");
        check("{\"items\":[" + noise + ",{", "noise");
        check(envelope(noise + "," + normal), null);
        check(envelope(item("noise", "")), null);
        check(envelope(item("noise", ",\"vip\":null")), null);
        check(envelope(item("noise", ",\"vip\":true")), null);
        System.out.println("PASS 9 classification output cases");
    }
}
