package in.simplifymoney.ledgersync.parse;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Rupee amounts as banks write them.
 *
 * Handles the prefixes we see in practice — "Rs.", "Rs ", "INR " — and strips
 * the thousands separators before handing back a BigDecimal (scale 2).
 *
 * FIXED: the original AMOUNT pattern required exactly two decimal digits
 * ([0-9,]+\.[0-9]{2}), so "Rs.5" or "INR 18,000" did not match.
 * Amounts.first() would then scan forward and return the first .dd figure
 * it found — the stated balance. This was the root cause of INC-2026-09-11.
 *
 * The new design:
 * 1. Each parser template captures the amount in a named group.
 * 2. parseAmount() converts a raw captured string like "5" or "18,000" or
 *    "2,499.50" to BigDecimal scale 2.
 * 3. first() is kept but made safe: it skips matches that are preceded by
 *    balance labels (Avl Bal, Available Balance, BalAvl, Avl Limit).
 */
public final class Amounts {

    private Amounts() {}

    /** Amount grammar: optional Rs./INR prefix, digits with optional commas and optional 0-2 decimal digits. */
    private static final String AMOUNT_NUMBER = "([0-9][0-9,]*(?:\\.[0-9]{1,2})?)";

    /** Pattern with prefix for searching in text. */
    private static final Pattern AMOUNT_WITH_PREFIX =
            Pattern.compile("(?:Rs\\.?|INR)\\s?" + AMOUNT_NUMBER);

    /** Balance labels that precede a balance figure — matches here must be skipped by first(). */
    private static final Pattern BALANCE_LABEL = Pattern.compile(
            "(?:Avl\\s*Bal|Available\\s*Balance|BalAvl|Avl\\s*Limit)\\s*:?\\s*$",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern BALANCE = Pattern.compile(
            "(?:Avl\\s*Bal|Available\\s*Balance|BalAvl|Avl\\s*Limit)\\s*:?\\s*"
                    + "(?:Rs\\.?|INR)\\s?" + AMOUNT_NUMBER,
            Pattern.CASE_INSENSITIVE);

    /**
     * Parse a raw amount string already extracted by a template's capture group.
     * Accepts: "5", "20", "18,000", "2,499.50", "45,000.", "99.99", "15"
     *
     * Handles the trailing-full-stop trap in emails: "INR 45,000." where the
     * dot is sentence punctuation, not a decimal point.
     */
    public static BigDecimal parseAmount(String raw) {
        if (raw == null || raw.isEmpty()) return null;
        String s = raw.replace(",", "").trim();
        // Trailing dot with no decimal digits = sentence punctuation, not decimal
        if (s.endsWith(".") && !s.contains(".0") && s.indexOf('.') == s.length() - 1) {
            s = s.substring(0, s.length() - 1);
        }
        try {
            return new BigDecimal(s).setScale(2, RoundingMode.UNNECESSARY);
        } catch (ArithmeticException e) {
            // scale > 2 should not happen with valid bank amounts, but be safe
            return new BigDecimal(s).setScale(2, RoundingMode.HALF_UP);
        }
    }

    /**
     * The transaction amount: the first rupee figure in the message that is NOT
     * preceded by a balance label.
     *
     * Kept for backward compatibility but should be avoided in favor of
     * per-template capture groups which are safer.
     */
    public static BigDecimal first(String body) {
        Matcher m = AMOUNT_WITH_PREFIX.matcher(body);
        while (m.find()) {
            // Check if this match is preceded by a balance label
            String before = body.substring(0, m.start());
            if (BALANCE_LABEL.matcher(before).find()) {
                continue; // skip — this is a balance, not the transaction amount
            }
            return parseAmount(m.group(1));
        }
        return null;
    }

    /** The balance the bank quoted, if it quoted one (Avl Bal / Available Balance / BalAvl). */
    public static BigDecimal statedBalance(String body) {
        Matcher m = BALANCE.matcher(body);
        if (!m.find()) return null;
        return parseAmount(m.group(1));
    }

    private static final Pattern LIMIT_PATTERN = Pattern.compile(
            "Avl\\s*Limit\\s*:?\\s*(?:Rs\\.?|INR)\\s?" + AMOUNT_NUMBER,
            Pattern.CASE_INSENSITIVE);

    /** The available limit the bank quoted for a card, if it quoted one. */
    public static BigDecimal statedLimit(String body) {
        Matcher m = LIMIT_PATTERN.matcher(body);
        if (!m.find()) return null;
        return parseAmount(m.group(1));
    }
}
