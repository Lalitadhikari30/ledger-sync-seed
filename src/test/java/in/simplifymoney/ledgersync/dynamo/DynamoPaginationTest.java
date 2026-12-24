package in.simplifymoney.ledgersync.dynamo;

import in.simplifymoney.ledgersync.model.Category;
import in.simplifymoney.ledgersync.model.Direction;
import in.simplifymoney.ledgersync.model.NormalizedTxn;
import in.simplifymoney.ledgersync.store.DocumentStore;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.*;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class DynamoPaginationTest {

    private static Map<String, AttributeValue> txnItem(String acct, String occurredAt, String merchant,
                                                       String amount, String category, String msgId, String txnKey) {
        Map<String, AttributeValue> item = new LinkedHashMap<>();
        item.put("pk", AttributeValue.builder().s("ACCT#" + acct + "#2026-07").build());
        item.put("sk", AttributeValue.builder().s(occurredAt + "#" + txnKey).build());
        item.put("account_last4", AttributeValue.builder().s(acct).build());
        item.put("occurred_at", AttributeValue.builder().s(occurredAt).build());
        item.put("direction", AttributeValue.builder().s(Direction.DEBIT.name()).build());
        item.put("amount", AttributeValue.builder().n(amount).build());
        item.put("category", AttributeValue.builder().s(category).build());
        item.put("merchant", AttributeValue.builder().s(merchant).build());
        item.put("source_message_ids", AttributeValue.builder().ss(List.of(msgId)).build());
        item.put("txn_key", AttributeValue.builder().s(txnKey).build());
        item.put("item_type", AttributeValue.builder().s("TXN").build());
        return item;
    }

    private static Map<String, AttributeValue> totalItem(String acct, Category cat, String amount, long count) {
        return Map.of(
                "pk", AttributeValue.builder().s("ACCT#" + acct).build(),
                "sk", AttributeValue.builder().s("TOTAL#" + cat.name()).build(),
                "total_amount", AttributeValue.builder().n(amount).build(),
                "txn_count", AttributeValue.builder().n(String.valueOf(count)).build(),
                "item_type", AttributeValue.builder().s("CATEGORY_TOTAL").build()
        );
    }

    private static Map<String, AttributeValue> pointerItem(String msgId, String targetPk, String targetSk) {
        return Map.of(
                "pk", AttributeValue.builder().s("MSG#" + msgId).build(),
                "sk", AttributeValue.builder().s("TXN").build(),
                "target_pk", AttributeValue.builder().s(targetPk).build(),
                "target_sk", AttributeValue.builder().s(targetSk).build(),
                "item_type", AttributeValue.builder().s("POINTER").build()
        );
    }

    private static DynamoDbClient stubClient(
            java.util.function.Function<QueryRequest, QueryResponse> queryHandler,
            java.util.function.Function<ScanRequest, ScanResponse> scanHandler,
            java.util.function.Function<GetItemRequest, GetItemResponse> getHandler) {
        return (DynamoDbClient) Proxy.newProxyInstance(
                DynamoDbClient.class.getClassLoader(),
                new Class<?>[]{DynamoDbClient.class},
                (proxy, method, args) -> {
                    return switch (method.getName()) {
                        case "query" -> queryHandler.apply((QueryRequest) args[0]);
                        case "scan" -> scanHandler.apply((ScanRequest) args[0]);
                        case "getItem" -> getHandler.apply((GetItemRequest) args[0]);
                        case "close" -> null;
                        default -> throw new UnsupportedOperationException("Unexpected call: " + method.getName());
                    };
                });
    }

    @Test
    void queryAccountMonthFollowsLastEvaluatedKeyAcrossPages() {
        AtomicInteger calls = new AtomicInteger();
        var item1 = txnItem("1111", "2026-07-01T10:00:00+05:30", "MERCHANT_1", "10.00", "SPEND", "m-1", "k1");
        var item2 = txnItem("1111", "2026-07-02T10:00:00+05:30", "MERCHANT_2", "20.00", "SPEND", "m-2", "k2");
        Map<String, AttributeValue> cursor = Map.of(
                "pk", item1.get("pk"),
                "sk", item1.get("sk"));

        DynamoDbClient client = stubClient(req -> {
            int n = calls.incrementAndGet();
            if (n == 1) {
                assertFalse(req.hasExclusiveStartKey() && !req.exclusiveStartKey().isEmpty());
                return QueryResponse.builder()
                        .items(List.of(item1))
                        .scannedCount(5)
                        .count(1)
                        .lastEvaluatedKey(cursor)
                        .build();
            }
            assertEquals(cursor, req.exclusiveStartKey(), "Second query page must pass lastEvaluatedKey");
            return QueryResponse.builder()
                    .items(List.of(item2))
                    .scannedCount(3)
                    .count(1)
                    .build();
        }, req -> { throw new AssertionError("unexpected scan"); },
           req -> { throw new AssertionError("unexpected getItem"); });

        DynamoDocumentStore store = new DynamoDocumentStore(client, "ledger");
        List<NormalizedTxn> txns = store.queryAccountMonth("1111", "2026-07");

        assertEquals(2, calls.get(), "queryAccountMonth must fetch all pages until lastEvaluatedKey is empty");
        assertEquals(2, txns.size(), "queryAccountMonth must return items from every page");
        assertEquals(List.of("MERCHANT_1", "MERCHANT_2"), txns.stream().map(NormalizedTxn::merchant).toList());
    }

    @Test
    void queryCategoryTotalsFollowsLastEvaluatedKeyAcrossPages() {
        AtomicInteger calls = new AtomicInteger();
        Map<String, AttributeValue> cursor = Map.of(
                "pk", AttributeValue.builder().s("ACCT#1111").build(),
                "sk", AttributeValue.builder().s("TOTAL#SPEND").build());

        DynamoDbClient client = stubClient(req -> {
            int n = calls.incrementAndGet();
            if (n == 1) {
                return QueryResponse.builder()
                        .items(List.of(totalItem("1111", Category.SPEND, "100.00", 2)))
                        .scannedCount(1)
                        .count(1)
                        .lastEvaluatedKey(cursor)
                        .build();
            }
            assertEquals(cursor, req.exclusiveStartKey());
            return QueryResponse.builder()
                    .items(List.of(totalItem("1111", Category.INCOME, "500.00", 1)))
                    .scannedCount(1)
                    .count(1)
                    .build();
        }, req -> { throw new AssertionError("unexpected scan"); },
           req -> { throw new AssertionError("unexpected getItem"); });

        DynamoDocumentStore store = new DynamoDocumentStore(client, "ledger");
        Map<Category, DocumentStore.CategoryTotal> totals = store.queryCategoryTotals("1111");

        assertEquals(2, calls.get(), "queryCategoryTotals must paginate across pages");
        assertEquals(2, totals.size());
        assertEquals(new BigDecimal("100.00"), totals.get(Category.SPEND).totalAmount());
        assertEquals(new BigDecimal("500.00"), totals.get(Category.INCOME).totalAmount());
    }

    @Test
    void allTxnsFollowsLastEvaluatedKeyAcrossPages() {
        AtomicInteger calls = new AtomicInteger();
        var item1 = txnItem("1111", "2026-07-01T10:00:00+05:30", "MERCHANT_1", "10.00", "SPEND", "m-1", "k1");
        var item2 = txnItem("2222", "2026-07-02T10:00:00+05:30", "MERCHANT_2", "20.00", "SPEND", "m-2", "k2");
        Map<String, AttributeValue> cursor = Map.of("pk", item1.get("pk"), "sk", item1.get("sk"));

        DynamoDbClient client = stubClient(
                req -> { throw new AssertionError("unexpected query"); },
                req -> {
                    int n = calls.incrementAndGet();
                    if (n == 1) {
                        return ScanResponse.builder()
                                .items(List.of(item1))
                                .scannedCount(50)
                                .count(1)
                                .lastEvaluatedKey(cursor)
                                .build();
                    }
                    assertEquals(cursor, req.exclusiveStartKey());
                    return ScanResponse.builder()
                            .items(List.of(item2))
                            .scannedCount(40)
                            .count(1)
                            .build();
                },
                req -> { throw new AssertionError("unexpected getItem"); });

        DynamoDocumentStore store = new DynamoDocumentStore(client, "ledger");
        List<NormalizedTxn> txns = store.allTxns();

        assertEquals(2, calls.get(), "allTxns scan must paginate until lastEvaluatedKey is empty");
        assertEquals(2, txns.size());
    }

    @Test
    void allPointersFollowsLastEvaluatedKeyAcrossPages() {
        AtomicInteger calls = new AtomicInteger();
        var p1 = pointerItem("m-1", "ACCT#1111#2026-07", "sk1");
        var p2 = pointerItem("m-2", "ACCT#1111#2026-07", "sk2");
        Map<String, AttributeValue> cursor = Map.of("pk", p1.get("pk"), "sk", p1.get("sk"));

        DynamoDbClient client = stubClient(
                req -> { throw new AssertionError("unexpected query"); },
                req -> {
                    int n = calls.incrementAndGet();
                    if (n == 1) {
                        return ScanResponse.builder()
                                .items(List.of(p1))
                                .scannedCount(10)
                                .count(1)
                                .lastEvaluatedKey(cursor)
                                .build();
                    }
                    assertEquals(cursor, req.exclusiveStartKey());
                    return ScanResponse.builder()
                            .items(List.of(p2))
                            .scannedCount(10)
                            .count(1)
                            .build();
                },
                req -> { throw new AssertionError("unexpected getItem"); });

        DynamoDocumentStore store = new DynamoDocumentStore(client, "ledger");
        List<DocumentStore.PointerEntry> ptrs = store.allPointers();

        assertEquals(2, calls.get(), "allPointers scan must paginate until lastEvaluatedKey is empty");
        assertEquals(2, ptrs.size());
    }

    @Test
    void findByMessageIdFollowsLastEvaluatedKeyWhenFirstPageEmpty() {
        AtomicInteger queryCalls = new AtomicInteger();
        var p1 = pointerItem("m-1", "ACCT#1111#2026-07", "2026-07-01T04:30:00Z#k1");
        var item1 = txnItem("1111", "2026-07-01T10:00:00+05:30", "MERCHANT_1", "10.00", "SPEND", "m-1", "k1");
        Map<String, AttributeValue> cursor = Map.of(
                "pk", AttributeValue.builder().s("MSG#m-1").build(),
                "sk", AttributeValue.builder().s("OTHER").build());

        DynamoDbClient client = stubClient(req -> {
            int n = queryCalls.incrementAndGet();
            if (n == 1) {
                return QueryResponse.builder()
                        .items(List.of())
                        .scannedCount(1)
                        .count(0)
                        .lastEvaluatedKey(cursor)
                        .build();
            }
            assertEquals(cursor, req.exclusiveStartKey());
            return QueryResponse.builder()
                    .items(List.of(p1))
                    .scannedCount(1)
                    .count(1)
                    .build();
        }, req -> { throw new AssertionError("unexpected scan"); },
           req -> GetItemResponse.builder().item(item1).build());

        DynamoDocumentStore store = new DynamoDocumentStore(client, "ledger");
        Optional<NormalizedTxn> found = store.findByMessageId("m-1");

        assertEquals(2, queryCalls.get(), "findByMessageId must paginate pointer query");
        assertTrue(found.isPresent());
        assertEquals("MERCHANT_1", found.get().merchant());
    }

    @Test
    void metricsAggregateRealScannedCountAndCountAcrossPages() {
        AtomicInteger scanCalls = new AtomicInteger();
        Map<String, AttributeValue> cursor = Map.of(
                "pk", AttributeValue.builder().s("ACCT#1111#2026-07").build(),
                "sk", AttributeValue.builder().s("sk1").build());

        DynamoDbClient client = stubClient(
                req -> { throw new AssertionError("unexpected query"); },
                req -> {
                    int n = scanCalls.incrementAndGet();
                    assertEquals(Select.COUNT, req.select());
                    if (n == 1) {
                        return ScanResponse.builder()
                                .scannedCount(500)
                                .count(200)
                                .lastEvaluatedKey(cursor)
                                .build();
                    }
                    assertEquals(cursor, req.exclusiveStartKey());
                    return ScanResponse.builder()
                            .scannedCount(300)
                            .count(125)
                            .build();
                },
                req -> { throw new AssertionError("unexpected getItem"); });

        DynamoDocumentStore store = new DynamoDocumentStore(client, "ledger");
        DocumentStore.QueryMetrics metrics = store.scanCountMetrics("TXN");

        assertEquals(2, scanCalls.get());
        assertEquals(800, metrics.scannedCount());
        assertEquals(325, metrics.returnedCount());
    }

    @Test
    void restoresScale2WhenDynamoStripsTrailingZeros() {
        var item1 = txnItem("1111", "2026-07-01T10:00:00+05:30", "SWIGGY", "100", "SPEND", "m-1", "k1");
        var item2 = txnItem("1111", "2026-07-02T10:00:00+05:30", "AMAZON", "2499.5", "SPEND", "m-2", "k2");

        DynamoDbClient client = stubClient(req -> {
            if (req.keyConditionExpression().contains("begins_with")) {
                return QueryResponse.builder()
                        .items(List.of(totalItem("1111", Category.SPEND, "2599.5", 2)))
                        .scannedCount(1)
                        .count(1)
                        .build();
            }
            return QueryResponse.builder()
                    .items(List.of(item1, item2))
                    .scannedCount(2)
                    .count(2)
                    .build();
        }, req -> { throw new AssertionError("unexpected scan"); },
           req -> { throw new AssertionError("unexpected getItem"); });

        DynamoDocumentStore store = new DynamoDocumentStore(client, "ledger");
        List<NormalizedTxn> txns = store.queryAccountMonth("1111", "2026-07");
        assertEquals(2, txns.size());
        assertEquals(new BigDecimal("100.00"), txns.get(0).amount());
        assertEquals(new BigDecimal("2499.50"), txns.get(1).amount());

        Map<Category, DocumentStore.CategoryTotal> totals = store.queryCategoryTotals("1111");
        assertEquals(new BigDecimal("2599.50"), totals.get(Category.SPEND).totalAmount());
    }
}
