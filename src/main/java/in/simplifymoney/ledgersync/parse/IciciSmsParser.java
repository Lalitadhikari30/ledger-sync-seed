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
 * Two formats:
 * V1: "Dear Customer, Acct XX9075 is debited with INR 2,750 on dd/MM/yyyy HH:mm. Info: MERCHANT. Avl Bal Rs.N"
 * V2: "ICICI Bank Acct XX9075 Dr INR 5 on dd-MMM-yyyy HH:mm; MERCHANT ref no NNNN. BalAvl Rs N"
 *
 * Amount is captured per-template to avoid INC-2026-09-11.
 */
public final class IciciSmsParser implements MessageParser {

    public static final String SENDER = "VM-ICICIB-T";

    /** Amount number: digits with optional commas and optional 0-2 decimal digits. */
    private static final String AMT = "(?:Rs\\.?|INR)\\s?(?<amt>[0-9][0-9,]*(?:\\.[0-9]{1,2})?)";

    private static final Pattern V1 = Pattern.compile(
            "Acct XX(?<acct>\\d{4}) is (?<dir>debited|credited) with " + AMT + " "
                    + "on (?<when>\\d{2}/\\d{2}/\\d{4} \\d{2}:\\d{2})\\. "
                    + "Info: (?<merchant>[^.]+)\\.");

    private static final Pattern V2 = Pattern.compile(
            "ICICI Bank Acct XX(?<acct>\\d{4}) (?<dir>Dr|Cr) " + AMT + " "
                    + "on (?<when>\\d{2}-\\w{3,4}-\\d{4} \\d{2}:\\d{2}); "
                    + "(?<merchant>.+?) ref no");

    @Override
    public boolean supports(RawMessage m) {
        return "sms".equals(m.channel()) && SENDER.equals(m.sender());
    }

    @Override
    public Optional<ParsedTxn> parse(RawMessage m) {
        Matcher v1 = V1.matcher(m.body());
        if (v1.find()) {
            BigDecimal amount = Amounts.parseAmount(v1.group("amt"));
            OffsetDateTime at = Dates.ist(v1.group("when"));
            if (amount == null || at == null) return Optional.empty();

            Direction d = "debited".equals(v1.group("dir")) ? Direction.DEBIT : Direction.CREDIT;
            return Optional.of(new ParsedTxn(v1.group("acct"), at, d, amount,
                    v1.group("merchant").trim(), Amounts.statedBalance(m.body()),
                    m.messageId()));
        }

        Matcher v2 = V2.matcher(m.body());
        if (v2.find()) {
            BigDecimal amount = Amounts.parseAmount(v2.group("amt"));
            OffsetDateTime at = Dates.ist(v2.group("when"));
            if (amount == null || at == null) return Optional.empty();

            Direction d = "Dr".equals(v2.group("dir")) ? Direction.DEBIT : Direction.CREDIT;
            return Optional.of(new ParsedTxn(v2.group("acct"), at, d, amount,
                    v2.group("merchant").trim(), Amounts.statedBalance(m.body()),
                    m.messageId()));
        }

        return Optional.empty();
    }
}
