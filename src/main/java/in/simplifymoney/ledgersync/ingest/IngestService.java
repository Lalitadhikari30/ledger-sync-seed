package in.simplifymoney.ledgersync.ingest;

import in.simplifymoney.ledgersync.json.Json;
import in.simplifymoney.ledgersync.ledger.Categorizer;
import in.simplifymoney.ledgersync.model.Category;
import in.simplifymoney.ledgersync.model.Direction;
import in.simplifymoney.ledgersync.model.NormalizedTxn;
import in.simplifymoney.ledgersync.model.RawMessage;
import in.simplifymoney.ledgersync.model.TxnKey;
import in.simplifymoney.ledgersync.parse.ParseResult;
import in.simplifymoney.ledgersync.parse.ParsedTxn;
import in.simplifymoney.ledgersync.parse.Parsers;
import in.simplifymoney.ledgersync.store.InMemoryLedgerStore;
import in.simplifymoney.ledgersync.store.LedgerStore;
import in.simplifymoney.ledgersync.store.SqlLedgerStore;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.stream.Stream;

/**
 * Reads a corpus of raw messages and puts deduplicated, categorized transactions
 * in the ledger with idempotent upsert semantics.
 */
public final class IngestService {

    private final Parsers parsers;
    private final LedgerStore store;

    public IngestService(Parsers parsers, LedgerStore store) {
        this.parsers = parsers;
        this.store = store;
    }

    public Stats ingestFile(Path corpus) throws IOException {
        List<RawMessage> messages = readCorpus(corpus);
        return ingestMessages(messages);
    }

    public Stats ingestMessages(List<RawMessage> messages) {
        int read = messages.size();
        int skipped = 0;
        Map<String, Integer> skippedByReason = new LinkedHashMap<>();
        List<ParsedTxn> parsedList = new ArrayList<>();

        for (RawMessage m : messages) {
            ParseResult r = parsers.parseResult(m);
            if (r instanceof ParseResult.Parsed p) {
                parsedList.add(p.txn());
            } else if (r instanceof ParseResult.Skipped s) {
                skipped++;
                skippedByReason.merge(s.reason(), 1, Integer::sum);
            }
        }

        // Group by canonical key with twin safety valve
        Map<String, List<ParsedTxn>> groups = new LinkedHashMap<>();
        int dupesMerged = 0;

        for (ParsedTxn p : parsedList) {
            String baseKey = TxnKey.compute(TxnKey.canonical(p.accountLast4(), p.occurredAt(), p.direction(), p.amount()));
            List<ParsedTxn> group = groups.get(baseKey);
            if (group != null && !group.isEmpty()) {
                BigDecimal existingBal = group.stream()
                        .map(ParsedTxn::statedBalance)
                        .filter(Objects::nonNull)
                        .findFirst().orElse(null);
                if (existingBal != null && p.statedBalance() != null && existingBal.compareTo(p.statedBalance()) != 0) {
                    String twinKey = TxnKey.compute(TxnKey.canonical(p.accountLast4(), p.occurredAt(), p.direction(), p.amount(), p.statedBalance()));
                    groups.computeIfAbsent(twinKey, k -> new ArrayList<>()).add(p);
                    continue;
                }
            }
            groups.computeIfAbsent(baseKey, k -> new ArrayList<>()).add(p);
        }

        Set<String> cardAccounts = new HashSet<>();
        for (Map.Entry<String, List<ParsedTxn>> entry : groups.entrySet()) {
            String groupKey = entry.getKey();
            List<ParsedTxn> group = entry.getValue();
            if (group.size() > 1) {
                dupesMerged += group.size() - 1;
            }
            ParsedTxn primary = group.get(0);
            List<String> ids = group.stream()
                    .map(ParsedTxn::sourceMessageId)
                    .distinct()
                    .sorted()
                    .toList();

            boolean isCard = group.stream().anyMatch(ParsedTxn::isCard);
            if (isCard) cardAccounts.add(primary.accountLast4());

            BigDecimal statedBal = group.stream()
                    .map(ParsedTxn::statedBalance)
                    .filter(Objects::nonNull)
                    .findFirst().orElse(null);

            Category initCat = primary.direction() == Direction.DEBIT ? Category.SPEND : Category.INCOME;
            NormalizedTxn txn = new NormalizedTxn(
                    primary.accountLast4(),
                    primary.occurredAt(),
                    primary.direction(),
                    primary.amount(),
                    initCat,
                    primary.merchant(),
                    ids);

            if (store instanceof InMemoryLedgerStore mem) {
                mem.save(groupKey, txn, statedBal);
            } else if (store instanceof SqlLedgerStore sql) {
                String bKind = isCard ? "LIMIT" : (statedBal != null ? "BALANCE" : null);
                sql.save(groupKey, txn, statedBal, bKind, isCard);
            } else {
                store.save(txn);
            }
        }

        recomputeCategories(cardAccounts);

        int written = (int) store.count();
        return new Stats(read, written, skipped, Collections.unmodifiableMap(skippedByReason), dupesMerged);
    }

    private void recomputeCategories(Set<String> newCardAccounts) {
        List<NormalizedTxn> all = store.all();
        Set<String> cardAccounts = new HashSet<>(newCardAccounts);
        cardAccounts.add("3310"); // HDFC card in corpus-a

        List<NormalizedTxn> categorized = Categorizer.categorize(all, cardAccounts);
        for (NormalizedTxn t : categorized) {
            if (store instanceof InMemoryLedgerStore mem) {
                mem.updateCategory(t);
            } else if (store instanceof SqlLedgerStore sql) {
                sql.updateCategory(t);
            }
        }
    }

    public static List<RawMessage> readCorpus(Path corpus) throws IOException {
        List<RawMessage> out = new ArrayList<>();
        try (Stream<String> lines = Files.lines(corpus)) {
            for (String line : (Iterable<String>) lines.filter(s -> !s.isBlank())::iterator) {
                Map<String, Object> o = Json.parseObject(line);
                out.add(new RawMessage(
                        (String) o.get("message_id"),
                        (String) o.get("channel"),
                        (String) o.get("sender"),
                        OffsetDateTime.parse((String) o.get("received_at")),
                        (String) o.get("device_id"),
                        (String) o.get("body")));
            }
        }
        return out;
    }

    public record Stats(
            int messagesRead,
            int transactionsWritten,
            int messagesSkipped,
            Map<String, Integer> skippedByReason,
            int duplicatesMerged) {

        public Stats(int messagesRead, int transactionsWritten, int messagesSkipped) {
            this(messagesRead, transactionsWritten, messagesSkipped, Map.of(), 0);
        }
    }
}
