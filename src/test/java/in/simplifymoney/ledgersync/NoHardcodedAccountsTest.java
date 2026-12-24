package in.simplifymoney.ledgersync;

import in.simplifymoney.ledgersync.ingest.IngestService;
import in.simplifymoney.ledgersync.ledger.Categorizer;
import in.simplifymoney.ledgersync.model.Category;
import in.simplifymoney.ledgersync.model.Direction;
import in.simplifymoney.ledgersync.model.NormalizedTxn;
import in.simplifymoney.ledgersync.model.RawMessage;
import in.simplifymoney.ledgersync.parse.Dates;
import in.simplifymoney.ledgersync.parse.Parsers;
import in.simplifymoney.ledgersync.report.Reports;
import in.simplifymoney.ledgersync.store.InMemoryLedgerStore;
import in.simplifymoney.ledgersync.store.SqlLedgerStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class NoHardcodedAccountsTest {

    @Test
    void categorizerDoesNotHardcode3310AsCardAccount() {
        OffsetDateTime at = OffsetDateTime.parse("2026-07-10T10:00:00+05:30");
        NormalizedTxn upiSmall = new NormalizedTxn(
                "3310", at, Direction.DEBIT, new BigDecimal("50.00"),
                Category.SPEND, "UPI/TEA", List.of("m-card-1"));

        List<NormalizedTxn> result = Categorizer.categorize(List.of(upiSmall));
        assertEquals(Category.MICRO, result.get(0).category(),
                "1-arg Categorizer.categorize must not hardcode 3310 as a card account");
    }

    @Test
    void inMemoryIngestRemembersNon3310CardAccountAcrossBatches() {
        InMemoryLedgerStore store = new InMemoryLedgerStore();
        IngestService ingest = new IngestService(new Parsers(), store);

        // Batch 1: credit card ending 5544 spends Rs.50 at UPI/COFFEE (must remain SPEND)
        RawMessage cardMsg = new RawMessage("m-card-5544", "sms", "AD-HDFCBK-S",
                OffsetDateTime.now(Dates.IST), "dev-1",
                "Rs 50.00 spent on HDFC Bank Card x5544 at UPI/COFFEE on 10-07-26 10:00. Avl Limit: Rs.99,950.00.");
        ingest.ingestMessages(List.of(cardMsg));

        // Batch 2: unrelated bank message triggers recomputeCategories without card 5544 in batch
        RawMessage bankCredit = new RawMessage("m-bank-credit", "sms", "VM-ICICIB-T",
                OffsetDateTime.now(Dates.IST), "dev-1",
                "Dear Customer, Acct XX2233 is credited with INR 50.00 on 10/07/2026 10:01. Info: NEFT. Avl Bal Rs.5000.00 -ICICI Bank");
        ingest.ingestMessages(List.of(bankCredit));

        NormalizedTxn cardTxn = store.all().stream()
                .filter(t -> "5544".equals(t.accountLast4()))
                .findFirst().orElseThrow();
        assertEquals(Category.SPEND, cardTxn.category(),
                "Card account 5544 must not be reclassified as MICRO or TRANSFER when a later batch runs");
    }

    @Test
    void sqlIngestRemembersNon3310CardAccountAcrossBatches(@TempDir Path tempDir) {
        try (SqlLedgerStore store = new SqlLedgerStore(tempDir.resolve("ledger"))) {
            store.migrate(Path.of("db", "migration"));
            IngestService ingest = new IngestService(new Parsers(), store);

            RawMessage cardMsg = new RawMessage("m-card-5544", "sms", "AD-HDFCBK-S",
                    OffsetDateTime.now(Dates.IST), "dev-1",
                    "Rs 50.00 spent on HDFC Bank Card x5544 at UPI/COFFEE on 10-07-26 10:00. Avl Limit: Rs.99,950.00.");
            ingest.ingestMessages(List.of(cardMsg));

            RawMessage bankCredit = new RawMessage("m-bank-credit", "sms", "VM-ICICIB-T",
                    OffsetDateTime.now(Dates.IST), "dev-1",
                    "Dear Customer, Acct XX2233 is credited with INR 50.00 on 10/07/2026 10:01. Info: NEFT. Avl Bal Rs.5000.00 -ICICI Bank");
            ingest.ingestMessages(List.of(bankCredit));

            NormalizedTxn cardTxn = store.all().stream()
                    .filter(t -> "5544".equals(t.accountLast4()))
                    .findFirst().orElseThrow();
            assertEquals(Category.SPEND, cardTxn.category(),
                    "Card account 5544 must stay SPEND in SQL store across separate ingest batches");
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void reportsReconciliationDoesNotHardcodeExclude3310() {
        OffsetDateTime at = OffsetDateTime.parse("2026-07-10T10:00:00+05:30");
        NormalizedTxn txn = new NormalizedTxn(
                "3310", at, Direction.DEBIT, new BigDecimal("500.00"),
                Category.SPEND, "STORE", List.of("m-1"));

        Map<String, Object> doc = Reports.reconciliation(List.of(txn), Map.of(), null);
        Map<String, Object> accounts = (Map<String, Object>) doc.get("accounts");
        assertTrue(accounts.containsKey("3310"),
                "reconciliation without cardAccounts must not hardcode-exclude account 3310");
    }
}
