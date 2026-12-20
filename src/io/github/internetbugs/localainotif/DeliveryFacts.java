package io.github.internetbugs.localainotif;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Keep shipping, arrival and address-change times attached to their respective events. */
final class DeliveryFacts {
    private static final String AM_PM = "[ap]\\.? *m(?![a-z])";
    private static final Pattern CLOCK = Pattern.compile(
            "(?i)(?<![0-9])(?:(午前|午後|上午|下午|오전|오후) *)?"
            + "([0-9]{1,2}|十[一二]?|[一二三四五六七八九兩两]|열한|열두|한|두|세|네|다섯|여섯|일곱|여덟|아홉|열) *"
            + "(?:: *([0-9]{2})(?![0-9])|(?:時(?!間)|点|點|시(?!간))(?: *([0-9]{1,2}) *(?:分|분)| *(半|반))?"
            + "|(?=" + AM_PM + "))(?: *(" + AM_PM + "))?");
    private static final Pattern PARCEL = Pattern.compile(
            "(?i)包裹|快[递遞]|[发發]货|發貨|出貨|寄出|発送|お届け|발송|택배|배송|\\b(?:parcel|package|shipment|courier|order)\\b");
    private static final Pattern CLAUSE = Pattern.compile(
            "[\\n。！？!?，,；;]+|\\.(?!\\d)|\\s+(?:and|but|then)\\s+");
    private static final Pattern EVENT = Pattern.compile(
            "(发货|發貨|出货|出貨|寄出|発送|出荷|발송|출고|\\b(?:ship|dispatch)(?:s|ped|ed|ping|ing)?\\b)"
            + "|(送[达達]|抵[达達]|到[达達]|到[货貨]|お届け|届[くきい]|到着|配達(?!先)|도착|배송 *완료"
            + "|\\b(?:arriv(?:e[ds]?|ing|al)|deliver(?:ed|s|y(?! address))?|due)\\b)"
            + "|(改址|地址|[联聯][系絡]|配達先|お届け先|連絡|배송지|연락|\\b(?:address|contact)\\b)");
    private static final Pattern FUTURE = Pattern.compile(
            "将|將|预计|預計|予定|예정|\\b(?:will|expected|should|scheduled)\\b");
    private static final Pattern DONE = Pattern.compile(
            "已|済|されました|完了|완료|되었|됐|\\b(?:shipped|dispatched|arrived|delivered)\\b");
    private static final Pattern DAY = Pattern.compile(
            "明天|明日|明早|明晚|明晨|今日|今天|本日|今晚|今早|昨天|昨日|后天|後天|明後日|"
            + "오늘|내일|어제|모레|\\b(?:today|tomorrow|yesterday|tonight)\\b");
    private static final Pattern PERIOD = Pattern.compile(
            "今晚|明晚|晚上|晚间|晚間|今早|明早|明晨|早上|上午|下午|午前|午後|오전|오후|\\b(?:morning|evening|afternoon|tonight)\\b");
    private static final Pattern TRADITIONAL = Pattern.compile("預計|送達|訂單|訂購|變更|聯絡|發貨|出貨");
    private static final Pattern SIMPLIFIED = Pattern.compile("预计|送达|订单|订购|变更|联系|发货|出货");

    private enum Event { SHIP, ARRIVE, ADDRESS }
    private record Claim(Event event, Set<String> times, boolean planned, boolean done) {
        boolean supports(Claim claim) {
            return event == claim.event && times.containsAll(claim.times)
                    && !(done && claim.planned) && !(planned && claim.done);
        }
    }

    private static final DeliveryFacts NONE = new DeliveryFacts(List.of(), false);
    private final List<Claim> source;
    private final boolean traditional;

    private DeliveryFacts(List<Claim> source, boolean traditional) {
        this.source = source;
        this.traditional = traditional;
    }

    static DeliveryFacts from(List<String> titles, List<String> bodies) {
        // A sender name alone must not turn an unrelated message into a shipping notification.
        StringBuilder source = new StringBuilder(String.join("\n", bodies));
        for (String title : titles) {
            if (PARCEL.matcher(title).find() && EVENT.matcher(title).find()) {
                source.append('\n').append(title);
            }
        }
        return from(source);
    }

    static DeliveryFacts from(CharSequence bodies) {
        if (!PARCEL.matcher(bodies).find()) return NONE;
        List<Claim> source = claims(bodies);
        if (source.stream().noneMatch(c -> c.event != Event.ADDRESS)) return NONE;
        return new DeliveryFacts(source, TRADITIONAL.matcher(bodies).find() && !SIMPLIFIED.matcher(bodies).find());
    }

    boolean accepts(String output) {
        if (this == NONE) return true;
        if (traditional && SIMPLIFIED.matcher(output).find()) return false;
        for (Claim claim : claims(output)) {
            if (source.stream().noneMatch(c -> c.supports(claim))) return false;
        }
        return true;
    }

    private static List<Claim> claims(CharSequence text) {
        List<Claim> result = new ArrayList<>();
        for (String clause : CLAUSE.split(Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT))) {
            Matcher match = EVENT.matcher(clause);
            Event previous = null;
            int start = 0, end = 0;
            while (match.find()) {
                Event current = match.group(1) != null ? Event.SHIP
                        : match.group(2) != null ? Event.ARRIVE : Event.ADDRESS;
                if (previous != null && previous != current) {
                    // In "已发货明天送达" the day precedes the second verb. In English it usually follows it.
                    int boundary = match.group().charAt(0) < 128 ? match.start() : end;
                    result.add(claim(previous, clause.substring(start, boundary)));
                    start = boundary;
                }
                previous = current;
                end = match.end();
            }
            if (previous != null) result.add(claim(previous, clause.substring(start)));
        }
        return result;
    }

    private static Claim claim(Event event, String text) {
        Set<String> times = new HashSet<>();
        Matcher day = DAY.matcher(text);
        while (day.find()) {
            times.add(switch (day.group()) {
                case "今天", "今日", "本日", "今晚", "今早", "오늘", "tonight" -> "today";
                case "明天", "明日", "明晚", "明早", "明晨", "내일" -> "tomorrow";
                case "昨天", "昨日", "어제" -> "yesterday";
                case "后天", "後天", "明後日", "모레" -> "day-after-tomorrow";
                default -> day.group();
            });
        }
        Matcher clock = CLOCK.matcher(text);
        while (clock.find()) times.add(canonicalTime(clock));
        Matcher period = PERIOD.matcher(clock.replaceAll(" "));
        while (period.find()) {
            times.add(switch (period.group()) {
                case "今晚", "明晚", "晚上", "晚间", "晚間", "tonight" -> "evening";
                case "今早", "明早", "明晨", "早上", "上午", "午前", "오전" -> "morning";
                case "下午", "午後", "오후" -> "afternoon";
                default -> period.group();
            });
        }
        boolean planned = times.contains("tomorrow") || times.contains("day-after-tomorrow") || FUTURE.matcher(text).find();
        return new Claim(event, times, planned, !planned && DONE.matcher(text).find());
    }

    private static String canonicalTime(Matcher clock) {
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
}
