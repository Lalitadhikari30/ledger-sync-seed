package in.simplifymoney.ledgersync.parse;

import in.simplifymoney.ledgersync.model.Direction;
import in.simplifymoney.ledgersync.model.RawMessage;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * ICICI Bank SMS.
 *
 * SENDER: VM-ICICIB-T
 *
 * Two transaction formats:
 * V1: "Dear Customer, Acct XX9075 is debited with INR 2,750 on 07/07/2026 16:48. Info: APOLLO PHARMACY. Avl Bal Rs.54,797.58 -ICICI Bank"
 * V2: "ICICI Bank Acct XX9075 Dr INR 5 on 23-Jul-2026 18:41; UPI/BARBER ref no 154245459403. BalAvl Rs 52,841.30"
 *
 * Non-transaction: promos ("Get a pre-approved Personal Loan...")
 */
public final class IciciSmsParser implements MessageParser {

    public static final String SENDER = "VM-ICICIB-T";

    /** Amount number: digits with optional commas and optional 0-2 decimal digits. */
    private static final String AMT = "(?:Rs\\.?|INR)\\s?(?<amt>[0-9][0-9,]*(?:\\.[0-9]{1,2})?)";

    private static final Pattern V1 = Pattern.compile(
            "Acct XX(?<acct>\\d{4}) is (?<dir>debited|credited) with " + AMT + " "
                    + "on (?<when>\\d{2}/\\d{2}/\\d{4} \\d{2}:\\d{2})\\.\\s*"
                    + "Info: (?<merchant>[^.]+)\\.");

    private static final Pattern V2 = Pattern.compile(
            "ICICI Bank Acct XX(?<acct>\\d{4}) (?<dir>Dr|Cr) " + AMT + " "
                    + "on (?<when>\\d{2}-\\w{3,4}-\\d{4} \\d{2}:\\d{2});\\s*"
                    + "(?<merchant>.+?)\\s+ref no");

    private static final Pattern PROMO = Pattern.compile(
            "pre-approved|Personal Loan|Click to know more", Pattern.CASE_INSENSITIVE);

    @Override
    public boolean supports(RawMessage m) {
        return "sms".equals(m.channel()) && SENDER.equals(m.sender());
    }

    @Override
    public ParseResult parseResult(RawMessage m) {
        if (!supports(m)) {
            return new ParseResult.Skipped("UNKNOWN_SENDER");
        }

        if (m.body() == null || m.body().isBlank()) {
            return new ParseResult.Skipped("MALFORMED");
        }

        try {
            if (PROMO.matcher(m.body()).find()) {
                return new ParseResult.Skipped("PROMO");
            }
            if (Parsers.isFailedOrDeclined(m.body())) {
                return new ParseResult.Skipped("FAILED_TXN");
            }

            Matcher v1 = V1.matcher(m.body());
            if (v1.find()) {
                BigDecimal amount = Amounts.parseAmount(v1.group("amt"));
                OffsetDateTime at = Dates.ist(v1.group("when"));
                if (amount != null && at != null) {
                    Direction d = "debited".equalsIgnoreCase(v1.group("dir")) ? Direction.DEBIT : Direction.CREDIT;
                    BigDecimal balance = Amounts.statedBalance(m.body());
                    return new ParseResult.Parsed(new ParsedTxn(
                            v1.group("acct"),
                            at,
                            d,
                            amount,
                            v1.group("merchant").trim(),
                            balance,
                            m.messageId(),
                            false,
                            balance != null ? ParsedTxn.BalanceKind.BALANCE : ParsedTxn.BalanceKind.NONE,
                            "sms"));
                }
            }

            Matcher v2 = V2.matcher(m.body());
            if (v2.find()) {
                BigDecimal amount = Amounts.parseAmount(v2.group("amt"));
                OffsetDateTime at = Dates.ist(v2.group("when"));
                if (amount != null && at != null) {
                    Direction d = "Dr".equalsIgnoreCase(v2.group("dir")) ? Direction.DEBIT : Direction.CREDIT;
                    BigDecimal balance = Amounts.statedBalance(m.body());
                    return new ParseResult.Parsed(new ParsedTxn(
                            v2.group("acct"),
                            at,
                            d,
                            amount,
                            v2.group("merchant").trim(),
                            balance,
                            m.messageId(),
                            false,
                            balance != null ? ParsedTxn.BalanceKind.BALANCE : ParsedTxn.BalanceKind.NONE,
                            "sms"));
                }
            }

            return new ParseResult.Skipped("NO_TEMPLATE");
        } catch (Exception e) {
            return new ParseResult.Skipped("MALFORMED");
        }
    }
}
