package io.github.internetbugs.localainotif;

import java.lang.Character.UnicodeScript;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.regex.Pattern;

/** Shared output language for summaries and recaps, independent of the module UI. */
final class NotificationLanguage {
    private static final Pattern URL = Pattern.compile("(?i)\\b(?:https?://|www\\.)\\S+");
    // MessagingStyle flattens turns to "sender：body；sender：body".
    private static final Pattern SENDER = Pattern.compile("(?:^|；)[^：；\\n]{1,40}：");
    private static final Pattern HAN_RUN = Pattern.compile("\\p{sc=Han}+");
    private final EnumSet<UnicodeScript> scripts = EnumSet.noneOf(UnicodeScript.class);
    private final StringBuilder original = new StringBuilder();
    private JapaneseKoreanFacts facts;
    private boolean mixedProse;

    boolean useChinesePrompt() {
        return scripts.size() == 1 && scripts.contains(UnicodeScript.HAN);
    }

    private boolean checkJapaneseOrKoreanFacts() {
        return !mixedProse && scripts.size() == 1
                && (scripts.contains(UnicodeScript.HIRAGANA) || scripts.contains(UnicodeScript.HANGUL));
    }

    static NotificationLanguage of(String body, String title) {
        NotificationLanguage language = new NotificationLanguage();
        language.add(body, title);
        return language;
    }

    void add(String body, String title) {
        facts = null;
        original.append('\n').append(title).append('\n').append(body);
        // A localized app name or a sender's name must not override the language of the message.
        String prose = body;
        if (body != null && body.indexOf('：') >= 0) {
            String stripped = SENDER.matcher(body).replaceAll(" ");
            if (primaryScript(stripped) != null) prose = stripped;
        }
        UnicodeScript script = primaryScript(prose);
        if (script == null) {
            prose = title;
            script = primaryScript(title);
        }
        // The general script check accepts even one kana. A quoted name in foreign prose
        // is not enough evidence to switch the whole prompt to Japanese.
        if (script == UnicodeScript.HIRAGANA) {
            String text = URL.matcher(prose).replaceAll("");
            long kana = text.codePoints().filter(cp -> scriptOf(cp) == UnicodeScript.HIRAGANA).count();
            long han = text.codePoints().filter(cp -> scriptOf(cp) == UnicodeScript.HAN).count();
            mixedProse |= kana * 8 < han || (kana + han) * 2 < text.codePoints().filter(Character::isLetter).count();
        }
        if (script != null) scripts.add(script);
    }

    private JapaneseKoreanFacts facts() {
        if (facts == null) facts = new JapaneseKoreanFacts(JapaneseKoreanFacts.prepare(original.toString()));
        return facts;
    }

    String groupCountSuffix(int total) {
        if (useChinesePrompt()) return "共 " + total + " 条通知";
        if (scripts.size() == 1 && scripts.contains(UnicodeScript.HIRAGANA)) return "（全" + total + "件）";
        if (scripts.size() == 1 && scripts.contains(UnicodeScript.HANGUL)) return " (총 " + total + "개)";
        return " (" + total + " notifications total)";
    }

    // Scripts are a guard against translation, not a way to distinguish e.g. Spanish from English.
    // If the model switches scripts, let the caller keep the original notification instead.
    boolean accepts(String output) {
        if (output == null || output.isEmpty()) return false;
        // A code-only or numeric message gives no reliable language signal.
        if (scripts.isEmpty()) return true;
        if (checkJapaneseOrKoreanFacts() && !facts().accepts(output)) return false;
        if (useChinesePrompt()) return HAN_RUN.matcher(output).find();
        if (!scripts.contains(UnicodeScript.HAN) && !scripts.contains(UnicodeScript.HIRAGANA)) {
            // Allow names copied verbatim from a title or message, but no invented Chinese prose.
            var han = HAN_RUN.matcher(output);
            while (han.find()) {
                if (original.indexOf(han.group()) < 0) return false;
            }
        }
        if (scripts.size() == 1) {
            UnicodeScript main = primaryScript(output);
            return main != null && scripts.contains(main);
        }
        EnumSet<UnicodeScript> missing = scripts.clone();
        output.codePoints().filter(Character::isLetter).forEach(cp -> missing.remove(scriptOf(cp)));
        return missing.isEmpty();
    }

    private static UnicodeScript scriptOf(int cp) {
        UnicodeScript script = UnicodeScript.of(cp);
        return script == UnicodeScript.KATAKANA ? UnicodeScript.HIRAGANA : script;
    }

    private static UnicodeScript primaryScript(String text) {
        if (text == null || text.isEmpty()) return null;
        String prose = URL.matcher(text).replaceAll("");
        EnumMap<UnicodeScript, Integer> counts = new EnumMap<>(UnicodeScript.class);
        UnicodeScript best = null;
        int most = 0;
        for (int i = 0; i < prose.length();) {
            int cp = prose.codePointAt(i);
            i += Character.charCount(cp);
            if (!Character.isLetter(cp)) continue;
            UnicodeScript script = scriptOf(cp);
            if (script == UnicodeScript.COMMON || script == UnicodeScript.INHERITED) continue;
            int count = counts.merge(script, script == UnicodeScript.HAN ? 2 : 1, Integer::sum);
            if (count > most) {
                most = count;
                best = script;
            }
        }
        // Japanese notifications often contain more kanji than kana.
        if (counts.containsKey(UnicodeScript.HIRAGANA)) return UnicodeScript.HIRAGANA;
        return best;
    }
}
