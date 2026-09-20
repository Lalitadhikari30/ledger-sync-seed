package in.simplifymoney.ledgersync.dynamo;

import in.simplifymoney.ledgersync.model.Category;
import in.simplifymoney.ledgersync.model.Direction;
import in.simplifymoney.ledgersync.model.NormalizedTxn;
import in.simplifymoney.ledgersync.store.DocumentStore;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@Tag("integration")
class DynamoDocumentStoreIT {

    private DynamoDocumentStore store;
    private String tableName;

    @BeforeEach
    void checkDynamoAndSetup() {
        String endpoint = System.getenv("DYNAMO_ENDPOINT");
        Assumptions.assumeTrue(endpoint != null && !endpoint.isBlank(),
                "Skipping integration test: DYNAMO_ENDPOINT environment variable is not set");

        // Verify endpoint is actually reachable within 1s
        boolean reachable = isReachable(endpoint);
        Assumptions.assumeTrue(reachable,
                "Skipping integration test: DYNAMO_ENDPOINT is set to " + endpoint + " but unreachable");

        tableName = "test_ledger_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        store = new DynamoDocumentStore(DynamoDocumentStore.createClient(endpoint), tableName);
        store.createTableIfNotExists();
    }

    private static boolean isReachable(String endpoint) {
        try {
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(800)).build();
            HttpRequest req = HttpRequest.newBuilder().uri(URI.create(endpoint)).timeout(Duration.ofMillis(800)).GET().build();
            client.send(req, HttpResponse.BodyHandlers.discarding());
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    @Test
    void testSingleTableOperationsEndToEnd() {
        OffsetDateTime t1 = OffsetDateTime.of(2026, 7, 10, 10, 0, 0, 0, ZoneOffset.ofHoursMinutes(5, 30));
        NormalizedTxn txn = new NormalizedTxn("4821", t1, Direction.DEBIT, new BigDecimal("100.00"), Category.SPEND, "SWIGGY", List.of("m-1"));
        store.writeTxn(txn);

        // Q1: query account month
        List<NormalizedTxn> list = store.queryAccountMonth("4821", "2026-07");
        assertEquals(1, list.size());
        assertEquals("SWIGGY", list.get(0).merchant());

        // Q2: category totals
        Map<Category, DocumentStore.CategoryTotal> totals = store.queryCategoryTotals("4821");
        assertTrue(totals.containsKey(Category.SPEND));
        assertEquals(new BigDecimal("100.00"), totals.get(Category.SPEND).totalAmount());

        // Q3: message pointer query + getItem
        Optional<NormalizedTxn> found = store.findByMessageId("m-1");
        assertTrue(found.isPresent());
        assertEquals("SWIGGY", found.get().merchant());

        // Merge path on duplicate txn
        NormalizedTxn dup = new NormalizedTxn("4821", t1, Direction.DEBIT, new BigDecimal("100.00"), Category.SPEND, "SWIGGY", List.of("m-2"));
        store.writeTxn(dup);

        // Totals must remain 100.00
        Map<Category, DocumentStore.CategoryTotal> totalsAfterDup = store.queryCategoryTotals("4821");
        assertEquals(new BigDecimal("100.00"), totalsAfterDup.get(Category.SPEND).totalAmount());
        assertEquals(1, totalsAfterDup.get(Category.SPEND).count());

        // Both pointers work
        assertTrue(store.findByMessageId("m-1").isPresent());
        assertTrue(store.findByMessageId("m-2").isPresent());

        // Atomic category update guarded by condition
        String sk = DynamoDocumentStore.txnSk(txn);
        store.updateCategory("4821", "2026-07", sk, Category.SPEND, Category.TRANSFER, new BigDecimal("100.00"));

        Map<Category, DocumentStore.CategoryTotal> totalsAfterUpdate = store.queryCategoryTotals("4821");
        assertEquals(new BigDecimal("0.00"), totalsAfterUpdate.get(Category.SPEND).totalAmount());
        assertEquals(new BigDecimal("100.00"), totalsAfterUpdate.get(Category.TRANSFER).totalAmount());

        // Rollback / failure when old category doesn't match
        assertThrows(TransactionCanceledException.class, () ->
                store.updateCategory("4821", "2026-07", sk, Category.SPEND, Category.INCOME, new BigDecimal("100.00")));
    }
}
