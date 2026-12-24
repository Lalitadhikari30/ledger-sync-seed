package in.simplifymoney.ledgersync.store;

import in.simplifymoney.ledgersync.model.Category;
import in.simplifymoney.ledgersync.model.NormalizedTxn;

import java.math.BigDecimal;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Document store interface for mobile app query paths and single-table DynamoDB design.
 * Kept strictly in src/main/java using JDK types only.
 */
public interface DocumentStore extends AutoCloseable {

    /**
     * Verifies the backing store is reachable without mutating schema or data.
     */
    default void verifyReachable() {}

    void createTableIfNotExists();

    /**
     * Ingests a transaction.
     * Writes Txn item, updates Category total (ADD total_amount, ADD txn_count), and writes Message pointers atomically.
     * If the txn already exists: merges message_ids, writes new pointers, and never touches category totals.
     */
    void writeTxn(NormalizedTxn txn);

    /**
     * Reclassifies a transaction's category atomically.
     * Guarded by condition: category = oldCategory.
     * Atomically decrements oldCategory total and increments newCategory total.
     */
    void updateCategory(String accountLast4, String yearMonth, String sk, Category oldCategory, Category newCategory, BigDecimal amount);

    /**
     * Access pattern Q1: Account transactions for a specific year-month (e.g. "2026-07"), newest first.
     * Query pk = ACCT#{last4}#{yyyy-MM}, ScanIndexForward=false.
     */
    List<NormalizedTxn> queryAccountMonth(String accountLast4, String yearMonth);

    /**
     * Access pattern Q2: Category totals for an account.
     * Query pk = ACCT#{last4}, begins_with(sk, 'TOTAL#').
     */
    Map<Category, CategoryTotal> queryCategoryTotals(String accountLast4);

    /**
     * Access pattern Q3: Find transaction given a message id.
     * Pointer query/lookup (MSG#{messageId}) + GetItem on target txn.
     */
    Optional<NormalizedTxn> findByMessageId(String messageId);

    /**
     * Reads all transaction documents across the store (used for backfill verification & consistency check).
     */
    List<NormalizedTxn> allTxns();

    /**
     * Reads all message pointer entries across the store (used for reverse pointer parity checks).
     */
    default List<PointerEntry> allPointers() {
        return List.of();
    }

    /**
     * Directly updates a category total item (used for self-healing / repair).
     */
    void setCategoryTotal(String accountLast4, Category category, BigDecimal totalAmount, long count);

    /**
     * Writes or repairs a message pointer item pointing to the specified transaction.
     */
    void writePointer(String messageId, NormalizedTxn txn);

    /**
     * Backward-compatible alias for queryAccountMonth using YearMonth.
     */
    default List<NormalizedTxn> forAccountMonth(String accountLast4, java.time.YearMonth month) {
        return queryAccountMonth(accountLast4, month.toString());
    }

    /**
     * Backward-compatible alias for queryCategoryTotals returning amount map.
     */
    default Map<Category, BigDecimal> categoryTotals(String accountLast4) {
        Map<Category, CategoryTotal> totals = queryCategoryTotals(accountLast4);
        Map<Category, BigDecimal> res = new EnumMap<>(Category.class);
        totals.forEach((k, v) -> res.put(k, v.totalAmount()));
        return res;
    }

    /**
     * Backward-compatible alias for findByMessageId.
     */
    default Optional<NormalizedTxn> byMessageId(String messageId) {
        return findByMessageId(messageId);
    }

    /**
     * Backward-compatible alias for writeTxn.
     */
    default void save(NormalizedTxn txn) {
        writeTxn(txn);
    }

    record CategoryTotal(Category category, BigDecimal totalAmount, long count) {}

    record PointerEntry(String messageId, String targetPk, String targetSk) {}

    @Override
    default void close() {}
}
