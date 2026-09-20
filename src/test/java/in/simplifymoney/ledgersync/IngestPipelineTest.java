package in.simplifymoney.ledgersync;

import in.simplifymoney.ledgersync.ingest.IngestService;
import in.simplifymoney.ledgersync.model.Category;
import in.simplifymoney.ledgersync.model.Direction;
import in.simplifymoney.ledgersync.model.NormalizedTxn;
import in.simplifymoney.ledgersync.model.RawMessage;
import in.simplifymoney.ledgersync.parse.Dates;
import in.simplifymoney.ledgersync.parse.Parsers;
import in.simplifymoney.ledgersync.store.InMemoryLedgerStore;
import in.simplifymoney.ledgersync.store.SqlLedgerStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class IngestPipelineTest {

    private final Path corpusPath = Path.of("fixtures/corpus-a.jsonl");

    @Test
    void ingestTwiceProducesIdenticalLedger() throws Exception {
        InMemoryLedgerStore store = new InMemoryLedgerStore();
        IngestService ingest = new IngestService(new Parsers(), store);

        IngestService.Stats s1 = ingest.ingestFile(corpusPath);
        assertEquals(256, s1.transactionsWritten());
        assertEquals(256, store.count());
        List<NormalizedTxn> firstRun = store.all();

        IngestService.Stats s2 = ingest.ingestFile(corpusPath);
        assertEquals(256, s2.transactionsWritten());
        assertEquals(256, store.count());
        List<NormalizedTxn> secondRun = store.all();

        assertEquals(firstRun.size(), secondRun.size());
        for (int i = 0; i < firstRun.size(); i++) {
            NormalizedTxn a = firstRun.get(i);
            NormalizedTxn b = secondRun.get(i);
            assertEquals(a.accountLast4(), b.accountLast4());
            assertEquals(a.occurredAt(), b.occurredAt());
            assertEquals(a.direction(), b.direction());
            assertEquals(a.amount(), b.amount());
            assertEquals(a.category(), b.category());
            assertEquals(a.sourceMessageIds(), b.sourceMessageIds());
        }
    }

    @Test
    void overlappingBatchesEqualFullUnion() throws Exception {
        List<RawMessage> all = IngestService.readCorpus(corpusPath);
        assertEquals(522, all.size());

        List<RawMessage> batchA = all.subList(0, 350);
        List<RawMessage> batchB = all.subList(200, 522);

        InMemoryLedgerStore storeSplit = new InMemoryLedgerStore();
        IngestService ingestSplit = new IngestService(new Parsers(), storeSplit);
        ingestSplit.ingestMessages(batchA);
        ingestSplit.ingestMessages(batchB);

        InMemoryLedgerStore storeFull = new InMemoryLedgerStore();
        IngestService ingestFull = new IngestService(new Parsers(), storeFull);
        ingestFull.ingestMessages(all);

        assertEquals(256, storeSplit.count());
        assertEquals(256, storeFull.count());
        assertEquals(storeFull.all(), storeSplit.all());
    }

    @Test
    void randomShuffleX20ProducesIdenticalLedger() throws Exception {
        List<RawMessage> all = IngestService.readCorpus(corpusPath);
        InMemoryLedgerStore storeReference = new InMemoryLedgerStore();
        new IngestService(new Parsers(), storeReference).ingestMessages(all);
        
        Comparator<NormalizedTxn> cmp = Comparator
                .comparing(NormalizedTxn::occurredAt)
                .thenComparing(NormalizedTxn::accountLast4)
                .thenComparing(NormalizedTxn::direction)
                .thenComparing(NormalizedTxn::amount);
        List<NormalizedTxn> expectedLedger = storeReference.all().stream().sorted(cmp).toList();

        Random rng = new Random(1337);
        for (int run = 0; run < 20; run++) {
            List<RawMessage> shuffled = new ArrayList<>(all);
            Collections.shuffle(shuffled, rng);

            InMemoryLedgerStore storeShuffled = new InMemoryLedgerStore();
            new IngestService(new Parsers(), storeShuffled).ingestMessages(shuffled);

            assertEquals(256, storeShuffled.count());
            List<NormalizedTxn> actualLedger = storeShuffled.all().stream().sorted(cmp).toList();
            assertEquals(expectedLedger.size(), actualLedger.size());
            for (int i = 0; i < expectedLedger.size(); i++) {
                assertEquals(expectedLedger.get(i).category(), actualLedger.get(i).category());
                assertEquals(expectedLedger.get(i).amount(), actualLedger.get(i).amount());
                assertEquals(expectedLedger.get(i).accountLast4(), actualLedger.get(i).accountLast4());
            }
        }
    }

    @Test
    void transferCounterpartArrivingInLaterBatchFlipsBothLegs() {
        InMemoryLedgerStore store = new InMemoryLedgerStore();
        IngestService ingest = new IngestService(new Parsers(), store);

        // Batch 1: Debit on 4821 of 8000.00
        RawMessage debitMsg = new RawMessage("m-deb-1", "sms", "AD-HDFCBK-S",
                OffsetDateTime.now(Dates.IST), "dev-1",
                "Rs.8000.00 debited from a/c **4821 on 05-07-26 at 11:00 to IMPS/TRANSFER. Avl Bal: Rs.50000.00.");

        ingest.ingestMessages(List.of(debitMsg));
        assertEquals(1, store.count());
        assertEquals(Category.SPEND, store.all().get(0).category());

        // Batch 2: Credit on 9075 of 8000.00 within 2 minutes
        RawMessage creditMsg = new RawMessage("m-cre-1", "sms", "VM-ICICIB-T",
                OffsetDateTime.now(Dates.IST), "dev-1",
                "Dear Customer, Acct XX9075 is credited with INR 8000.00 on 05/07/2026 11:02. Info: IMPS INWARD. Avl Bal Rs.60000.00 -ICICI Bank");

        ingest.ingestMessages(List.of(creditMsg));
        assertEquals(2, store.count());
        List<NormalizedTxn> txns = store.all();
        assertEquals(Category.TRANSFER, txns.get(0).category(), "Debit leg should flip to TRANSFER");
        assertEquals(Category.TRANSFER, txns.get(1).category(), "Credit leg should be TRANSFER");
    }

    @Test
    void sameMinuteTwinTransactionsWithDifferingBalancesStaySeparate() {
        InMemoryLedgerStore store = new InMemoryLedgerStore();
        IngestService ingest = new IngestService(new Parsers(), store);

        // Two debits in the exact same minute and amount, but differing stated balances
        RawMessage m1 = new RawMessage("m-twin-1", "sms", "AD-HDFCBK-S",
                OffsetDateTime.now(Dates.IST), "dev-1",
                "Rs.500.00 debited from a/c **4821 on 10-07-26 at 12:00 to UPI/MERCHANT. Avl Bal: Rs.45000.00.");
        RawMessage m2 = new RawMessage("m-twin-2", "sms", "AD-HDFCBK-S",
                OffsetDateTime.now(Dates.IST), "dev-1",
                "Rs.500.00 debited from a/c **4821 on 10-07-26 at 12:00 to UPI/MERCHANT. Avl Bal: Rs.44500.00.");

        ingest.ingestMessages(List.of(m1, m2));
        assertEquals(2, store.count(), "Differing balances should preserve distinct same-minute twin transactions");
    }

    @Test
    void sqlMigrationV1V2V3DeduplicationAndIdempotency(@TempDir Path tempDir) {
        Path dbFile = tempDir.resolve("test_migration");
        try (SqlLedgerStore store = new SqlLedgerStore(dbFile)) {
            // Apply migrations V1, V2, V3
            store.migrate(Path.of("db/migration"));

            // After V2 there were 15 rows with duplicates.
            // After V3 deduplication:
            // m-legacy-0001/0002/0001 (3 rows) -> 1 row
            // m-legacy-0007 (2 rows) -> 1 row
            // m-legacy-0014/0015 (2 rows) -> 1 row
            // m-legacy-0028/0029 (2 rows) -> 1 row
            // Net reduction of (2 + 1 + 1 + 1) = 5 duplicate rows removed -> exactly 10 distinct rows!
            assertEquals(10, store.count());

            // Re-run migration: must be idempotent
            assertDoesNotThrow(() -> store.migrate(Path.of("db/migration")));
            assertEquals(10, store.count());
        }
    }
}
