package in.simplifymoney.ledgersync.parse;

import in.simplifymoney.ledgersync.model.Direction;
import java.math.BigDecimal;
import java.time.OffsetDateTime;

/**
 * What a single message says, before anything has been decided about it.
 *
 * statedBalance is the account balance the bank quoted in the message, when it
 * quoted one. It may be null.
 *
 * isCard indicates whether this is a credit-card transaction (Avl Limit, not Avl Bal).
 * balanceKind indicates what kind of balance was quoted: BALANCE, LIMIT, or NONE.
 */
public record ParsedTxn(
        String accountLast4,
        OffsetDateTime occurredAt,
        Direction direction,
        BigDecimal amount,
        String merchant,
        BigDecimal statedBalance,
        String sourceMessageId,
        boolean isCard,
        BalanceKind balanceKind,
        String channel) {

    public enum BalanceKind { BALANCE, LIMIT, NONE }

    /** Convenience constructor for backward compatibility. */
    public ParsedTxn(String accountLast4, OffsetDateTime occurredAt, Direction direction,
                     BigDecimal amount, String merchant, BigDecimal statedBalance,
                     String sourceMessageId) {
        this(accountLast4, occurredAt, direction, amount, merchant, statedBalance,
                sourceMessageId, false, statedBalance != null ? BalanceKind.BALANCE : BalanceKind.NONE, "sms");
    }
}
