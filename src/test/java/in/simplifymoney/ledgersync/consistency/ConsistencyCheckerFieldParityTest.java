package in.simplifymoney.ledgersync.consistency;

import in.simplifymoney.ledgersync.ledger.Categorizer;
import in.simplifymoney.ledgersync.model.Category;
import in.simplifymoney.ledgersync.model.Direction;
import in.simplifymoney.ledgersync.model.NormalizedTxn;
import in.simplifymoney.ledgersync.store.InMemoryDocumentStore;
import in.simplifymoney.ledgersync.store.SqlLedgerStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ConsistencyCheckerFieldParityTest {

    @TempDir
    Path tempDir;

    private SqlLedgerStore sqlStore;
    private InMemoryDocumentStore docStore;
    private NormalizedTxn txnA;
    private NormalizedTxn txnB;

    @BeforeEach
    void setUp() {
        sqlStore = new SqlLedgerStore(tempDir.resolve("parity_ledger"));
        sqlStore.migrate(Path.of("db", "migration"));
        // Clear seeded legacy rows so we control exact SQL <-> DocStore baseline
        try (var st = sqlStore.connection().createStatement()) {
            st.execute("DELETE FROM ledger");
        } catch (Exception e) {
            throw new RuntimeException(e);
        }

        docStore = new InMemoryDocumentStore();
        txnA = new NormalizedTxn(
                "1111", OffsetDateTime.parse("2026-07-10T10:00:00+05:30"),
                Direction.DEBIT, new BigDecimal("500.00"), Category.SPEND, "ALPHA STORE", List.of("m-a1"));
        txnB = new NormalizedTxn(
                "1111", OffsetDateTime.parse("2026-07-10T12:00:00+05:30"),
                Direction.CREDIT, new BigDecimal("1000.00"), Category.INCOME, "BETA PAY", List.of("m-b1"));

        for (NormalizedTxn t : Categorizer.categorize(List.of(txnA, txnB))) {
            sqlStore.save(t);
            docStore.writeTxn(t);
        }

        assertTrue(ConsistencyChecker.check(sqlStore, docStore, false).consistent(),
                "Clean baseline must be consistent");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> rawTxnItem(NormalizedTxn txn) {
        try {
            Field f = InMemoryDocumentStore.class.getDeclaredField("table");
            f.setAccessible(true);
            Map<String, Map<String, Map<String, Object>>> table =
                    (Map<String, Map<String, Map<String, Object>>>) f.get(docStore);
            String pk = InMemoryDocumentStore.txnPk(txn.accountLast4(), txn.occurredAt());
            String sk = InMemoryDocumentStore.txnSk(txn);
            return table.get(pk).get(sk);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    void detectsMerchantMismatchPerTxn() {
        rawTxnItem(txnA).put("merchant", "TAMPERED STORE");

        ConsistencyChecker.ConsistencyReport report = ConsistencyChecker.check(sqlStore, docStore, false);
        assertFalse(report.consistent(), "Must detect merchant mismatch between SQL and DocStore");
        assertTrue(report.discrepancies().stream().anyMatch(d ->
                        d.detail().toLowerCase().contains("merchant")
                                && d.detail().contains("ALPHA STORE")
                                && d.detail().contains("TAMPERED STORE")),
                "Discrepancy must name the merchant mismatch with both values");
    }

    @Test
    void detectsOccurredAtSecondMismatchPerTxn() {
        rawTxnItem(txnA).put("occurred_at", "2026-07-10T10:00:45+05:30");

        ConsistencyChecker.ConsistencyReport report = ConsistencyChecker.check(sqlStore, docStore, false);
        assertFalse(report.consistent(), "Must detect occurred_at mismatch even within the same TxnKey minute");
        assertTrue(report.discrepancies().stream().anyMatch(d ->
                        d.detail().toLowerCase().contains("occurred_at")
                                || d.detail().toLowerCase().contains("time")),
                "Discrepancy must describe the timestamp mismatch");
    }

    @Test
    void detectsCategoryMismatchEvenWhenCategoryTotalsMatchDocTxns() {
        // Tamper txnA category from SPEND -> INCOME AND adjust category totals to match the tampered doc txn
        docStore.tamperTxnCategory(txnA, Category.INCOME);
        docStore.setCategoryTotal("1111", Category.SPEND, new BigDecimal("0.00"), 0);
        docStore.setCategoryTotal("1111", Category.INCOME, new BigDecimal("1500.00"), 2);

        ConsistencyChecker.ConsistencyReport report = ConsistencyChecker.check(sqlStore, docStore, false);
        assertFalse(report.consistent(), "Must detect category mismatch against SQL even when doc totals self-agree");
        assertTrue(report.discrepancies().stream().anyMatch(d ->
                        d.detail().toLowerCase().contains("category")
                                && d.detail().contains("SPEND")
                                && d.detail().contains("INCOME")),
                "Discrepancy must name the category mismatch between SQL and DocStore");
    }

    @Test
    void detectsSourceMessageIdsMismatchPerTxn() {
        // Mutate doc txn source_message_ids to have an extra ID while leaving pointers unchanged
        rawTxnItem(txnA).put("source_message_ids", List.of("m-a1", "m-extra-in-doc"));

        ConsistencyChecker.ConsistencyReport report = ConsistencyChecker.check(sqlStore, docStore, false);
        assertFalse(report.consistent(), "Must detect source_message_ids mismatch per txn");
        assertTrue(report.discrepancies().stream().anyMatch(d ->
                        d.detail().contains("source_message_ids")
                                && d.detail().contains("m-extra-in-doc")),
                "Discrepancy must report source_message_ids mismatch naming the differing ID");
    }

    @Test
    void detectsMisdirectedPointerPointingToWrongTxn() {
        // m-a1 belongs to txnA, overwrite pointer MSG#m-a1 -> txnB (even when checking type explicitly)
        docStore.writePointer("m-a1", txnB);

        ConsistencyChecker.ConsistencyReport report = ConsistencyChecker.check(sqlStore, docStore, false);
        assertFalse(report.consistent(), "Must detect pointer resolving to the wrong transaction");

        // Also verify same-amount, same-direction wrong target is specifically flagged as MISDIRECTED_POINTER
        NormalizedTxn txnC = new NormalizedTxn(
                "2222", OffsetDateTime.parse("2026-07-10T10:00:00+05:30"),
                Direction.DEBIT, new BigDecimal("500.00"), Category.SPEND, "GAMMA STORE", List.of("m-c1"));
        sqlStore.save(txnC);
        docStore.writeTxn(txnC);
        docStore.writePointer("m-a1", txnC);

        ConsistencyChecker.ConsistencyReport sameAmtReport = ConsistencyChecker.check(sqlStore, docStore, false);
        assertFalse(sameAmtReport.consistent());
        assertTrue(sameAmtReport.discrepancies().stream().anyMatch(d ->
                        d.type() == ConsistencyChecker.DiscrepancyType.MISDIRECTED_POINTER
                                && "m-a1".equals(d.keyOrMessageId())),
                "Must flag m-a1 pointing to same-amount/same-direction wrong txn as MISDIRECTED_POINTER");
    }

    @Test
    void detectsDanglingPointerToMissingTxn() {
        NormalizedTxn ghost = new NormalizedTxn(
                "1111", OffsetDateTime.parse("2026-07-11T09:00:00+05:30"),
                Direction.DEBIT, new BigDecimal("99.00"), Category.SPEND, "GHOST", List.of("m-dangling"));
        docStore.writePointer("m-dangling", ghost);

        ConsistencyChecker.ConsistencyReport report = ConsistencyChecker.check(sqlStore, docStore, false);
        assertFalse(report.consistent(), "Must detect dangling pointer in DocStore");
        assertTrue(report.discrepancies().stream().anyMatch(d -> d.detail().contains("m-dangling")),
                "Discrepancy must name the dangling pointer message id");
    }

    @Test
    void detectsOrphanPointerNotInSql() {
        // Pointer MSG#m-orphan points to valid txnA, but m-orphan is NOT in SQL or txnA.sourceMessageIds
        docStore.writePointer("m-orphan", txnA);

        ConsistencyChecker.ConsistencyReport report = ConsistencyChecker.check(sqlStore, docStore, false);
        assertFalse(report.consistent(), "Must detect extra/orphan pointer in DocStore not present in SQL");
        assertTrue(report.discrepancies().stream().anyMatch(d -> d.detail().contains("m-orphan")),
                "Discrepancy must name the orphan pointer message id");
    }

    @Test
    void namesExtraDocumentPresentOnlyInDocStore() {
        NormalizedTxn extra = new NormalizedTxn(
                "1111", OffsetDateTime.parse("2026-07-15T18:30:00+05:30"),
                Direction.DEBIT, new BigDecimal("250.00"), Category.SPEND, "ROGUE CAFE", List.of("m-rogue-1"));
        docStore.writeTxn(extra);

        ConsistencyChecker.ConsistencyReport report = ConsistencyChecker.check(sqlStore, docStore, false);
        assertFalse(report.consistent());
        assertTrue(report.discrepancies().stream().anyMatch(d ->
                        d.detail().contains("ROGUE CAFE")
                                && d.detail().contains("250.00")
                                && d.detail().contains("m-rogue-1")),
                "Discrepancy must explicitly name the extra document in DocStore");
    }
}
