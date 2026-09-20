package in.simplifymoney.ledgersync.backfill;

import in.simplifymoney.ledgersync.model.Category;
import in.simplifymoney.ledgersync.model.NormalizedTxn;
import in.simplifymoney.ledgersync.store.DocumentStore;
import in.simplifymoney.ledgersync.store.InMemoryDocumentStore;
import in.simplifymoney.ledgersync.store.SqlLedgerStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class BackfillIntegrationTest {

    @Test
    void testBackfillFromMigratedDatabase(@TempDir Path tempDir) throws Exception {
        Path dbPath = tempDir.resolve("migrated_ledger");
        InMemoryDocumentStore docStore = new InMemoryDocumentStore();

        try (SqlLedgerStore sqlStore = new SqlLedgerStore(dbPath)) {
            // Apply migrations V1, V2, V3
            sqlStore.migrate(Path.of("db", "migration"));

            // Run backfill
            BackfillService.BackfillReport report = BackfillService.run(sqlStore.connection(), docStore);

            // 10 distinct transactions post-deduplication
            assertEquals(10, report.documentsWritten());

            // Check suspect row flagged for m-legacy-0041 (water can 92213.10)
            assertFalse(report.suspectRows().isEmpty());
            assertTrue(report.suspectRows().stream().anyMatch(s -> s.merchant().contains("WATER CAN")));

            // Check that Q3 finds transaction from merged message IDs (e.g. m-legacy-0001 and m-legacy-0002)
            Optional<NormalizedTxn> swiggy1 = docStore.findByMessageId("m-legacy-0001");
            Optional<NormalizedTxn> swiggy2 = docStore.findByMessageId("m-legacy-0002");
            assertTrue(swiggy1.isPresent());
            assertTrue(swiggy2.isPresent());
            assertEquals("SWIGGY", swiggy1.get().merchant());
            assertEquals(swiggy1.get(), swiggy2.get());

            // Check that Q1 finds the July transactions
            List<NormalizedTxn> june4821 = docStore.queryAccountMonth("4821", "2026-06");
            assertFalse(june4821.isEmpty());

            // Verify category re-evaluations
            // UPI/CHAIWALA (30.00) must be reclassified as MICRO
            Optional<NormalizedTxn> chaiwala = docStore.findByMessageId("m-legacy-0014");
            assertTrue(chaiwala.isPresent());
            assertEquals(Category.MICRO, chaiwala.get().category());

            // Parag Kapoor transfer pair must be reclassified as TRANSFER
            Optional<NormalizedTxn> transferOut = docStore.findByMessageId("m-legacy-0023");
            Optional<NormalizedTxn> transferIn = docStore.findByMessageId("m-legacy-0024");
            assertTrue(transferOut.isPresent());
            assertTrue(transferIn.isPresent());
            assertEquals(Category.TRANSFER, transferOut.get().category());
            assertEquals(Category.TRANSFER, transferIn.get().category());
        }
    }

    @Test
    void testBackfillFromRawUnmigratedV2RowsWithDuplicateCollapsing(@TempDir Path tempDir) throws Exception {
        Path dbPath = tempDir.resolve("raw_v2_ledger");
        InMemoryDocumentStore docStore = new InMemoryDocumentStore();

        try (SqlLedgerStore sqlStore = new SqlLedgerStore(dbPath)) {
            Connection conn = sqlStore.connection();
            // Manually apply only V1 and V2 (raw 15 rows with duplicates)
            String v1 = Files.readString(Path.of("db", "migration", "V1__initial.sql"));
            String v2 = Files.readString(Path.of("db", "migration", "V2__seed.sql"));

            try (Statement st = conn.createStatement()) {
                for (String s : v1.split(";")) {
                    if (!s.isBlank()) st.execute(s);
                }
                for (String s : v2.split(";")) {
                    if (!s.isBlank()) st.execute(s);
                }
            }

            // Run backfill directly on raw rows
            BackfillService.BackfillReport report = BackfillService.run(conn, docStore);

            // 15 rows read from SQL, 5 duplicate rows collapsed into 10 unique documents
            assertEquals(15, report.rowsRead());
            assertEquals(5, report.duplicatesCollapsed());
            assertEquals(10, report.documentsWritten());

            // Suspect row m-legacy-0041 flagged
            assertEquals(1, report.suspectRows().size());
            assertEquals("UPI/WATER CAN", report.suspectRows().get(0).merchant());
        }
    }
}
