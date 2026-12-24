package in.simplifymoney.ledgersync.store;

import in.simplifymoney.ledgersync.model.Category;
import in.simplifymoney.ledgersync.model.Direction;
import in.simplifymoney.ledgersync.model.NormalizedTxn;
import in.simplifymoney.ledgersync.model.TxnKey;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * In-memory document store matching the exact DynamoDB single-table schema and semantics:
 * - Single-table with pk (S) and sk (S)
 * - Txn item: pk = ACCT#{last4}#{yyyy-MM}, sk = {occurred_at_utc}#{txn_key}
 * - Category total: pk = ACCT#{last4}, sk = TOTAL#{CATEGORY}
 * - Pointer: pk = MSG#{message_id}, sk = TXN
 * - Atomic transaction write with merge path for duplicate transactions
 * - Atomic category update guarded by condition: category = oldCategory
 */
public class InMemoryDocumentStore implements DocumentStore {

    private final Map<String, Map<String, Map<String, Object>>> table = new ConcurrentHashMap<>();
    private final ReentrantLock lock = new ReentrantLock();

    @Override
    public void createTableIfNotExists() {
        // No-op for in-memory store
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
        lock.lock();
        try {
            String tpk = txnPk(txn.accountLast4(), txn.occurredAt());
            String tsk = txnSk(txn);

            Map<String, Object> existingTxn = getItem(tpk, tsk);
            if (existingTxn != null) {
                // Merge path: union message_ids, add missing pointers, never touch totals
                @SuppressWarnings("unchecked")
                Set<String> existingMsgs = new LinkedHashSet<>((List<String>) existingTxn.get("source_message_ids"));
                List<String> newMsgs = new ArrayList<>();
                for (String mid : txn.sourceMessageIds()) {
                    if (existingMsgs.add(mid)) {
                        newMsgs.add(mid);
                    }
                }
                existingTxn.put("source_message_ids", new ArrayList<>(existingMsgs));

                for (String mid : newMsgs) {
                    Map<String, Object> ptr = new LinkedHashMap<>();
                    ptr.put("pk", pointerPk(mid));
                    ptr.put("sk", pointerSk());
                    ptr.put("target_pk", tpk);
                    ptr.put("target_sk", tsk);
                    ptr.put("item_type", "POINTER");
                    putItem(pointerPk(mid), pointerSk(), ptr);
                }
                return;
            }

            // New transaction path: write txn, category total, pointers
            Map<String, Object> txnItem = new LinkedHashMap<>();
            txnItem.put("pk", tpk);
            txnItem.put("sk", tsk);
            txnItem.put("account_last4", txn.accountLast4());
            txnItem.put("occurred_at", txn.occurredAt().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
            txnItem.put("direction", txn.direction().name());
            txnItem.put("amount", txn.amount());
            txnItem.put("category", txn.category().name());
            txnItem.put("merchant", txn.merchant());
            txnItem.put("source_message_ids", new ArrayList<>(txn.sourceMessageIds()));
            txnItem.put("txn_key", TxnKey.of(txn));
            txnItem.put("item_type", "TXN");
            putItem(tpk, tsk, txnItem);

            // Update category total (ADD amount, ADD count)
            String cpk = categoryTotalPk(txn.accountLast4());
            String csk = categoryTotalSk(txn.category());
            Map<String, Object> tot = getItem(cpk, csk);
            if (tot == null) {
                tot = new LinkedHashMap<>();
                tot.put("pk", cpk);
                tot.put("sk", csk);
                tot.put("total_amount", txn.amount());
                tot.put("txn_count", 1L);
                tot.put("item_type", "CATEGORY_TOTAL");
            } else {
                BigDecimal curAmt = (BigDecimal) tot.get("total_amount");
                long curCount = ((Number) tot.get("txn_count")).longValue();
                tot.put("total_amount", curAmt.add(txn.amount()));
                tot.put("txn_count", curCount + 1L);
            }
            tot.put("last_updated", OffsetDateTime.now(ZoneOffset.UTC).toString());
            putItem(cpk, csk, tot);

            // Message pointers
            for (String mid : txn.sourceMessageIds()) {
                Map<String, Object> ptr = new LinkedHashMap<>();
                ptr.put("pk", pointerPk(mid));
                ptr.put("sk", pointerSk());
                ptr.put("target_pk", tpk);
                ptr.put("target_sk", tsk);
                ptr.put("item_type", "POINTER");
                putItem(pointerPk(mid), pointerSk(), ptr);
            }
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void updateCategory(String accountLast4, String yearMonth, String sk,
                               Category oldCategory, Category newCategory, BigDecimal amount) {
        if (oldCategory == newCategory) return;
        lock.lock();
        try {
            String tpk = "ACCT#" + accountLast4 + "#" + yearMonth;
            Map<String, Object> txnItem = getItem(tpk, sk);
            if (txnItem == null) {
                throw new IllegalStateException("Transaction not found: " + tpk + " " + sk);
            }
            String currentCat = (String) txnItem.get("category");
            if (!oldCategory.name().equals(currentCat)) {
                throw new IllegalStateException("ConditionalCheckFailedException: expected "
                        + oldCategory.name() + " but was " + currentCat);
            }

            // Update txn item
            txnItem.put("category", newCategory.name());

            // Decrement old total
            String oldCpk = categoryTotalPk(accountLast4);
            String oldCsk = categoryTotalSk(oldCategory);
            Map<String, Object> oldTot = getItem(oldCpk, oldCsk);
            if (oldTot != null) {
                BigDecimal curAmt = (BigDecimal) oldTot.get("total_amount");
                long curCount = ((Number) oldTot.get("txn_count")).longValue();
                oldTot.put("total_amount", curAmt.subtract(amount));
                oldTot.put("txn_count", Math.max(0, curCount - 1L));
                oldTot.put("last_updated", OffsetDateTime.now(ZoneOffset.UTC).toString());
            }

            // Increment new total
            String newCpk = categoryTotalPk(accountLast4);
            String newCsk = categoryTotalSk(newCategory);
            Map<String, Object> newTot = getItem(newCpk, newCsk);
            if (newTot == null) {
                newTot = new LinkedHashMap<>();
                newTot.put("pk", newCpk);
                newTot.put("sk", newCsk);
                newTot.put("total_amount", amount);
                newTot.put("txn_count", 1L);
                newTot.put("item_type", "CATEGORY_TOTAL");
                putItem(newCpk, newCsk, newTot);
            } else {
                BigDecimal curAmt = (BigDecimal) newTot.get("total_amount");
                long curCount = ((Number) newTot.get("txn_count")).longValue();
                newTot.put("total_amount", curAmt.add(amount));
                newTot.put("txn_count", curCount + 1L);
                newTot.put("last_updated", OffsetDateTime.now(ZoneOffset.UTC).toString());
            }
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<NormalizedTxn> queryAccountMonth(String accountLast4, String yearMonth) {
        return queryAccountMonthWithMetrics(accountLast4, yearMonth).value();
    }

    @Override
    public QueryResult<List<NormalizedTxn>> queryAccountMonthWithMetrics(String accountLast4, String yearMonth) {
        String tpk = "ACCT#" + accountLast4 + "#" + yearMonth;
        Map<String, Map<String, Object>> partition = table.get(tpk);
        if (partition == null) return new QueryResult<>(List.of(), new QueryMetrics(0, 0));

        List<NormalizedTxn> result = new ArrayList<>();
        // ScanIndexForward = false -> reverse chronological
        List<String> sortedSks = new ArrayList<>(partition.keySet());
        sortedSks.sort(Comparator.reverseOrder());

        long scanned = 0;
        for (String sk : sortedSks) {
            scanned++;
            Map<String, Object> item = partition.get(sk);
            if ("TXN".equals(item.get("item_type"))) {
                result.add(toTxn(item));
            }
        }
        return new QueryResult<>(result, new QueryMetrics(scanned, result.size()));
    }

    @Override
    public Map<Category, CategoryTotal> queryCategoryTotals(String accountLast4) {
        return queryCategoryTotalsWithMetrics(accountLast4).value();
    }

    @Override
    public QueryResult<Map<Category, CategoryTotal>> queryCategoryTotalsWithMetrics(String accountLast4) {
        String cpk = categoryTotalPk(accountLast4);
        Map<String, Map<String, Object>> partition = table.get(cpk);
        if (partition == null) return new QueryResult<>(Map.of(), new QueryMetrics(0, 0));

        Map<Category, CategoryTotal> result = new EnumMap<>(Category.class);
        long scanned = 0;
        for (Map.Entry<String, Map<String, Object>> e : partition.entrySet()) {
            if (e.getKey().startsWith("TOTAL#")) {
                scanned++;
                Map<String, Object> item = e.getValue();
                String catName = e.getKey().substring("TOTAL#".length());
                Category cat = Category.valueOf(catName);
                BigDecimal amt = (BigDecimal) item.get("total_amount");
                long cnt = ((Number) item.get("txn_count")).longValue();
                result.put(cat, new CategoryTotal(cat, amt, cnt));
            }
        }
        return new QueryResult<>(result, new QueryMetrics(scanned, result.size()));
    }

    @Override
    public Optional<NormalizedTxn> findByMessageId(String messageId) {
        return findByMessageIdWithMetrics(messageId).value();
    }

    @Override
    public QueryResult<Optional<NormalizedTxn>> findByMessageIdWithMetrics(String messageId) {
        // Q3: pointer lookup pk = MSG#{id}, sk = TXN -> then getItem target_pk, target_sk
        String ppk = pointerPk(messageId);
        String psk = pointerSk();
        Map<String, Object> ptr = getItem(ppk, psk);
        if (ptr == null) return new QueryResult<>(Optional.empty(), new QueryMetrics(1, 0));

        String tpk = (String) ptr.get("target_pk");
        String tsk = (String) ptr.get("target_sk");
        Map<String, Object> txnItem = getItem(tpk, tsk);
        if (txnItem == null) return new QueryResult<>(Optional.empty(), new QueryMetrics(2, 0));

        return new QueryResult<>(Optional.of(toTxn(txnItem)), new QueryMetrics(2, 1));
    }

    @Override
    public QueryMetrics scanCountMetrics(String itemTypeFilter) {
        long scanned = 0;
        long matched = 0;
        for (Map<String, Map<String, Object>> partition : table.values()) {
            for (Map<String, Object> item : partition.values()) {
                scanned++;
                if (itemTypeFilter == null || itemTypeFilter.equals(item.get("item_type"))) {
                    matched++;
                }
            }
        }
        return new QueryMetrics(scanned, matched);
    }

    @Override
    public List<NormalizedTxn> allTxns() {
        List<NormalizedTxn> list = new ArrayList<>();
        for (Map.Entry<String, Map<String, Map<String, Object>>> e : table.entrySet()) {
            if (e.getKey().startsWith("ACCT#") && e.getKey().chars().filter(ch -> ch == '#').count() == 2) {
                for (Map<String, Object> item : e.getValue().values()) {
                    if ("TXN".equals(item.get("item_type"))) {
                        list.add(toTxn(item));
                    }
                }
            }
        }
        return list;
    }

    @Override
    public List<PointerEntry> allPointers() {
        List<PointerEntry> list = new ArrayList<>();
        for (Map.Entry<String, Map<String, Map<String, Object>>> e : table.entrySet()) {
            if (e.getKey().startsWith("MSG#")) {
                Map<String, Object> ptr = e.getValue().get(pointerSk());
                if (ptr != null && "POINTER".equals(ptr.get("item_type"))) {
                    String mid = e.getKey().substring("MSG#".length());
                    list.add(new PointerEntry(
                            mid,
                            (String) ptr.get("target_pk"),
                            (String) ptr.get("target_sk")));
                }
            }
        }
        return list;
    }

    @Override
    public void setCategoryTotal(String accountLast4, Category category, BigDecimal totalAmount, long count) {
        lock.lock();
        try {
            String cpk = categoryTotalPk(accountLast4);
            String csk = categoryTotalSk(category);
            Map<String, Object> tot = new LinkedHashMap<>();
            tot.put("pk", cpk);
            tot.put("sk", csk);
            tot.put("total_amount", totalAmount);
            tot.put("txn_count", count);
            tot.put("last_updated", OffsetDateTime.now(ZoneOffset.UTC).toString());
            tot.put("item_type", "CATEGORY_TOTAL");
            putItem(cpk, csk, tot);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void writePointer(String messageId, NormalizedTxn txn) {
        String tpk = txnPk(txn.accountLast4(), txn.occurredAt());
        String tsk = txnSk(txn);
        Map<String, Object> ptr = new LinkedHashMap<>();
        ptr.put("pk", pointerPk(messageId));
        ptr.put("sk", pointerSk());
        ptr.put("target_pk", tpk);
        ptr.put("target_sk", tsk);
        ptr.put("item_type", "POINTER");
        putItem(pointerPk(messageId), pointerSk(), ptr);
    }

    // Tampering helpers for tests
    public void deletePointer(String messageId) {
        String ppk = pointerPk(messageId);
        table.remove(ppk);
    }

    public void dropTxn(NormalizedTxn txn) {
        String tpk = txnPk(txn.accountLast4(), txn.occurredAt());
        String tsk = txnSk(txn);
        Map<String, Map<String, Object>> part = table.get(tpk);
        if (part != null) {
            part.remove(tsk);
        }
    }

    public void tamperCategoryTotal(String accountLast4, Category category, BigDecimal badAmount) {
        String cpk = categoryTotalPk(accountLast4);
        String csk = categoryTotalSk(category);
        Map<String, Object> tot = getItem(cpk, csk);
        if (tot != null) {
            tot.put("total_amount", badAmount);
        }
    }

    public void tamperTxnCategory(NormalizedTxn txn, Category badCategory) {
        String tpk = txnPk(txn.accountLast4(), txn.occurredAt());
        String tsk = txnSk(txn);
        Map<String, Object> item = getItem(tpk, tsk);
        if (item != null) {
            item.put("category", badCategory.name());
        }
    }

    private Map<String, Object> getItem(String pk, String sk) {
        Map<String, Map<String, Object>> part = table.get(pk);
        if (part == null) return null;
        return part.get(sk);
    }

    private void putItem(String pk, String sk, Map<String, Object> item) {
        table.computeIfAbsent(pk, k -> new ConcurrentHashMap<>()).put(sk, item);
    }

    @SuppressWarnings("unchecked")
    private static NormalizedTxn toTxn(Map<String, Object> item) {
        String acct = (String) item.get("account_last4");
        OffsetDateTime at = OffsetDateTime.parse((String) item.get("occurred_at"));
        Direction dir = Direction.valueOf((String) item.get("direction"));
        BigDecimal amt = (BigDecimal) item.get("amount");
        Category cat = Category.valueOf((String) item.get("category"));
        String mer = (String) item.get("merchant");
        List<String> msgs = (List<String>) item.get("source_message_ids");
        return new NormalizedTxn(acct, at, dir, amt, cat, mer, msgs);
    }
}
