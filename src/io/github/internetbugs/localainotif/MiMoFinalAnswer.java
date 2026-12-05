package io.github.internetbugs.localainotif;

/** Privacy boundary for an opted-in, successful terminal ans. Never parse a partial callback. */
final class MiMoFinalAnswer {
    enum Framing {
        UNCHECKED("unchecked"), UNMARKED("unmarked"), PAIRED_EMPTY("paired_empty"),
        PAIRED_NONEMPTY("paired_nonempty"), MALFORMED("malformed");
        final String wire;
        Framing(String wire) { this.wire = wire; }
    }

    private static final String OPEN = "<think>";
    private static final String CLOSE = "</think>";
    private static final MiMoFinalAnswer INVALID = new MiMoFinalAnswer("", Framing.MALFORMED);
    final String text;
    final Framing framing;

    private MiMoFinalAnswer(String text, Framing framing) {
        this.text = text;
        this.framing = framing;
    }

    /** Inputs have the vendor's trailing end-of-message sentinel removed. Never fall back from
     * bad framing to terminalAns: the unclosed marker may have arrived in an earlier delta. */
    static MiMoFinalAnswer select(String stream, String terminalAns) {
        int start = -1, tail = -1;
        boolean visible = false;
        for (int i = 0; i < stream.length();) {
            if (stream.regionMatches(true, i, OPEN, 0, OPEN.length())) {
                if (start >= 0) return INVALID;
                i += OPEN.length();
                start = i;
            } else if (stream.regionMatches(true, i, CLOSE, 0, CLOSE.length())) {
                if (start < 0) return INVALID;
                if (!visible) visible = MiMoThinkingEvidence.hasVisibleText(stream, start, i);
                start = -1;
                i += CLOSE.length();
                tail = i;
            } else {
                // Don't guess at a truncated tag, attributes, misspellings, or escaped markup.
                // An unambiguous numeric comparison in a plain answer isn't a control tag.
                char c = stream.charAt(i);
                if (((c == '<' || c == '>' || c == '＜' || c == '＞') && !numericComparison(stream, i))
                        || (c == '&' && (stream.regionMatches(true, i, "&lt;", 0, 4)
                        || stream.regionMatches(true, i, "&gt;", 0, 4)))) return INVALID;
                i++;
            }
        }
        if (start >= 0) return INVALID;
        // Earlier preambles/intermediate blocks are not the final answer. Without any markers the
        // only authoritative plain text is the SDK's terminal ans, not earlier unmarked deltas.
        if (tail >= 0) return new MiMoFinalAnswer(stream.substring(tail).trim(),
                visible ? Framing.PAIRED_NONEMPTY : Framing.PAIRED_EMPTY);
        // A duplicate final fragment may be just the tail of a stripped end-of-message sentinel.
        // Do not return a substring that is absent from the validated public stream.
        return stream.endsWith(terminalAns) ? new MiMoFinalAnswer(terminalAns, Framing.UNMARKED) : INVALID;
    }

    private static boolean numericComparison(String s, int op) {
        int left = op - 1, right = op + 1;
        while (left >= 0 && Character.isWhitespace(s.charAt(left))) left--;
        if (right < s.length() && s.charAt(right) == '=') right++;
        while (right < s.length() && Character.isWhitespace(s.charAt(right))) right++;
        return left >= 0 && right < s.length()
                && Character.isDigit(s.charAt(left)) && Character.isDigit(s.charAt(right));
    }
}
