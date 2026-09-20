package in.simplifymoney.ledgersync.parse;

import java.util.Optional;

/**
 * Result of attempting to parse a message: either a parsed transaction or a skipped reason.
 */
public sealed interface ParseResult {

    record Parsed(ParsedTxn txn) implements ParseResult {}

    record Skipped(String reason) implements ParseResult {}

    default boolean isParsed() {
        return this instanceof Parsed;
    }

    default Optional<ParsedTxn> toOptional() {
        if (this instanceof Parsed p) {
            return Optional.of(p.txn());
        }
        return Optional.empty();
    }
}
