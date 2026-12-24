package in.simplifymoney.ledgersync.dynamo;

import in.simplifymoney.ledgersync.model.Category;
import in.simplifymoney.ledgersync.model.Direction;
import in.simplifymoney.ledgersync.model.NormalizedTxn;
import in.simplifymoney.ledgersync.model.TxnKey;
import in.simplifymoney.ledgersync.store.DocumentStore;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.*;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Single-table DynamoDB document store for ledger-sync.
 * Table name: ledger
 * Primary key: pk (S), sk (S)
 */
public class DynamoDocumentStore implements DocumentStore {

    private final DynamoDbClient client;
    private final String tableName;

    public DynamoDocumentStore(DynamoDbClient client, String tableName) {
        this.client = client;
        this.tableName = tableName;
    }

    public DynamoDocumentStore(String endpoint) {
        this(createClient(endpoint), "ledger");
    }

    public static DynamoDbClient createClient(String endpoint) {
        var builder = DynamoDbClient.builder()
                .region(Region.AP_SOUTH_1)
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create("fakeKeyId", "fakeSecretAccessKey")))
                .httpClient(UrlConnectionHttpClient.create());
        if (endpoint != null && !endpoint.isBlank()) {
            builder.endpointOverride(URI.create(endpoint));
        }
        return builder.build();
    }

    public DynamoDbClient getClient() {
        return client;
    }

    public String getTableName() {
        return tableName;
    }

    @Override
    public void verifyReachable() {
        client.listTables(r -> r.limit(1));
    }

    @Override
    public void createTableIfNotExists() {
        try {
            client.describeTable(r -> r.tableName(tableName));
        } catch (ResourceNotFoundException e) {
            client.createTable(CreateTableRequest.builder()
                    .tableName(tableName)
                    .keySchema(
                            KeySchemaElement.builder().attributeName("pk").keyType(KeyType.HASH).build(),
                            KeySchemaElement.builder().attributeName("sk").keyType(KeyType.RANGE).build()
                    )
                    .attributeDefinitions(
                            AttributeDefinition.builder().attributeName("pk").attributeType(ScalarAttributeType.S).build(),
                            AttributeDefinition.builder().attributeName("sk").attributeType(ScalarAttributeType.S).build()
                    )
                    .billingMode(BillingMode.PAY_PER_REQUEST)
                    .build());
        }
    }

    public static String txnPk(String accountLast4, OffsetDateTime occurredAt) {
        String ym = occurredAt.format(DateTimeFormatter.ofPattern("yyyy-MM"));
        return "ACCT#" + accountLast4 + "#" + ym;
    }

    public static String txnSk(NormalizedTxn txn) {
        String utcStr = txn.occurredAt().atZoneSameInstant(ZoneOffset.UTC).toInstant().toString();
        return utcStr + "#" + TxnKey.of(txn);
    }

    public static String categoryTotalPk(String accountLast4) {
        return "ACCT#" + accountLast4;
    }

    public static String categoryTotalSk(Category category) {
        return "TOTAL#" + category.name();
    }

    public static String pointerPk(String messageId) {
        return "MSG#" + messageId;
    }

    public static String pointerSk() {
        return "TXN";
    }

    @Override
    public void writeTxn(NormalizedTxn txn) {
        String tpk = txnPk(txn.accountLast4(), txn.occurredAt());
        String tsk = txnSk(txn);
        String now = OffsetDateTime.now(ZoneOffset.UTC).toString();

        Map<String, AttributeValue> txnItem = new LinkedHashMap<>();
        txnItem.put("pk", AttributeValue.builder().s(tpk).build());
        txnItem.put("sk", AttributeValue.builder().s(tsk).build());
        txnItem.put("account_last4", AttributeValue.builder().s(txn.accountLast4()).build());
        txnItem.put("occurred_at", AttributeValue.builder().s(txn.occurredAt().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)).build());
        txnItem.put("direction", AttributeValue.builder().s(txn.direction().name()).build());
        txnItem.put("amount", AttributeValue.builder().n(txn.amount().toPlainString()).build());
        txnItem.put("category", AttributeValue.builder().s(txn.category().name()).build());
        txnItem.put("merchant", AttributeValue.builder().s(txn.merchant()).build());
        txnItem.put("source_message_ids", AttributeValue.builder().ss(txn.sourceMessageIds()).build());
        txnItem.put("txn_key", AttributeValue.builder().s(TxnKey.of(txn)).build());
        txnItem.put("g_account_last4", AttributeValue.builder().s(txn.accountLast4()).build());
        txnItem.put("item_type", AttributeValue.builder().s("TXN").build());

        List<TransactWriteItem> items = new ArrayList<>();

        // 1. Put Txn item (guarded by attribute_not_exists to catch duplicates)
        items.add(TransactWriteItem.builder()
                .put(Put.builder()
                        .tableName(tableName)
                        .item(txnItem)
                        .conditionExpression("attribute_not_exists(pk) AND attribute_not_exists(sk)")
                        .build())
                .build());

        // 2. Update Category Total item
        String cpk = categoryTotalPk(txn.accountLast4());
        String csk = categoryTotalSk(txn.category());
        items.add(TransactWriteItem.builder()
                .update(Update.builder()
                        .tableName(tableName)
                        .key(Map.of("pk", AttributeValue.builder().s(cpk).build(),
                                    "sk", AttributeValue.builder().s(csk).build()))
                        .updateExpression("ADD total_amount :amt, txn_count :one SET last_updated = :now, item_type = :type")
                        .expressionAttributeValues(Map.of(
                                ":amt", AttributeValue.builder().n(txn.amount().toPlainString()).build(),
                                ":one", AttributeValue.builder().n("1").build(),
                                ":now", AttributeValue.builder().s(now).build(),
                                ":type", AttributeValue.builder().s("CATEGORY_TOTAL").build()
                        ))
                        .build())
                .build());

        // 3. Message pointers
        for (String mid : txn.sourceMessageIds()) {
            items.add(TransactWriteItem.builder()
                    .put(Put.builder()
                            .tableName(tableName)
                            .item(Map.of(
                                    "pk", AttributeValue.builder().s(pointerPk(mid)).build(),
                                    "sk", AttributeValue.builder().s(pointerSk()).build(),
                                    "target_pk", AttributeValue.builder().s(tpk).build(),
                                    "target_sk", AttributeValue.builder().s(tsk).build(),
                                    "item_type", AttributeValue.builder().s("POINTER").build()
                            ))
                            .build())
                    .build());
        }

        try {
            client.transactWriteItems(TransactWriteItemsRequest.builder().transactItems(items).build());
        } catch (TransactionCanceledException e) {
            // MERGE PATH: txn already exists.
            // Union message_ids, add missing pointers, never touch totals.
            GetItemResponse existing = client.getItem(GetItemRequest.builder()
                    .tableName(tableName)
                    .key(Map.of("pk", AttributeValue.builder().s(tpk).build(),
                                "sk", AttributeValue.builder().s(tsk).build()))
                    .build());

            if (existing.hasItem() && !existing.item().isEmpty()) {
                List<String> existingMsgs = existing.item().get("source_message_ids") != null
                        ? existing.item().get("source_message_ids").ss()
                        : List.of();

                List<String> missingMsgs = new ArrayList<>();
                for (String mid : txn.sourceMessageIds()) {
                    if (!existingMsgs.contains(mid)) {
                        missingMsgs.add(mid);
                    }
                }

                if (!missingMsgs.isEmpty()) {
                    // Update Txn item to add missing message ids
                    client.updateItem(UpdateItemRequest.builder()
                            .tableName(tableName)
                            .key(Map.of("pk", AttributeValue.builder().s(tpk).build(),
                                        "sk", AttributeValue.builder().s(tsk).build()))
                            .updateExpression("ADD source_message_ids :new_msgs")
                            .expressionAttributeValues(Map.of(
                                    ":new_msgs", AttributeValue.builder().ss(missingMsgs).build()
                            ))
                            .build());

                    // Add missing pointers
                    for (String mid : missingMsgs) {
                        client.putItem(PutItemRequest.builder()
                                .tableName(tableName)
                                .item(Map.of(
                                        "pk", AttributeValue.builder().s(pointerPk(mid)).build(),
                                        "sk", AttributeValue.builder().s(pointerSk()).build(),
                                        "target_pk", AttributeValue.builder().s(tpk).build(),
                                        "target_sk", AttributeValue.builder().s(tsk).build(),
                                        "item_type", AttributeValue.builder().s("POINTER").build()
                                ))
                                .build());
                    }
                }
            } else {
                throw e; // Reraise if cancellation was not due to existing txn
            }
        }
    }

    @Override
    public void updateCategory(String accountLast4, String yearMonth, String sk,
                               Category oldCategory, Category newCategory, BigDecimal amount) {
        if (oldCategory == newCategory) return;
        String tpk = "ACCT#" + accountLast4 + "#" + yearMonth;
        String now = OffsetDateTime.now(ZoneOffset.UTC).toString();

        TransactWriteItemsRequest req = TransactWriteItemsRequest.builder()
                .transactItems(
                        // 1. Update Txn item's category, guarded by category = :old_cat
                        TransactWriteItem.builder()
                                .update(Update.builder()
                                        .tableName(tableName)
                                        .key(Map.of("pk", AttributeValue.builder().s(tpk).build(),
                                                    "sk", AttributeValue.builder().s(sk).build()))
                                        .updateExpression("SET category = :new_cat")
                                        .conditionExpression("category = :old_cat")
                                        .expressionAttributeValues(Map.of(
                                                ":new_cat", AttributeValue.builder().s(newCategory.name()).build(),
                                                ":old_cat", AttributeValue.builder().s(oldCategory.name()).build()
                                        ))
                                        .build())
                                .build(),
                        // 2. Decrement old category total
                        TransactWriteItem.builder()
                                .update(Update.builder()
                                        .tableName(tableName)
                                        .key(Map.of("pk", AttributeValue.builder().s(categoryTotalPk(accountLast4)).build(),
                                                    "sk", AttributeValue.builder().s(categoryTotalSk(oldCategory)).build()))
                                        .updateExpression("ADD total_amount :neg_amt, txn_count :neg_one SET last_updated = :now")
                                        .expressionAttributeValues(Map.of(
                                                ":neg_amt", AttributeValue.builder().n(amount.negate().toPlainString()).build(),
                                                ":neg_one", AttributeValue.builder().n("-1").build(),
                                                ":now", AttributeValue.builder().s(now).build()
                                        ))
                                        .build())
                                .build(),
                        // 3. Increment new category total
                        TransactWriteItem.builder()
                                .update(Update.builder()
                                        .tableName(tableName)
                                        .key(Map.of("pk", AttributeValue.builder().s(categoryTotalPk(accountLast4)).build(),
                                                    "sk", AttributeValue.builder().s(categoryTotalSk(newCategory)).build()))
                                        .updateExpression("ADD total_amount :pos_amt, txn_count :pos_one SET last_updated = :now, item_type = :type")
                                        .expressionAttributeValues(Map.of(
                                                ":pos_amt", AttributeValue.builder().n(amount.toPlainString()).build(),
                                                ":pos_one", AttributeValue.builder().n("1").build(),
                                                ":now", AttributeValue.builder().s(now).build(),
                                                ":type", AttributeValue.builder().s("CATEGORY_TOTAL").build()
                                        ))
                                        .build())
                                .build()
                )
                .build();

        client.transactWriteItems(req);
    }

    private record PaginatedResult(List<Map<String, AttributeValue>> items, QueryMetrics metrics) {}

    private PaginatedResult executePaginatedQuery(QueryRequest.Builder builder) {
        List<Map<String, AttributeValue>> items = new ArrayList<>();
        long scannedCount = 0;
        long count = 0;
        Map<String, AttributeValue> startKey = null;
        do {
            if (startKey != null && !startKey.isEmpty()) {
                builder.exclusiveStartKey(startKey);
            }
            QueryResponse resp = client.query(builder.build());
            if (resp.hasItems()) {
                items.addAll(resp.items());
            }
            scannedCount += resp.scannedCount() != null ? resp.scannedCount() : 0L;
            count += resp.count() != null ? resp.count() : 0L;
            startKey = resp.hasLastEvaluatedKey() ? resp.lastEvaluatedKey() : null;
        } while (startKey != null && !startKey.isEmpty());
        return new PaginatedResult(items, new QueryMetrics(scannedCount, count));
    }

    private PaginatedResult executePaginatedScan(ScanRequest.Builder builder) {
        List<Map<String, AttributeValue>> items = new ArrayList<>();
        long scannedCount = 0;
        long count = 0;
        Map<String, AttributeValue> startKey = null;
        do {
            if (startKey != null && !startKey.isEmpty()) {
                builder.exclusiveStartKey(startKey);
            }
            ScanResponse resp = client.scan(builder.build());
            if (resp.hasItems()) {
                items.addAll(resp.items());
            }
            scannedCount += resp.scannedCount() != null ? resp.scannedCount() : 0L;
            count += resp.count() != null ? resp.count() : 0L;
            startKey = resp.hasLastEvaluatedKey() ? resp.lastEvaluatedKey() : null;
        } while (startKey != null && !startKey.isEmpty());
        return new PaginatedResult(items, new QueryMetrics(scannedCount, count));
    }

    @Override
    public List<NormalizedTxn> queryAccountMonth(String accountLast4, String yearMonth) {
        return queryAccountMonthWithMetrics(accountLast4, yearMonth).value();
    }

    @Override
    public QueryResult<List<NormalizedTxn>> queryAccountMonthWithMetrics(String accountLast4, String yearMonth) {
        String tpk = "ACCT#" + accountLast4 + "#" + yearMonth;
        PaginatedResult res = executePaginatedQuery(QueryRequest.builder()
                .tableName(tableName)
                .keyConditionExpression("pk = :pk")
                .expressionAttributeValues(Map.of(":pk", AttributeValue.builder().s(tpk).build()))
                .scanIndexForward(false)); // Newest first

        List<NormalizedTxn> result = new ArrayList<>();
        for (Map<String, AttributeValue> item : res.items()) {
            if (item.containsKey("item_type") && "TXN".equals(item.get("item_type").s())) {
                result.add(fromDynamoItem(item));
            }
        }
        return new QueryResult<>(result, res.metrics());
    }

    @Override
    public Map<Category, CategoryTotal> queryCategoryTotals(String accountLast4) {
        return queryCategoryTotalsWithMetrics(accountLast4).value();
    }

    @Override
    public QueryResult<Map<Category, CategoryTotal>> queryCategoryTotalsWithMetrics(String accountLast4) {
        String cpk = categoryTotalPk(accountLast4);
        PaginatedResult res = executePaginatedQuery(QueryRequest.builder()
                .tableName(tableName)
                .keyConditionExpression("pk = :pk and begins_with(sk, :prefix)")
                .expressionAttributeValues(Map.of(
                        ":pk", AttributeValue.builder().s(cpk).build(),
                        ":prefix", AttributeValue.builder().s("TOTAL#").build()
                )));

        Map<Category, CategoryTotal> result = new EnumMap<>(Category.class);
        for (Map<String, AttributeValue> item : res.items()) {
            String sk = item.get("sk").s();
            String catName = sk.substring("TOTAL#".length());
            Category cat = Category.valueOf(catName);
            BigDecimal amt = new BigDecimal(item.get("total_amount").n()).setScale(2, RoundingMode.UNNECESSARY);
            long count = Long.parseLong(item.get("txn_count").n());
            result.put(cat, new CategoryTotal(cat, amt, count));
        }
        return new QueryResult<>(result, res.metrics());
    }

    @Override
    public Optional<NormalizedTxn> findByMessageId(String messageId) {
        return findByMessageIdWithMetrics(messageId).value();
    }

    @Override
    public QueryResult<Optional<NormalizedTxn>> findByMessageIdWithMetrics(String messageId) {
        // Q3: Pointer Query (pk = MSG#{messageId}, sk = TXN) + GetItem (target_pk, target_sk)
        PaginatedResult ptrRes = executePaginatedQuery(QueryRequest.builder()
                .tableName(tableName)
                .keyConditionExpression("pk = :pk and sk = :sk")
                .expressionAttributeValues(Map.of(
                        ":pk", AttributeValue.builder().s(pointerPk(messageId)).build(),
                        ":sk", AttributeValue.builder().s(pointerSk()).build()
                )));

        long scanned = ptrRes.metrics().scannedCount();
        if (ptrRes.items().isEmpty()) {
            return new QueryResult<>(Optional.empty(), new QueryMetrics(scanned, 0));
        }

        Map<String, AttributeValue> ptr = ptrRes.items().get(0);
        String targetPk = ptr.get("target_pk").s();
        String targetSk = ptr.get("target_sk").s();

        GetItemResponse txnResp = client.getItem(GetItemRequest.builder()
                .tableName(tableName)
                .key(Map.of(
                        "pk", AttributeValue.builder().s(targetPk).build(),
                        "sk", AttributeValue.builder().s(targetSk).build()
                ))
                .build());
        scanned += 1;

        if (!txnResp.hasItem() || txnResp.item().isEmpty()) {
            return new QueryResult<>(Optional.empty(), new QueryMetrics(scanned, 0));
        }

        return new QueryResult<>(Optional.of(fromDynamoItem(txnResp.item())), new QueryMetrics(scanned, 1));
    }

    @Override
    public List<NormalizedTxn> allTxns() {
        PaginatedResult res = executePaginatedScan(ScanRequest.builder()
                .tableName(tableName)
                .filterExpression("item_type = :t")
                .expressionAttributeValues(Map.of(":t", AttributeValue.builder().s("TXN").build())));
        List<NormalizedTxn> list = new ArrayList<>();
        for (Map<String, AttributeValue> item : res.items()) {
            list.add(fromDynamoItem(item));
        }
        return list;
    }

    @Override
    public List<PointerEntry> allPointers() {
        PaginatedResult res = executePaginatedScan(ScanRequest.builder()
                .tableName(tableName)
                .filterExpression("item_type = :t")
                .expressionAttributeValues(Map.of(":t", AttributeValue.builder().s("POINTER").build())));
        List<PointerEntry> list = new ArrayList<>();
        for (Map<String, AttributeValue> item : res.items()) {
            String pk = item.get("pk").s();
            if (pk.startsWith("MSG#")) {
                list.add(new PointerEntry(
                        pk.substring("MSG#".length()),
                        item.get("target_pk").s(),
                        item.get("target_sk").s()));
            }
        }
        return list;
    }

    @Override
    public QueryMetrics scanCountMetrics(String itemTypeFilter) {
        ScanRequest.Builder builder = ScanRequest.builder()
                .tableName(tableName)
                .select(Select.COUNT);
        if (itemTypeFilter != null) {
            builder.filterExpression("item_type = :t")
                    .expressionAttributeValues(Map.of(":t", AttributeValue.builder().s(itemTypeFilter).build()));
        }
        return executePaginatedScan(builder).metrics();
    }

    @Override
    public void setCategoryTotal(String accountLast4, Category category, BigDecimal totalAmount, long count) {
        String cpk = categoryTotalPk(accountLast4);
        String csk = categoryTotalSk(category);
        client.putItem(PutItemRequest.builder()
                .tableName(tableName)
                .item(Map.of(
                        "pk", AttributeValue.builder().s(cpk).build(),
                        "sk", AttributeValue.builder().s(csk).build(),
                        "total_amount", AttributeValue.builder().n(totalAmount.toPlainString()).build(),
                        "txn_count", AttributeValue.builder().n(String.valueOf(count)).build(),
                        "last_updated", AttributeValue.builder().s(OffsetDateTime.now(ZoneOffset.UTC).toString()).build(),
                        "item_type", AttributeValue.builder().s("CATEGORY_TOTAL").build()
                ))
                .build());
    }

    @Override
    public void writePointer(String messageId, NormalizedTxn txn) {
        String tpk = txnPk(txn.accountLast4(), txn.occurredAt());
        String tsk = txnSk(txn);
        client.putItem(PutItemRequest.builder()
                .tableName(tableName)
                .item(Map.of(
                        "pk", AttributeValue.builder().s(pointerPk(messageId)).build(),
                        "sk", AttributeValue.builder().s(pointerSk()).build(),
                        "target_pk", AttributeValue.builder().s(tpk).build(),
                        "target_sk", AttributeValue.builder().s(tsk).build(),
                        "item_type", AttributeValue.builder().s("POINTER").build()
                ))
                .build());
    }

    public static NormalizedTxn fromDynamoItem(Map<String, AttributeValue> item) {
        String acct = item.get("account_last4").s();
        OffsetDateTime at = OffsetDateTime.parse(item.get("occurred_at").s());
        Direction dir = Direction.valueOf(item.get("direction").s());
        BigDecimal amt = new BigDecimal(item.get("amount").n()).setScale(2, RoundingMode.UNNECESSARY);
        Category cat = Category.valueOf(item.get("category").s());
        String mer = item.get("merchant").s();
        List<String> msgs = item.get("source_message_ids") != null ? item.get("source_message_ids").ss() : List.of();
        return new NormalizedTxn(acct, at, dir, amt, cat, mer, msgs);
    }

    @Override
    public void close() {
        client.close();
    }
}
