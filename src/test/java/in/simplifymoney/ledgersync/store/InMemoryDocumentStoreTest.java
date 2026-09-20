package in.simplifymoney.ledgersync.store;

import in.simplifymoney.ledgersync.model.Category;
import in.simplifymoney.ledgersync.model.Direction;
import in.simplifymoney.ledgersync.model.NormalizedTxn;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class InMemoryDocumentStoreTest {

    private InMemoryDocumentStore store;

    @BeforeEach
    void setUp() {
        store = new InMemoryDocumentStore();
    }

    @Test
    void testQ1AccountMonthNewestFirst() {
        OffsetDateTime t1 = OffsetDateTime.of(2026, 7, 10, 10, 0, 0, 0, ZoneOffset.ofHoursMinutes(5, 30));
        OffsetDateTime t2 = OffsetDateTime.of(2026, 7, 20, 15, 30, 0, 0, ZoneOffset.ofHoursMinutes(5, 30));
        OffsetDateTime t3 = OffsetDateTime.of(2026, 8, 1, 9, 0, 0, 0, ZoneOffset.ofHoursMinutes(5, 30));

        NormalizedTxn txn1 = new NormalizedTxn("4821", t1, Direction.DEBIT, new BigDecimal("100.00"), Category.SPEND, "SWIGGY", List.of("m-1"));
        NormalizedTxn txn2 = new NormalizedTxn("4821", t2, Direction.CREDIT, new BigDecimal("5000.00"), Category.INCOME, "SALARY", List.of("m-2"));
        NormalizedTxn txn3 = new NormalizedTxn("4821", t3, Direction.DEBIT, new BigDecimal("200.00"), Category.SPEND, "AMAZON", List.of("m-3"));

        store.writeTxn(txn1);
        store.writeTxn(txn2);
        store.writeTxn(txn3);

        List<NormalizedTxn> julyTxns = store.queryAccountMonth("4821", "2026-07");
        assertEquals(2, julyTxns.size());
        // Newest first
        assertEquals("SALARY", julyTxns.get(0).merchant());
        assertEquals("SWIGGY", julyTxns.get(1).merchant());

        List<NormalizedTxn> augTxns = store.queryAccountMonth("4821", "2026-08");
        assertEquals(1, augTxns.size());
        assertEquals("AMAZON", augTxns.get(0).merchant());
    }

    @Test
    void testQ2CategoryTotals() {
        OffsetDateTime t1 = OffsetDateTime.of(2026, 7, 10, 10, 0, 0, 0, ZoneOffset.ofHoursMinutes(5, 30));
        OffsetDateTime t2 = OffsetDateTime.of(2026, 7, 12, 11, 0, 0, 0, ZoneOffset.ofHoursMinutes(5, 30));

        store.writeTxn(new NormalizedTxn("4821", t1, Direction.DEBIT, new BigDecimal("150.00"), Category.SPEND, "SWIGGY", List.of("m-1")));
        store.writeTxn(new NormalizedTxn("4821", t2, Direction.DEBIT, new BigDecimal("350.00"), Category.SPEND, "ZOMATO", List.of("m-2")));

        Map<Category, DocumentStore.CategoryTotal> totals = store.queryCategoryTotals("4821");
        assertTrue(totals.containsKey(Category.SPEND));
        assertEquals(new BigDecimal("500.00"), totals.get(Category.SPEND).totalAmount());
        assertEquals(2, totals.get(Category.SPEND).count());
    }

    @Test
    void testQ3PointerLookup() {
        OffsetDateTime t1 = OffsetDateTime.of(2026, 7, 10, 10, 0, 0, 0, ZoneOffset.ofHoursMinutes(5, 30));
        NormalizedTxn txn1 = new NormalizedTxn("4821", t1, Direction.DEBIT, new BigDecimal("100.00"), Category.SPEND, "SWIGGY", List.of("m-1", "m-2"));
        store.writeTxn(txn1);

        Optional<NormalizedTxn> found1 = store.findByMessageId("m-1");
        assertTrue(found1.isPresent());
        assertEquals("SWIGGY", found1.get().merchant());

        Optional<NormalizedTxn> found2 = store.findByMessageId("m-2");
        assertTrue(found2.isPresent());
        assertEquals("SWIGGY", found2.get().merchant());

        Optional<NormalizedTxn> notFound = store.findByMessageId("m-999");
        assertTrue(notFound.isEmpty());
    }

    @Test
    void testMergePathOnDuplicateTxnDoesNotTouchTotals() {
        OffsetDateTime t1 = OffsetDateTime.of(2026, 7, 10, 10, 0, 0, 0, ZoneOffset.ofHoursMinutes(5, 30));
        NormalizedTxn txn1 = new NormalizedTxn("4821", t1, Direction.DEBIT, new BigDecimal("100.00"), Category.SPEND, "SWIGGY", List.of("m-sms-1"));
        store.writeTxn(txn1);

        Map<Category, DocumentStore.CategoryTotal> initialTotals = store.queryCategoryTotals("4821");
        assertEquals(new BigDecimal("100.00"), initialTotals.get(Category.SPEND).totalAmount());
        assertEquals(1, initialTotals.get(Category.SPEND).count());

        // Second message arrives for the exact same transaction (e.g. Email arrives after SMS)
        NormalizedTxn txnDup = new NormalizedTxn("4821", t1, Direction.DEBIT, new BigDecimal("100.00"), Category.SPEND, "SWIGGY", List.of("m-email-1"));
        store.writeTxn(txnDup);

        // Totals MUST NOT double count
        Map<Category, DocumentStore.CategoryTotal> mergedTotals = store.queryCategoryTotals("4821");
        assertEquals(new BigDecimal("100.00"), mergedTotals.get(Category.SPEND).totalAmount());
        assertEquals(1, mergedTotals.get(Category.SPEND).count());

        // Both message IDs should point to the transaction
        Optional<NormalizedTxn> fromSms = store.findByMessageId("m-sms-1");
        Optional<NormalizedTxn> fromEmail = store.findByMessageId("m-email-1");
        assertTrue(fromSms.isPresent());
        assertTrue(fromEmail.isPresent());
        assertEquals(List.of("m-sms-1", "m-email-1"), fromEmail.get().sourceMessageIds());
    }

    @Test
    void testAtomicCategoryChangeWithGuardedCondition() {
        OffsetDateTime t1 = OffsetDateTime.of(2026, 7, 10, 10, 0, 0, 0, ZoneOffset.ofHoursMinutes(5, 30));
        NormalizedTxn txn = new NormalizedTxn("4821", t1, Direction.DEBIT, new BigDecimal("1000.00"), Category.SPEND, "BOB", List.of("m-1"));
        store.writeTxn(txn);

        String sk = InMemoryDocumentStore.txnSk(txn);
        // Reclassify SPEND -> TRANSFER
        store.updateCategory("4821", "2026-07", sk, Category.SPEND, Category.TRANSFER, new BigDecimal("1000.00"));

        Map<Category, DocumentStore.CategoryTotal> totals = store.queryCategoryTotals("4821");
        assertEquals(new BigDecimal("0.00"), totals.get(Category.SPEND).totalAmount());
        assertEquals(0, totals.get(Category.SPEND).count());
        assertEquals(new BigDecimal("1000.00"), totals.get(Category.TRANSFER).totalAmount());
        assertEquals(1, totals.get(Category.TRANSFER).count());

        // Attempting to reclassify with wrong expected oldCategory must throw
        assertThrows(IllegalStateException.class, () ->
                store.updateCategory("4821", "2026-07", sk, Category.SPEND, Category.INCOME, new BigDecimal("1000.00")));
    }
}
