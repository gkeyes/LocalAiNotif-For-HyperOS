package io.github.internetbugs.localainotif;

import java.text.Normalizer;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Compare clocks separately from other numbers so a room number cannot justify a time. */
final class JapaneseKoreanFacts {
    private static final String AM_PM = "[ap]\\.? *m(?![a-z])";
    static final Pattern CLOCK = Pattern.compile(
            "(?i)(?<![0-9])(?:(午前|午後|上午|下午|오전|오후) *)?"
            + "([0-9]{1,2}|十[一二]?|[一二三四五六七八九兩两]|열한|열두|한|두|세|네|다섯|여섯|일곱|여덟|아홉|열) *"
            + "(?:: *([0-9]{2})(?![0-9])|(?:時(?!間)|点|點|시(?!간))(?: *([0-9]{1,2}) *(?:分|분)| *(半|반))?"
            + "|(?=" + AM_PM + "))(?: *(" + AM_PM + "))?");
    private static final Pattern NUMBER = Pattern.compile("[0-9]+(?:,[0-9]{3})*(?:\\.[0-9]+)?");
    private static final Pattern CHANGE = Pattern.compile(" *(?:に変更|(?:으)?로 *변경)");
    private static final Pattern FLOOR = Pattern.compile("([一二三四五六七八九]) *階|([일이삼사오육칠팔구]) *층");
    private static final String[] JAPANESE_DAYS = {"月曜", "火曜", "水曜", "木曜", "金曜", "土曜", "日曜", "今日", "明日", "昨日"};
    private static final String[] KOREAN_DAYS = {"월요일", "화요일", "수요일", "목요일", "금요일", "토요일", "일요일", "오늘", "내일", "어제"};
    private static final List<String> ENGLISH_DAYS = List.of("monday", "tuesday", "wednesday",
            "thursday", "friday", "saturday", "sunday", "today", "tomorrow", "yesterday");
    private static final Pattern ENGLISH_DAY = Pattern.compile("(?i)\\b(" + String.join("|", ENGLISH_DAYS) + ")\\b");
    private static final Pattern NOISE = Pattern.compile(
            "(?i)\\*\\*|(?:^|\\s)[0-9]+[.)、]\\s+|(?:summary|recap|要約|요약) *[:：]|文字以内|자 이내|한 문장으로");
    private static final Pattern REQUEST = Pattern.compile("(?i)\\b(?:please|bring|must)\\b|ください|お願い|주세요|바랍니다|请|請");
    private static final Pattern COMPLETED = Pattern.compile(
            "(?i)完了|済み|완료|마쳤|끝났|完成|\\b(?:completed|finished|done|successful|successfully)\\b");

    private final Set<String> clocks = new HashSet<>();
    private final Set<String> numbers = new HashSet<>();
    private final Set<Integer> days = new HashSet<>();
    private final boolean request;
    private final boolean completed;

    JapaneseKoreanFacts(CharSequence text) {
        String normalized = Normalizer.normalize(text, Normalizer.Form.NFKC);
        request = REQUEST.matcher(normalized).find();
        completed = COMPLETED.matcher(normalized).find();
        for (int i = 0; i < JAPANESE_DAYS.length; i++) {
            if (normalized.contains(JAPANESE_DAYS[i]) || normalized.contains(KOREAN_DAYS[i])) days.add(i);
        }
        if (normalized.contains("금일") || normalized.contains("本日")) days.add(7);
        Matcher day = ENGLISH_DAY.matcher(normalized);
        while (day.find()) {
            int index = ENGLISH_DAYS.indexOf(day.group().toLowerCase(Locale.ROOT));
            if (index >= 0) days.add(index);
        }
        Matcher clock = CLOCK.matcher(normalized);
        while (clock.find()) {
            clocks.add(canonicalTime(clock));
        }
        Matcher number = NUMBER.matcher(clock.replaceAll(" "));
        while (number.find()) numbers.add(number.group().replace(",", ""));
        Matcher floor = FLOOR.matcher(normalized);
        while (floor.find()) {
            int digit = floor.group(1) != null ? "一二三四五六七八九".indexOf(floor.group(1))
                    : "일이삼사오육칠팔구".indexOf(floor.group(2));
            numbers.add(Integer.toString(digit + 1));
        }
    }

    // Keep ambiguous clocks and real intervals intact. For an explicit A -> B reschedule,
    // give the model only the current clock so it cannot mistake the change for a range.
    static String prepare(String text) {
        Matcher clock = CLOCK.matcher(text);
        StringBuilder result = new StringBuilder();
        int end = 0;
        int previous = -1;
        while (clock.find()) {
            String between = text.substring(end, clock.start());
            boolean explicit = clock.group(1) != null || clock.group(6) != null;
            if (previous >= 0 && between.indexOf('\n') == -1 && (explicit || clock.group(3) != null)
                    && (between.trim().equals("から") || between.trim().equals("에서"))
                    && CHANGE.matcher(text).region(clock.end(), text.length()).lookingAt()) {
                result.setLength(previous);
            } else {
                result.append(between);
            }
            previous = result.length();
            result.append(clock.group());
            end = clock.end();
        }
        return end == 0 ? text : result.append(text, end, text.length()).toString();
    }

    static String canonicalTime(Matcher clock) {
        int hour = switch (clock.group(2)) {
            case "一", "한" -> 1;
            case "二", "兩", "两", "두" -> 2;
            case "三", "세" -> 3;
            case "四", "네" -> 4;
            case "五", "다섯" -> 5;
            case "六", "여섯" -> 6;
            case "七", "일곱" -> 7;
            case "八", "여덟" -> 8;
            case "九", "아홉" -> 9;
            case "十", "열" -> 10;
            case "十一", "열한" -> 11;
            case "十二", "열두" -> 12;
            default -> Integer.parseInt(clock.group(2));
        };
        String marker = clock.group(1) != null ? clock.group(1) : clock.group(6);
        if (marker != null) {
            boolean pm = marker.equals("午後") || marker.equals("下午") || marker.equals("오후")
                    || marker.startsWith("P") || marker.startsWith("p");
            if (hour == 12) hour = 0;
            if (pm && hour < 12) hour += 12;
        }
        int minute = clock.group(3) != null ? Integer.parseInt(clock.group(3))
                : clock.group(4) != null ? Integer.parseInt(clock.group(4)) : clock.group(5) != null ? 30 : 0;
        return String.format(Locale.ROOT, "%02d:%02d", hour, minute);
    }

    boolean accepts(String output) {
        if (output.endsWith("…") || output.endsWith("...") || NOISE.matcher(output).find()) return false;
        int comma = Math.max(output.lastIndexOf('、'), output.lastIndexOf(','));
        if (comma >= 0) {
            String tail = output.substring(comma + 1).trim();
            if (tail.length() >= 5 && output.substring(0, comma).contains(tail)) return false;
        }
        JapaneseKoreanFacts result = new JapaneseKoreanFacts(output);
        if (request && !completed && result.completed && !result.request) return false;
        return clocks.containsAll(result.clocks) && numbers.containsAll(result.numbers)
                && (days.isEmpty() || days.containsAll(result.days));
    }
}
