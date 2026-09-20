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
 * Three shapes are in production:
 * V1 — single-sentence: "Rs.X debited from a/c **NNNN on dd-MM-yy at HH:mm to MERCHANT. Avl Bal: ..."
 * V2 — multi-line: "Sent INR X\nTo: MERCHANT\nOn: dd MMM yy HH:mm\nA/c: XXNNNN\n..."
 * CARD — "Rs X spent on HDFC Bank Card xNNNN at MERCHANT on dd-MM-yy HH:mm. Avl Limit: ..."
 *
 * Amount is now captured by each template's own group, not by Amounts.first().
 * This prevents the INC-2026-09-11 bug where whole-rupee amounts like "Rs.5"
 * would silently return the balance instead.
 */
public final class HdfcSmsParser implements MessageParser {

    public static final String SENDER = "AD-HDFCBK-S";

    /** Amount number pattern: digits with optional commas and optional 0-2 decimal digits. */
    private static final String AMT = "(?:Rs\\.?|INR)\\s?(?<amt>[0-9][0-9,]*(?:\\.[0-9]{1,2})?)";

    private static final Pattern V1 = Pattern.compile(
            AMT + " (?<dir>debited from|credited to) a/c \\*\\*(?<acct>\\d{4}) "
                    + "on (?<when>\\d{2}-\\d{2}-\\d{2}) at (?<time>\\d{2}:\\d{2}) "
                    + "(?:to|by) (?<merchant>.+?)\\."
                    + "(?:\\s|$|\\s*Avl)");

    private static final Pattern V2 = Pattern.compile(
            "^(?<dir>Sent|Received) " + AMT + "\\s*\\n(?:To|From): (?<merchant>.+?)\\n"
                    + "On: (?<when>\\d{2} \\w{3} \\d{2} \\d{2}:\\d{2})\\n"
                    + "A/c: XX(?<acct>\\d{4})",
            Pattern.DOTALL);

    private static final Pattern CARD = Pattern.compile(
            AMT + " spent on HDFC Bank Card x(?<acct>\\d{4}) at (?<merchant>.+?) "
                    + "on (?<when>\\d{2}-\\d{2}-\\d{2} \\d{2}:\\d{2})\\."
                    + "(?:\\s|$|\\s*Avl)");

    @Override
    public boolean supports(RawMessage m) {
        return "sms".equals(m.channel()) && SENDER.equals(m.sender());
    }

    @Override
    public Optional<ParsedTxn> parse(RawMessage m) {
        String body = m.body();

        Matcher v1 = V1.matcher(body);
        if (v1.find()) {
            Direction d = v1.group("dir").startsWith("debited")
                    ? Direction.DEBIT : Direction.CREDIT;
            BigDecimal amount = Amounts.parseAmount(v1.group("amt"));
            String when = v1.group("when") + " " + v1.group("time");
            return build(m, v1.group("acct"), when, d, amount, v1.group("merchant"), false);
        }

        Matcher v2 = V2.matcher(body);
        if (v2.find()) {
            Direction d = "Sent".equals(v2.group("dir"))
                    ? Direction.DEBIT : Direction.CREDIT;
            BigDecimal amount = Amounts.parseAmount(v2.group("amt"));
            return build(m, v2.group("acct"), v2.group("when"), d, amount, v2.group("merchant"), false);
        }

        Matcher card = CARD.matcher(body);
        if (card.find()) {
            BigDecimal amount = Amounts.parseAmount(card.group("amt"));
            return build(m, card.group("acct"), card.group("when"),
                    Direction.DEBIT, amount, card.group("merchant"), true);
        }

        return Optional.empty();
    }

    private Optional<ParsedTxn> build(RawMessage m, String acct, String when,
                                      Direction dir, BigDecimal amount, String merchant,
                                      boolean isCard) {
        OffsetDateTime at = Dates.ist(when);
        if (amount == null || at == null) return Optional.empty();
        return Optional.of(new ParsedTxn(acct, at, dir, amount, merchant.trim(),
                Amounts.statedBalance(m.body()), m.messageId()));
    }
}
