package in.simplifymoney.ledgersync.trace;

import in.simplifymoney.ledgersync.json.Json;
import in.simplifymoney.ledgersync.ledger.Categorizer;
import in.simplifymoney.ledgersync.model.Category;
import in.simplifymoney.ledgersync.model.NormalizedTxn;
import in.simplifymoney.ledgersync.model.RawMessage;
import in.simplifymoney.ledgersync.model.TxnKey;
import in.simplifymoney.ledgersync.parse.ParseResult;
import in.simplifymoney.ledgersync.parse.ParsedTxn;
import in.simplifymoney.ledgersync.parse.Parsers;
import in.simplifymoney.ledgersync.store.DocumentStore;
import in.simplifymoney.ledgersync.store.SqlLedgerStore;

import java.io.BufferedReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Traces the complete lifecycle of a message through the ingest pipeline:
 * raw input -> parser chosen -> parse result -> canonical key -> dedup outcome -> category -> storage.
 */
public final class TraceService {

    public static void trace(String messageId, Path corpusPath, SqlLedgerStore sqlStore, DocumentStore docStore) {
        System.out.println("================================================================================");
        System.out.printf(" MESSAGE LIFECYCLE TRACE: %s%n", messageId);
        System.out.println("================================================================================");

        // 1. Locate raw message
        RawMessage raw = findRawMessage(messageId, corpusPath);
        if (raw == null) {
            System.out.printf("[ERROR] Message ID '%s' not found in %s.%n", messageId, corpusPath);
            return;
        }

        System.out.println("1. RAW INPUT");
        System.out.printf("   Channel:    %s%n", raw.channel());
        System.out.printf("   Sender:     %s%n", raw.sender());
        System.out.printf("   Message ID: %s%n", raw.messageId());
        System.out.println("   Body:");
        for (String line : raw.body().split("\n")) {
            System.out.println("     | " + line);
        }
        System.out.println();

        // 2. Parser selection and parsing
        Parsers parsers = new Parsers();
        ParseResult result = parsers.parseResult(raw);

        System.out.println("2. PARSER & PARSE OUTCOME");
        if (result instanceof ParseResult.Skipped skipped) {
            System.out.printf("   Outcome: SKIPPED (Reason: %s)%n", skipped.reason());
            System.out.println("   Lifecycle ended at parser stage (non-transactional / unsupported sender).");
            System.out.println("================================================================================\n");
            return;
        }

        ParsedTxn parsed = ((ParseResult.Parsed) result).txn();
        System.out.println("   Outcome: PARSED");
        System.out.printf("   Account:     **%s (isCard=%b)%n", parsed.accountLast4(), parsed.isCard());
        System.out.printf("   Occurred At: %s%n", parsed.occurredAt().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
        System.out.printf("   Direction:   %s%n", parsed.direction());
        System.out.printf("   Amount:      Rs %s%n", parsed.amount().toPlainString());
        System.out.printf("   Merchant:    %s%n", parsed.merchant());
        System.out.printf("   Balance:     %s (%s)%n",
                parsed.statedBalance() != null ? "Rs " + parsed.statedBalance() : "None", parsed.balanceKind());
        System.out.println();

        // 3. Canonical Key
        String canonicalStr = TxnKey.canonical(parsed.accountLast4(), parsed.occurredAt(), parsed.direction(), parsed.amount());
        String keyHash = TxnKey.compute(canonicalStr);
        System.out.println("3. CANONICAL KEY");
        System.out.printf("   Canonical String: %s%n", canonicalStr);
        System.out.printf("   SHA-256 Hash:     %s%n", keyHash);
        System.out.println();

        // 4. Ingest & Deduplication Outcome
        List<NormalizedTxn> allSqlTxns = sqlStore.all();
        Optional<NormalizedTxn> existingSql = allSqlTxns.stream()
                .filter(t -> TxnKey.of(t).equals(keyHash))
                .findFirst();

        System.out.println("4. DEDUPLICATION OUTCOME");
        if (existingSql.isPresent()) {
            NormalizedTxn matched = existingSql.get();
            if (matched.sourceMessageIds().contains(messageId)) {
                if (matched.sourceMessageIds().size() > 1) {
                    System.out.printf("   Status: MERGED with duplicate messages: %s%n", matched.sourceMessageIds());
                } else {
                    System.out.println("   Status: INGESTED as distinct transaction.");
                }
            } else {
                System.out.printf("   Status: Collides with existing transaction %s (will merge on next ingest).%n", keyHash);
            }
        } else {
            System.out.println("   Status: New distinct transaction (not yet in SQL store).");
        }
        System.out.println();

        // 5. Categorization
        Category cat;
        if (existingSql.isPresent()) {
            cat = existingSql.get().category();
        } else {
            NormalizedTxn temp = new NormalizedTxn(parsed.accountLast4(), parsed.occurredAt(),
                    parsed.direction(), parsed.amount(), Category.SPEND, parsed.merchant(), List.of(messageId));
            Set<String> cardAccounts = parsed.isCard() ? Set.of(parsed.accountLast4()) : Set.of();
            cat = Categorizer.categorize(List.of(temp), cardAccounts).get(0).category();
        }

        System.out.println("5. CATEGORY ASSIGNMENT");
        System.out.printf("   Assigned Category: %s%n", cat);
        System.out.println();

        // 6. Storage Lookup Verification
        System.out.println("6. STORAGE STATUS");
        if (existingSql.isPresent()) {
            System.out.printf("   SQL Store:      PRESENT in ledger (source messages: %s)%n", existingSql.get().sourceMessageIds());
        } else {
            System.out.println("   SQL Store:      NOT PRESENT");
        }

        Optional<NormalizedTxn> docTxn = docStore.findByMessageId(messageId);
        if (docTxn.isPresent()) {
            System.out.printf("   Document Store: PRESENT via pointer MSG#%s -> %s%n", messageId, docTxn.get().merchant());
        } else {
            System.out.println("   Document Store: NO POINTER FOUND");
        }
        System.out.println("================================================================================\n");
    }

    private static RawMessage findRawMessage(String messageId, Path corpusPath) {
        if (!Files.exists(corpusPath)) return null;
        try (BufferedReader reader = Files.newBufferedReader(corpusPath)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.contains(messageId)) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> map = (Map<String, Object>) Json.parse(line);
                    if (messageId.equals(map.get("message_id"))) {
                        String rAtStr = (String) map.get("received_at");
                        OffsetDateTime receivedAt = rAtStr != null ? OffsetDateTime.parse(rAtStr) : OffsetDateTime.now();
                        return new RawMessage(
                                (String) map.get("message_id"),
                                (String) map.get("channel"),
                                (String) map.get("sender"),
                                receivedAt,
                                (String) map.get("device_id"),
                                (String) map.get("body")
                        );
                    }
                }
            }
        } catch (Exception ignored) {}
        return null;
    }
}
