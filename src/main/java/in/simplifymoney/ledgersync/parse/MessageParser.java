package in.simplifymoney.ledgersync.parse;

import in.simplifymoney.ledgersync.model.RawMessage;
import java.util.Optional;

public interface MessageParser {

    /** Cheap check: is this message one this parser knows how to read? */
    boolean supports(RawMessage m);

    /**
     * Read the message and return whether it was parsed or skipped with a reason.
     */
    ParseResult parseResult(RawMessage m);

    /**
     * Read the message.
     *
     * Returns empty when the message is not a transaction at all - an OTP, an
     * advert, a balance enquiry. Returning empty is a normal outcome, not an
     * error.
     */
    default Optional<ParsedTxn> parse(RawMessage m) {
        ParseResult r = parseResult(m);
        return r instanceof ParseResult.Parsed p ? Optional.of(p.txn()) : Optional.empty();
    }
}
