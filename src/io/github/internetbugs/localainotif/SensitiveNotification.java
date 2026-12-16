package io.github.internetbugs.localainotif;

import java.util.regex.Pattern;

/** Match original fields, never rendered templates (which contain examples of codes and payments). */
final class SensitiveNotification {
    private SensitiveNotification() {}

    private static final Pattern MARKERS = Pattern.compile(
            "验证[码碼]|驗證碼|校验码|动态[码密口]|一次性密|确认码|安全码|登录码|登陆码|短信码|口令|密码|密碼"
            + "|取[件货餐票物][码碼]|提货码|核销码|兑换码|開櫃碼|开柜码|身份证|银行|信用卡|储蓄卡|尾号|账[号户]安全"
            + "|支付|扣款|还款|转账|转入|转出|收款|汇款|退款|入账|到账|账户余额|可用余额|账单|交易金额"
            + "|(?:消费|支出|收入|提现|充值|余额).{0,16}[0-9￥¥]|[0-9]\\s*(?:元|人民币)|[￥¥$]\\s*\\d"
            + "|(?<![a-z])(?:otp|passcode|password|one[- ]time\\s+(?:code|pin)|(?:verification|security|login|"
            + "pick[- ]?up)\\s+code|bank\\s+account|credit\\s+card|debit\\s+card|transaction|payment|withdrawal|balance)(?![a-z])",
            Pattern.CASE_INSENSITIVE);

    static boolean matches(String... values) {
        for (String value : values) {
            if (value != null && MARKERS.matcher(value).find()) return true;
        }
        return false;
    }
}
