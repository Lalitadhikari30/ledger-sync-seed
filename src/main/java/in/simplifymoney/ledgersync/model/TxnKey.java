package in.simplifymoney.ledgersync.model;

import in.simplifymoney.ledgersync.parse.Dates;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;

/**
 * Deterministic SHA-256 transaction key derived from canonical identity fields:
 * (accountLast4, occurredAt truncated to minute in IST, direction, amount).
 */
public final class TxnKey {

    private TxnKey() {}

    public static OffsetDateTime truncateToMinute(OffsetDateTime at) {
        return at.withOffsetSameInstant(Dates.IST)
                .withSecond(0)
                .withNano(0);
    }

    public static String canonical(String accountLast4, OffsetDateTime occurredAt,
                                   Direction direction, BigDecimal amount) {
        return canonical(accountLast4, occurredAt, direction, amount, null);
    }

    public static String canonical(String accountLast4, OffsetDateTime occurredAt,
                                   Direction direction, BigDecimal amount, BigDecimal disambiguatingBalance) {
        OffsetDateTime min = truncateToMinute(occurredAt);
        String s = accountLast4 + "|" + min.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME) + "|"
                + direction.name() + "|" + amount.setScale(2);
        if (disambiguatingBalance != null) {
            s += "|bal=" + disambiguatingBalance.setScale(2);
        }
        return s;
    }

    public static String compute(String canonical) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(canonical.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(64);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException(e);
        }
    }

    public static String of(NormalizedTxn txn) {
        return compute(canonical(txn.accountLast4(), txn.occurredAt(), txn.direction(), txn.amount()));
    }
}
