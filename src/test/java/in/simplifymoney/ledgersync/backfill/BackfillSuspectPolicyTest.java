package in.simplifymoney.ledgersync.backfill;

import in.simplifymoney.ledgersync.store.InMemoryDocumentStore;
import in.simplifymoney.ledgersync.store.SqlLedgerStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.*;

class BackfillSuspectPolicyTest {

    private SqlLedgerStore emptyMigratedStore(Path dbPath) {
        SqlLedgerStore sqlStore = new SqlLedgerStore(dbPath);
        sqlStore.migrate(Path.of("db", "migration"));
        try (Statement st = sqlStore.connection().createStatement()) {
            st.execute("DELETE FROM ledger");
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        return sqlStore;
    }

    @Test
    void flagsStatisticalOutlierWithoutMerchantKeywords(@TempDir Path tempDir) throws Exception {
        try (SqlLedgerStore sqlStore = emptyMigratedStore(tempDir.resolve("outlier_ledger"));
             Statement st = sqlStore.connection().createStatement()) {
            st.execute("""
                    INSERT INTO ledger (account_last4, occurred_at, direction, amount, category, merchant, source_message_ids, txn_key) VALUES
                    ('1111','2026-07-01T10:00:00+05:30','DEBIT',100.00,'SPEND','SHOP A','m-1','k1'),
                    ('1111','2026-07-02T10:00:00+05:30','DEBIT',200.00,'SPEND','SHOP B','m-2','k2'),
                    ('1111','2026-07-03T10:00:00+05:30','DEBIT',300.00,'SPEND','SHOP C','m-3','k3'),
                    ('1111','2026-07-04T10:00:00+05:30','DEBIT',400.00,'SPEND','SHOP D','m-4','k4'),
                    ('1111','2026-07-05T10:00:00+05:30','DEBIT',500.00,'SPEND','SHOP E','m-5','k5'),
                    ('1111','2026-07-06T10:00:00+05:30','DEBIT',92213.10,'SPEND','ACME CORP','m-6','k6')
                    """);

            InMemoryDocumentStore docStore = new InMemoryDocumentStore();
            BackfillService.BackfillReport report = BackfillService.run(sqlStore.connection(), docStore);

            assertTrue(report.suspectRows().stream().anyMatch(s -> "ACME CORP".equals(s.merchant())),
                    "Data-driven outlier check must flag 92213.10 on ACME CORP without relying on WATER/TEA/CHAI keywords");
            // Policy: flag-and-migrate (do not silently quarantine valid-schema outliers)
            assertEquals(6, report.documentsWritten(),
                    "Structurally valid flagged rows must still be migrated to preserve SQL<->DocStore parity");
        }
    }

    @Test
    void doesNotFalseFlagWaterMerchantWhenAmountMatchesDistribution(@TempDir Path tempDir) throws Exception {
        try (SqlLedgerStore sqlStore = emptyMigratedStore(tempDir.resolve("water_utility_ledger"));
             Statement st = sqlStore.connection().createStatement()) {
            st.execute("""
                    INSERT INTO ledger (account_last4, occurred_at, direction, amount, category, merchant, source_message_ids, txn_key) VALUES
                    ('1111','2026-07-01T10:00:00+05:30','DEBIT',10000.00,'SPEND','VENDOR A','m-1','k1'),
                    ('1111','2026-07-02T10:00:00+05:30','DEBIT',20000.00,'SPEND','VENDOR B','m-2','k2'),
                    ('1111','2026-07-03T10:00:00+05:30','DEBIT',30000.00,'SPEND','VENDOR C','m-3','k3'),
                    ('1111','2026-07-04T10:00:00+05:30','DEBIT',40000.00,'SPEND','VENDOR D','m-4','k4'),
                    ('1111','2026-07-05T10:00:00+05:30','DEBIT',55000.00,'SPEND','WATER UTILITY BOARD','m-5','k5')
                    """);

            InMemoryDocumentStore docStore = new InMemoryDocumentStore();
            BackfillService.BackfillReport report = BackfillService.run(sqlStore.connection(), docStore);

            assertTrue(report.suspectRows().isEmpty(),
                    "Keyword-based rule must be removed: 55000.00 WATER UTILITY BOARD is normal relative to 10k-40k debits");
        }
    }

    @Test
    void flagsRowWhoseAmountEqualsStatedBalance(@TempDir Path tempDir) throws Exception {
        try (SqlLedgerStore sqlStore = emptyMigratedStore(tempDir.resolve("bal_eq_amt_ledger"));
             Statement st = sqlStore.connection().createStatement()) {
            st.execute("""
                    INSERT INTO ledger (account_last4, occurred_at, direction, amount, category, merchant, source_message_ids, txn_key, stated_balance) VALUES
                    ('1111','2026-07-01T10:00:00+05:30','DEBIT',41234.56,'SPEND','MISC SHOP','m-1','k1',41234.56)
                    """);

            InMemoryDocumentStore docStore = new InMemoryDocumentStore();
            BackfillService.BackfillReport report = BackfillService.run(sqlStore.connection(), docStore);

            assertTrue(report.suspectRows().stream().anyMatch(s -> "MISC SHOP".equals(s.merchant())),
                    "Row whose amount equals stated_balance must be flagged as probable balance leakage");
        }
    }

    @Test
    void quarantinesStructurallyInvalidNonPositiveAmount(@TempDir Path tempDir) throws Exception {
        try (SqlLedgerStore sqlStore = emptyMigratedStore(tempDir.resolve("invalid_amt_ledger"));
             Statement st = sqlStore.connection().createStatement()) {
            st.execute("""
                    INSERT INTO ledger (account_last4, occurred_at, direction, amount, category, merchant, source_message_ids, txn_key) VALUES
                    ('1111','2026-07-01T10:00:00+05:30','DEBIT',0.00,'SPEND','ZERO ROW','m-1','k1'),
                    ('1111','2026-07-02T10:00:00+05:30','DEBIT',100.00,'SPEND','VALID ROW','m-2','k2')
                    """);

            InMemoryDocumentStore docStore = new InMemoryDocumentStore();
            BackfillService.BackfillReport report = BackfillService.run(sqlStore.connection(), docStore);

            assertEquals(1, report.suspectRows().size());
            assertEquals("ZERO ROW", report.suspectRows().get(0).merchant());
            assertEquals(1, report.documentsWritten(),
                    "Non-positive amount row must be quarantined and not written to DocumentStore");
            assertTrue(docStore.findByMessageId("m-1").isEmpty());
            assertTrue(docStore.findByMessageId("m-2").isPresent());
        }
    }
}
