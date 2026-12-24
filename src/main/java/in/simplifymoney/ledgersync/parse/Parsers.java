package in.simplifymoney.ledgersync.parse;

import in.simplifymoney.ledgersync.model.RawMessage;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** Picks the parser for a message. */
public final class Parsers {

    public static final Set<String> ALLOWED_SENDERS = Set.of(
            "AD-HDFCBK-S",
            "VM-ICICIB-T",
            "alerts@hdfcbank.net",
            "alerts@icicibank.com");

    private static final Pattern FAILED_OR_DECLINED = Pattern.compile(
            "\\b(?:failed|declined|unsuccessful|not completed|could not be (?:completed|processed)|unable to process)\\b"
                    + "|\\b(?:transaction|txn|payment)\\s+(?:was\\s+|has\\s+been\\s+)?rejected\\b",
            Pattern.CASE_INSENSITIVE);

    /** Returns true when a bank alert describes a failed, declined, or unsuccessful transaction. */
    public static boolean isFailedOrDeclined(String body) {
        return body != null && FAILED_OR_DECLINED.matcher(body).find();
    }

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
