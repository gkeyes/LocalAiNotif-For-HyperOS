package io.github.internetbugs.localainotif;

/** Optional vendor observations. Never retains the source string or estimates a token count. */
final class MiMoThinkingEvidence {
    enum Content {
        ABSENT(null), EMPTY("present_empty"), NONEMPTY("present_nonempty");
        final String wire;
        Content(String wire) { this.wire = wire; }

        static Content from(Object value) {
            if (!(value instanceof String text)) return ABSENT;
            return hasVisibleText(text, 0, text.length()) ? NONEMPTY : EMPTY;
        }
    }

    static final MiMoThinkingEvidence NONE = new MiMoThinkingEvidence(Content.ABSENT, null, null, null);
    final Content content;
    final Integer tokens; // null means not reported; a validated zero remains zero
    final Long prefillRaw, decodeRaw; // vendor units and accumulation semantics are not established

    MiMoThinkingEvidence(Content content, Object count, Object prefill, Object decode) {
        this.content = content;
        tokens = count instanceof Integer n && n >= 0 && n <= MiMoProtocol.MAX_MAX_TOKENS ? n : null;
        prefillRaw = prefill instanceof Long n && n >= 0 ? n : null;
        decodeRaw = decode instanceof Long n && n >= 0 ? n : null;
    }

    /** Conservative evidence, not a natural-language/HTML classifier. Ignore tag scaffolding,
     * entities, whitespace, isolated combining marks, controls and default-ignorable fillers.
     * Walk the original range without retaining or making a copy of any reasoning text. */
    static boolean hasVisibleText(String s, int from, int end) {
        for (int i = from; i < end;) {
            int c = s.codePointAt(i);
            if (c == '<' || c == '＜') {
                // Ignore attributes too, including a '>' inside a quoted value. A truncated
                // tag is not positive evidence. Plain math can still be observed from operands.
                char close = c == '<' ? '>' : '＞';
                if (s.startsWith("<!--", i)) {
                    int next = s.indexOf("-->", i + 4);
                    if (next < 0 || next + 3 > end) return false;
                    i = next + 3;
                    continue;
                }
                int quote = 0;
                while (++i < end) {
                    char ch = s.charAt(i);
                    if (quote != 0) { if (ch == quote) quote = 0; }
                    else if (ch == '\'' || ch == '"') quote = ch;
                    else if (ch == close) break;
                }
                i++;
                continue;
            }
            if (c == '&') {
                // An escaped tag or entity alone cannot establish visible reasoning text.
                if (s.regionMatches(true, i, "&lt;", 0, 4)) {
                    i += 4;
                    while (i < end && !s.regionMatches(true, i, "&gt;", 0, 4)) i++;
                    i += 4;
                    continue;
                }
                int j = i + 1;
                while (j < end && j - i <= 32 && (Character.isLetterOrDigit(s.charAt(j)) || s.charAt(j) == '#')) j++;
                if (j > i + 1 && j < end && s.charAt(j) == ';') { i = j + 1; continue; }
            }
            int kind = Character.getType(c);
            boolean invisible = switch (kind) {
                case Character.UNASSIGNED, Character.CONTROL, Character.FORMAT, Character.PRIVATE_USE,
                        Character.SURROGATE, Character.SPACE_SEPARATOR, Character.LINE_SEPARATOR,
                        Character.PARAGRAPH_SEPARATOR, Character.NON_SPACING_MARK,
                        Character.COMBINING_SPACING_MARK, Character.ENCLOSING_MARK -> true;
                default -> c == 0x115F || c == 0x1160 || c == 0x3164 || c == 0xFFA0 || c == 0x2800;
            };
            if (!invisible) return true;
            i += Character.charCount(c);
        }
        return false;
    }
}
