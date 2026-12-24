package in.simplifymoney.ledgersync.parse;

import in.simplifymoney.ledgersync.model.Direction;
import in.simplifymoney.ledgersync.model.RawMessage;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * HDFC Bank SMS.
 *
 * SENDER: AD-HDFCBK-S
 *
 * Three transaction formats:
 * - V1 one-liner: "Rs.5 debited from a/c **4821 on 04-07-26 at 07:19 to UPI/WATER CAN. Avl Bal: Rs.92,213.10. Not you? Call 18002586161"
 *   and credit "Rs.45,000.00 credited to a/c **4821 on 01-07-26 at 09:02 by SALARY CREDIT. Avl Bal: Rs.93,211.40"
 * - V2 multi-line: "Sent INR 5,000\nTo: IMPS/P2A/PARAG KAPOOR\nOn: 01 Aug 26 14:21\nA/c: XX4821\nAvailable Balance: INR 53768.76\n-HDFC Bank"
 *   and credit "Received INR1,899.67\nFrom: SALARY CREDIT\nOn: ..."
 * - CARD: "Rs 1,249.99 spent on HDFC Bank Card x3310 at BLINKIT on 03-07-26 11:51. Avl Limit: ..."
 *
 * Non-transaction SMS that must be rejected:
 * - OTP: "NNNN is your OTP for txn of Rs.X on HDFC Bank Card..."
 * - Balance enquiry: "Avl Bal in a/c **NNNN is Rs.X as on dd-MM-yy..."
 * - Future mandate: "E-mandate! Rs.X will be deducted from..."
 */
public final class HdfcSmsParser implements MessageParser {

    public static final String SENDER = "AD-HDFCBK-S";

    /** Amount number: digits with optional commas and optional 0-2 decimal digits. */
    private static final String AMT = "(?:Rs\\.?|INR)\\s?(?<amt>[0-9][0-9,]*(?:\\.[0-9]{1,2})?)";

    private static final Pattern V1 = Pattern.compile(
            "^" + AMT + "\\s+(?<dir>debited from|credited to) a/c \\*\\*(?<acct>\\d{4}) "
                    + "on (?<when>\\d{2}-\\d{2}-\\d{2}) at (?<time>\\d{2}:\\d{2}) "
                    + "(?:to|by) (?<merchant>.+?)\\.(?:\\s|$|\\s*Avl)");

    private static final Pattern V2 = Pattern.compile(
            "^(?<dir>Sent|Received)\\s+" + AMT + "\\s*\\n"
                    + "(?:To|From):\\s*(?<merchant>.+?)\\n"
                    + "On:\\s*(?<when>\\d{2}\\s+\\w{3}\\s+\\d{2}\\s+\\d{2}:\\d{2})\\n"
                    + "A/c:\\s*XX(?<acct>\\d{4})");

    private static final Pattern CARD = Pattern.compile(
            "^" + AMT + "\\s+spent on HDFC Bank Card x(?<acct>\\d{4}) "
                    + "at (?<merchant>.+?) "
                    + "on (?<when>\\d{2}-\\d{2}-\\d{2} \\d{2}:\\d{2})\\."
                    + "(?:\\s|$|\\s*Avl)");

    // Non-transaction patterns
    private static final Pattern OTP = Pattern.compile(
            "\\d{4,6} is your OTP|OTP for txn", Pattern.CASE_INSENSITIVE);
    private static final Pattern BALANCE_ENQUIRY = Pattern.compile(
            "^Avl Bal in a/c", Pattern.CASE_INSENSITIVE);
    private static final Pattern FUTURE_MANDATE = Pattern.compile(
            "^E-mandate!|will be deducted from", Pattern.CASE_INSENSITIVE);

    @Override
    public boolean supports(RawMessage m) {
        return "sms".equals(m.channel()) && SENDER.equals(m.sender());
    }

    @Override
    public ParseResult parseResult(RawMessage m) {
        if (!supports(m)) {
            return new ParseResult.Skipped("UNKNOWN_SENDER");
        }

        String body = m.body();
        if (body == null || body.isBlank()) {
            return new ParseResult.Skipped("MALFORMED");
        }

        try {
            if (OTP.matcher(body).find()) return new ParseResult.Skipped("OTP");
            if (BALANCE_ENQUIRY.matcher(body).find()) return new ParseResult.Skipped("BALANCE_ENQUIRY");
            if (FUTURE_MANDATE.matcher(body).find()) return new ParseResult.Skipped("FUTURE_MANDATE");
            if (Parsers.isFailedOrDeclined(body)) return new ParseResult.Skipped("FAILED_TXN");

        Matcher v1 = V1.matcher(body);
        if (v1.find()) {
            Direction dir = v1.group("dir").startsWith("deb") ? Direction.DEBIT : Direction.CREDIT;
            BigDecimal amount = Amounts.parseAmount(v1.group("amt"));
            Optional<ParsedTxn> txn = build(m, v1.group("acct"),
                    v1.group("when") + " " + v1.group("time"),
                    dir, amount, v1.group("merchant"), false);
            if (txn.isPresent()) return new ParseResult.Parsed(txn.get());
            return new ParseResult.Skipped("NO_TEMPLATE");
        }

        Matcher v2 = V2.matcher(body);
        if (v2.find()) {
            Direction dir = "Sent".equals(v2.group("dir")) ? Direction.DEBIT : Direction.CREDIT;
            BigDecimal amount = Amounts.parseAmount(v2.group("amt"));
            Optional<ParsedTxn> txn = build(m, v2.group("acct"), v2.group("when"),
                    dir, amount, v2.group("merchant"), false);
            if (txn.isPresent()) return new ParseResult.Parsed(txn.get());
            return new ParseResult.Skipped("NO_TEMPLATE");
        }

        Matcher card = CARD.matcher(body);
        if (card.find()) {
            BigDecimal amount = Amounts.parseAmount(card.group("amt"));
            Optional<ParsedTxn> txn = build(m, card.group("acct"), card.group("when"),
                    Direction.DEBIT, amount, card.group("merchant"), true);
            if (txn.isPresent()) return new ParseResult.Parsed(txn.get());
            return new ParseResult.Skipped("NO_TEMPLATE");
        }

        return new ParseResult.Skipped("NO_TEMPLATE");
        } catch (Exception e) {
            return new ParseResult.Skipped("MALFORMED");
        }
    }

    private Optional<ParsedTxn> build(RawMessage m, String acct, String when,
                                      Direction dir, BigDecimal amount, String merchant,
                                      boolean isCard) {
        OffsetDateTime at = Dates.ist(when);
        if (amount == null || at == null) return Optional.empty();

        BigDecimal balance;
        ParsedTxn.BalanceKind balanceKind;
        if (isCard) {
            balance = Amounts.statedLimit(m.body());
            balanceKind = balance != null ? ParsedTxn.BalanceKind.LIMIT : ParsedTxn.BalanceKind.NONE;
        } else {
            balance = Amounts.statedBalance(m.body());
            balanceKind = balance != null ? ParsedTxn.BalanceKind.BALANCE : ParsedTxn.BalanceKind.NONE;
        }
        return Optional.of(new ParsedTxn(acct, at, dir, amount, merchant.trim(),
                balance, m.messageId(), isCard, balanceKind, "sms"));
    }
}
