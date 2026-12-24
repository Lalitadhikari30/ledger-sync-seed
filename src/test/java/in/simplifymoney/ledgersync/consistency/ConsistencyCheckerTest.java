package in.simplifymoney.ledgersync.consistency;

import in.simplifymoney.ledgersync.backfill.BackfillService;
import in.simplifymoney.ledgersync.ledger.Categorizer;
import in.simplifymoney.ledgersync.model.Category;
import in.simplifymoney.ledgersync.model.Direction;
import in.simplifymoney.ledgersync.model.NormalizedTxn;
import in.simplifymoney.ledgersync.store.DocumentStore;
import in.simplifymoney.ledgersync.store.InMemoryDocumentStore;
import in.simplifymoney.ledgersync.store.SqlLedgerStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class ConsistencyCheckerTest {

    @TempDir
    Path tempDir;

    private SqlLedgerStore sqlStore;
    private InMemoryDocumentStore docStore;

    @BeforeEach
    void setUp() throws Exception {
        Path dbPath = tempDir.resolve("consistency_test_ledger");
        sqlStore = new SqlLedgerStore(dbPath);
        sqlStore.migrate(Path.of("db", "migration"));

        docStore = new InMemoryDocumentStore();
        // Align legacy SQL categories with current categorization rules before backfill so
        // the baseline matches across every field (including category).
        for (NormalizedTxn t : Categorizer.categorize(sqlStore.all(), sqlStore.cardAccounts())) {
            sqlStore.updateCategory(t);
        }
        // Backfill initial state into docStore
        BackfillService.run(sqlStore.connection(), docStore);

        // Verify baseline consistency
        ConsistencyChecker.ConsistencyReport baseline = ConsistencyChecker.check(sqlStore, docStore, false);
        assertTrue(baseline.consistent(), "Initial baseline must be consistent");
    }

    // 1. Tamper with category total (corrupt N value) -> checker detects, repair fixes
    @Test
    void test1_tamperCategoryTotalDetectedAndRepaired() {
        docStore.tamperCategoryTotal("4821", Category.SPEND, new BigDecimal("99999.99"));

        ConsistencyChecker.ConsistencyReport check = ConsistencyChecker.check(sqlStore, docStore, false);
        assertFalse(check.consistent());
        assertTrue(check.discrepancies().stream().anyMatch(d -> d.type() == ConsistencyChecker.DiscrepancyType.CATEGORY_TOTAL_DRIFT));

        ConsistencyChecker.ConsistencyReport repair = ConsistencyChecker.check(sqlStore, docStore, true);
        assertTrue(repair.consistent());
        assertEquals(0, repair.unresolvableConflicts());

        // Verify total is restored
        ConsistencyChecker.ConsistencyReport postCheck = ConsistencyChecker.check(sqlStore, docStore, false);
        assertTrue(postCheck.consistent());
    }

    // 2. Delete a message pointer -> checker detects, repair fixes
    @Test
    void test2_deleteMessagePointerDetectedAndRepaired() {
        docStore.deletePointer("m-legacy-0001");
        assertTrue(docStore.findByMessageId("m-legacy-0001").isEmpty());

        ConsistencyChecker.ConsistencyReport check = ConsistencyChecker.check(sqlStore, docStore, false);
        assertFalse(check.consistent());
        assertTrue(check.discrepancies().stream().anyMatch(d -> d.type() == ConsistencyChecker.DiscrepancyType.MISSING_POINTER));

        ConsistencyChecker.ConsistencyReport repair = ConsistencyChecker.check(sqlStore, docStore, true);
        assertTrue(repair.consistent());
        assertTrue(docStore.findByMessageId("m-legacy-0001").isPresent());
    }

    // 3. Drop a txn from document store -> checker detects, repair re-writes
    @Test
    void test3_dropTxnFromDocumentStoreDetectedAndRepaired() {
        NormalizedTxn target = docStore.allTxns().get(0);
        docStore.dropTxn(target);

        ConsistencyChecker.ConsistencyReport check = ConsistencyChecker.check(sqlStore, docStore, false);
        assertFalse(check.consistent());
        assertTrue(check.discrepancies().stream().anyMatch(d -> d.type() == ConsistencyChecker.DiscrepancyType.MISSING_DOCUMENT_TXN));

        ConsistencyChecker.ConsistencyReport repair = ConsistencyChecker.check(sqlStore, docStore, true);
        assertTrue(repair.consistent());

        ConsistencyChecker.ConsistencyReport postCheck = ConsistencyChecker.check(sqlStore, docStore, false);
        assertTrue(postCheck.consistent());
    }

    // 4. Tamper with SQL row amount -> checker detects (flags as unresolvable conflict, does not blindly overwrite)
    @Test
    void test4_tamperSqlRowAmountDetectedAndFlaggedUnresolvable() throws Exception {
        try (PreparedStatement ps = sqlStore.connection().prepareStatement(
                "UPDATE ledger SET amount = 9999.00 WHERE id = 4")) {
            ps.executeUpdate();
        }

        ConsistencyChecker.ConsistencyReport check = ConsistencyChecker.check(sqlStore, docStore, false);
        assertFalse(check.consistent());
        assertTrue(check.discrepancies().stream().anyMatch(d -> d.type() == ConsistencyChecker.DiscrepancyType.DATA_CONFLICT));

        // Repair run must NOT overwrite SQL and must flag unresolvable conflict
        ConsistencyChecker.ConsistencyReport repair = ConsistencyChecker.check(sqlStore, docStore, true);
        assertFalse(repair.consistent());
        assertTrue(repair.unresolvableConflicts() > 0);
    }

    // 5. Tamper with SQL direction -> checker detects and flags unresolvable
    @Test
    void test5_tamperSqlDirectionDetectedAndFlagged() throws Exception {
        try (PreparedStatement ps = sqlStore.connection().prepareStatement(
                "UPDATE ledger SET direction = 'CREDIT' WHERE id = 4")) {
            ps.executeUpdate();
        }

        ConsistencyChecker.ConsistencyReport check = ConsistencyChecker.check(sqlStore, docStore, false);
        assertFalse(check.consistent());
        assertTrue(check.discrepancies().stream().anyMatch(d -> d.type() == ConsistencyChecker.DiscrepancyType.DATA_CONFLICT));
    }

    // 6. Tamper with DocStore category attribute on txn -> detects drift, repair re-aligns
    @Test
    void test6_tamperDocStoreTxnCategoryDetectedAndRepaired() {
        NormalizedTxn target = docStore.allTxns().get(0);
        docStore.tamperTxnCategory(target, Category.INCOME);

        ConsistencyChecker.ConsistencyReport check = ConsistencyChecker.check(sqlStore, docStore, false);
        assertFalse(check.consistent());
        assertTrue(check.discrepancies().stream().anyMatch(d -> d.type() == ConsistencyChecker.DiscrepancyType.CATEGORY_TOTAL_DRIFT));

        ConsistencyChecker.ConsistencyReport repair = ConsistencyChecker.check(sqlStore, docStore, true);
        assertTrue(repair.consistent());
    }

    // 7. Missing category total item in DocStore -> detects missing total, repair recreates
    @Test
    void test7_missingCategoryTotalDetectedAndRepaired() {
        // Set total to zero count and zero amount
        docStore.setCategoryTotal("4821", Category.MICRO, BigDecimal.ZERO, 0);

        ConsistencyChecker.ConsistencyReport check = ConsistencyChecker.check(sqlStore, docStore, false);
        assertFalse(check.consistent());
        assertTrue(check.discrepancies().stream().anyMatch(d -> d.type() == ConsistencyChecker.DiscrepancyType.CATEGORY_TOTAL_DRIFT));

        ConsistencyChecker.ConsistencyReport repair = ConsistencyChecker.check(sqlStore, docStore, true);
        assertTrue(repair.consistent());
    }

    // 8. Multiple message IDs: deleting second pointer is detected and restored
    @Test
    void test8_partialPointerDeletionDetectedAndRepaired() {
        // m-legacy-0001 and m-legacy-0002 both point to Swiggy
        docStore.deletePointer("m-legacy-0002");
        assertTrue(docStore.findByMessageId("m-legacy-0001").isPresent());
        assertTrue(docStore.findByMessageId("m-legacy-0002").isEmpty());

        ConsistencyChecker.ConsistencyReport check = ConsistencyChecker.check(sqlStore, docStore, false);
        assertFalse(check.consistent());
        assertTrue(check.discrepancies().stream().anyMatch(d -> "m-legacy-0002".equals(d.keyOrMessageId())));

        ConsistencyChecker.ConsistencyReport repair = ConsistencyChecker.check(sqlStore, docStore, true);
        assertTrue(repair.consistent());
        assertTrue(docStore.findByMessageId("m-legacy-0002").isPresent());
    }

    // 9. Tamper category total count (amount matches, but count is corrupted)
    @Test
    void test9_tamperCategoryTotalCountDetectedAndRepaired() {
        Map<Category, DocumentStore.CategoryTotal> totals = docStore.queryCategoryTotals("4821");
        DocumentStore.CategoryTotal microTot = totals.get(Category.MICRO);
        assertNotNull(microTot);

        // Corrupt only count (e.g. 99 instead of actual count)
        docStore.setCategoryTotal("4821", Category.MICRO, microTot.totalAmount(), 99L);

        ConsistencyChecker.ConsistencyReport check = ConsistencyChecker.check(sqlStore, docStore, false);
        assertFalse(check.consistent());
        assertTrue(check.discrepancies().stream().anyMatch(d -> d.type() == ConsistencyChecker.DiscrepancyType.CATEGORY_TOTAL_DRIFT));

        ConsistencyChecker.ConsistencyReport repair = ConsistencyChecker.check(sqlStore, docStore, true);
        assertTrue(repair.consistent());
    }

    // 10. Multiple simultaneous drifts (tampered total + missing pointer + dropped txn) -> repaired together
    @Test
    void test10_multipleSimultaneousDriftsDetectedAndRepaired() {
        // Drift 1: Corrupt category total
        docStore.tamperCategoryTotal("9075", Category.MICRO, new BigDecimal("777.77"));

        // Drift 2: Delete pointer
        docStore.deletePointer("m-legacy-0011");

        // Drift 3: Drop a transaction
        NormalizedTxn dropped = docStore.allTxns().get(2);
        docStore.dropTxn(dropped);

        ConsistencyChecker.ConsistencyReport check = ConsistencyChecker.check(sqlStore, docStore, false);
        assertFalse(check.consistent());
        assertTrue(check.discrepancies().size() >= 3);

        ConsistencyChecker.ConsistencyReport repair = ConsistencyChecker.check(sqlStore, docStore, true);
        assertTrue(repair.consistent());

        ConsistencyChecker.ConsistencyReport postCheck = ConsistencyChecker.check(sqlStore, docStore, false);
        assertTrue(postCheck.consistent());
    }
}
