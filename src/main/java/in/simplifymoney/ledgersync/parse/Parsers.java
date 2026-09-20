package in.simplifymoney.ledgersync.parse;

import in.simplifymoney.ledgersync.model.RawMessage;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Picks the parser for a message. */
public final class Parsers {

    public static final Set<String> ALLOWED_SENDERS = Set.of(
            "AD-HDFCBK-S",
            "VM-ICICIB-T",
            "alerts@hdfcbank.net",
            "alerts@icicibank.com");

    private final List<MessageParser> parsers;

    public Parsers() {
        this(List.of(new HdfcSmsParser(), new IciciSmsParser(), new EmailParser()));
    }

    public Parsers(List<MessageParser> parsers) {
        this.parsers = List.copyOf(parsers);
    }

    public ParseResult parseResult(RawMessage m) {
        if (m == null || m.body() == null || m.sender() == null) {
            return new ParseResult.Skipped("MALFORMED");
        }
        if (!ALLOWED_SENDERS.contains(m.sender())) {
            return new ParseResult.Skipped("UNKNOWN_SENDER");
        }
        for (MessageParser p : parsers) {
            try {
                if (p.supports(m)) {
                    return p.parseResult(m);
                }
            } catch (Exception e) {
                return new ParseResult.Skipped("MALFORMED");
            }
        }
        return new ParseResult.Skipped("NO_TEMPLATE");
    }

    public Optional<ParsedTxn> parse(RawMessage m) {
        return parseResult(m).toOptional();
    }
}
