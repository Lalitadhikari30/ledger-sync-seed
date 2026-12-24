package in.simplifymoney.ledgersync.parse;

import in.simplifymoney.ledgersync.model.Direction;
import in.simplifymoney.ledgersync.model.RawMessage;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Bank transaction alert emails.
 *
 * Senders:
 * - alerts@hdfcbank.net
 * - alerts@icicibank.com
 *
 * Format:
 * Date: Wed, 01 Jul 2026 09:02:00 +0530
 * Subject: Transaction alert on your account
 *
 * Dear Customer,
 *
 * Your account ending 4821 has been debited with INR 2499.50.
 * Merchant / Remarks: IRCTC
 * Transaction reference: 6025047729
 *
 * This is a system generated email.
 */
public final class EmailParser implements MessageParser {

    public static final Set<String> ALLOWED_SENDERS = Set.of(
            "alerts@hdfcbank.net",
            "alerts@icicibank.com");

    private static final String AMT = "(?:Rs\\.?|INR)\\s*(?<amt>[0-9][0-9,]*(?:\\.[0-9]{1,2})?)\\.?";

    private static final Pattern TXN_LINE = Pattern.compile(
            "account ending (?<acct>\\d{4}) has been (?<dir>debited|credited) with " + AMT,
            Pattern.CASE_INSENSITIVE);

    private static final Pattern MERCHANT_LINE = Pattern.compile(
            "Merchant / Remarks:\\s*(?<merchant>[^\\r\\n]+)",
            Pattern.CASE_INSENSITIVE);

    @Override
    public boolean supports(RawMessage m) {
        return "email".equals(m.channel()) && ALLOWED_SENDERS.contains(m.sender());
    }

    @Override
    public ParseResult parseResult(RawMessage m) {
        if (!"email".equals(m.channel()) || !ALLOWED_SENDERS.contains(m.sender())) {
            return new ParseResult.Skipped("UNKNOWN_SENDER");
        }

        if (m.body() == null || m.body().isBlank()) {
            return new ParseResult.Skipped("MALFORMED");
        }

        try {
            if (Parsers.isFailedOrDeclined(m.body())) {
                return new ParseResult.Skipped("FAILED_TXN");
            }

            OffsetDateTime occurredAt = Dates.emailDate(m.body());
            if (occurredAt == null) {
                return new ParseResult.Skipped("NO_TEMPLATE");
            }

            Matcher txnMatcher = TXN_LINE.matcher(m.body());
            if (!txnMatcher.find()) {
                return new ParseResult.Skipped("NO_TEMPLATE");
            }

            Matcher merchantMatcher = MERCHANT_LINE.matcher(m.body());
            if (!merchantMatcher.find()) {
                return new ParseResult.Skipped("NO_TEMPLATE");
            }

            String acct = txnMatcher.group("acct");
            Direction dir = "debited".equalsIgnoreCase(txnMatcher.group("dir"))
                    ? Direction.DEBIT : Direction.CREDIT;
            BigDecimal amount = Amounts.parseAmount(txnMatcher.group("amt"));
            String merchant = merchantMatcher.group("merchant").trim();

            if (amount == null) {
                return new ParseResult.Skipped("NO_TEMPLATE");
            }

            return new ParseResult.Parsed(new ParsedTxn(
                    acct,
                    occurredAt,
                    dir,
                    amount,
                    merchant,
                    null,
                    m.messageId(),
                    false,
                    ParsedTxn.BalanceKind.NONE,
                    "email"));
        } catch (Exception e) {
            return new ParseResult.Skipped("MALFORMED");
        }
    }
}
