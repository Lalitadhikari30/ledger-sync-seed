package in.simplifymoney.ledgersync.consistency;

import in.simplifymoney.ledgersync.model.Category;
import in.simplifymoney.ledgersync.model.Direction;
import in.simplifymoney.ledgersync.model.NormalizedTxn;
import in.simplifymoney.ledgersync.model.TxnKey;
import in.simplifymoney.ledgersync.store.DocumentStore;
import in.simplifymoney.ledgersync.store.SqlLedgerStore;

import java.math.BigDecimal;
import java.util.*;

/**
 * Continuous consistency checker between SQL and Document Store with self-healing.
 * Verifies:
 * 1. Count parity per account.
 * 2. Amount parity per account per direction.
 * 3. Category parity between transactions and category total items.
 * 4. Pointer parity for every source message id.
 */
public final class ConsistencyChecker {

    public enum DiscrepancyType {
        COUNT_MISMATCH,
        AMOUNT_MISMATCH,
        CATEGORY_TOTAL_DRIFT,
        MISSING_POINTER,
        MISSING_DOCUMENT_TXN,
        DATA_CONFLICT
    }

    public record Discrepancy(
            DiscrepancyType type,
            String accountLast4,
            String detail,
            String keyOrMessageId,
            boolean repairable
    ) {}

    public record ConsistencyReport(
            boolean consistent,
            List<Discrepancy> discrepancies,
            int repairedCount,
            int unresolvableConflicts
    ) {}

    public static ConsistencyReport check(SqlLedgerStore sqlStore, DocumentStore docStore, boolean repair) {
        List<NormalizedTxn> sqlTxns = sqlStore.all();
        List<NormalizedTxn> docTxns = docStore.allTxns();

        List<Discrepancy> discrepancies = new ArrayList<>();

        Map<String, NormalizedTxn> sqlMap = new LinkedHashMap<>();
        for (NormalizedTxn t : sqlTxns) {
            sqlMap.put(TxnKey.of(t), t);
        }

        Map<String, NormalizedTxn> docMap = new LinkedHashMap<>();
        for (NormalizedTxn t : docTxns) {
            docMap.put(TxnKey.of(t), t);
        }

        Set<String> allAccounts = new TreeSet<>();
        for (NormalizedTxn t : sqlTxns) allAccounts.add(t.accountLast4());
        for (NormalizedTxn t : docTxns) allAccounts.add(t.accountLast4());

        // 1. Check for DATA_CONFLICT first (by message ID correlation)
        Set<String> conflictedKeys = new HashSet<>();
        for (NormalizedTxn s : sqlTxns) {
            for (String mid : s.sourceMessageIds()) {
                Optional<NormalizedTxn> docOpt = docStore.findByMessageId(mid);
                if (docOpt.isPresent()) {
                    NormalizedTxn d = docOpt.get();
                    if (s.amount().compareTo(d.amount()) != 0 || s.direction() != d.direction()) {
                        String sKey = TxnKey.of(s);
                        if (conflictedKeys.add(sKey)) {
                            discrepancies.add(new Discrepancy(
                                    DiscrepancyType.DATA_CONFLICT,
                                    s.accountLast4(),
                                    String.format("Data conflict on message %s: SQL [%s %s %s] vs DocStore [%s %s %s]. Will not overwrite SQL.",
                                            mid, s.occurredAt(), s.direction(), s.amount(), d.occurredAt(), d.direction(), d.amount()),
                                    sKey,
                                    false
                            ));
                        }
                    }
                }
            }
        }

        // 2. Count parity per account
        for (String acct : allAccounts) {
            long sqlCount = sqlTxns.stream().filter(t -> t.accountLast4().equals(acct)).count();
            long docCount = docTxns.stream().filter(t -> t.accountLast4().equals(acct)).count();
            if (sqlCount != docCount) {
                discrepancies.add(new Discrepancy(
                        DiscrepancyType.COUNT_MISMATCH,
                        acct,
                        String.format("Account %s txn count mismatch: SQL=%d, DocumentStore=%d", acct, sqlCount, docCount),
                        acct,
                        true
                ));
            }
        }

        // 3. Amount parity per account per direction
        for (String acct : allAccounts) {
            for (Direction dir : Direction.values()) {
                BigDecimal sqlAmt = sqlTxns.stream()
                        .filter(t -> t.accountLast4().equals(acct) && t.direction() == dir)
                        .map(NormalizedTxn::amount)
                        .reduce(BigDecimal.ZERO, BigDecimal::add)
                        .setScale(2);
                BigDecimal docAmt = docTxns.stream()
                        .filter(t -> t.accountLast4().equals(acct) && t.direction() == dir)
                        .map(NormalizedTxn::amount)
                        .reduce(BigDecimal.ZERO, BigDecimal::add)
                        .setScale(2);

                if (sqlAmt.compareTo(docAmt) != 0) {
                    discrepancies.add(new Discrepancy(
                            DiscrepancyType.AMOUNT_MISMATCH,
                            acct,
                            String.format("Account %s %s amount mismatch: SQL=%s, DocumentStore=%s (diff=%s)",
                                    acct, dir, sqlAmt, docAmt, sqlAmt.subtract(docAmt)),
                            acct + "#" + dir,
                            true
                    ));
                }
            }
        }

        // 4. Category parity (docTxns actual totals vs category total items)
        for (String acct : allAccounts) {
            Map<Category, DocumentStore.CategoryTotal> storedTotals = docStore.queryCategoryTotals(acct);
            for (Category cat : Category.values()) {
                BigDecimal actualTotal = docTxns.stream()
                        .filter(t -> t.accountLast4().equals(acct) && t.category() == cat)
                        .map(NormalizedTxn::amount)
                        .reduce(BigDecimal.ZERO, BigDecimal::add)
                        .setScale(2);
                long actualCount = docTxns.stream()
                        .filter(t -> t.accountLast4().equals(acct) && t.category() == cat)
                        .count();

                DocumentStore.CategoryTotal ct = storedTotals.get(cat);
                BigDecimal storedAmt = (ct != null) ? ct.totalAmount().setScale(2) : BigDecimal.ZERO.setScale(2);
                long storedCount = (ct != null) ? ct.count() : 0L;

                if (actualTotal.compareTo(storedAmt) != 0 || actualCount != storedCount) {
                    discrepancies.add(new Discrepancy(
                            DiscrepancyType.CATEGORY_TOTAL_DRIFT,
                            acct,
                            String.format("Category total drift for %s TOTAL#%s: stored amount=%s,count=%d vs actual amount=%s,count=%d",
                                    acct, cat, storedAmt, storedCount, actualTotal, actualCount),
                            acct + "#" + cat,
                            true
                    ));
                }
            }
        }

        // 5. Pointer parity for every SQL source_message_ids entry
        for (NormalizedTxn t : sqlTxns) {
            for (String mid : t.sourceMessageIds()) {
                Optional<NormalizedTxn> ptr = docStore.findByMessageId(mid);
                if (ptr.isEmpty()) {
                    discrepancies.add(new Discrepancy(
                            DiscrepancyType.MISSING_POINTER,
                            t.accountLast4(),
                            String.format("Missing message pointer in DocumentStore for message_id=%s (txn key=%s)", mid, TxnKey.of(t)),
                            mid,
                            true
                    ));
                }
            }
        }

        // 6. Missing transactions in document store (only if not already a DATA_CONFLICT)
        for (Map.Entry<String, NormalizedTxn> e : sqlMap.entrySet()) {
            String key = e.getKey();
            NormalizedTxn sqlTxn = e.getValue();
            if (!docMap.containsKey(key) && !conflictedKeys.contains(key)) {
                discrepancies.add(new Discrepancy(
                        DiscrepancyType.MISSING_DOCUMENT_TXN,
                        sqlTxn.accountLast4(),
                        String.format("Transaction in SQL missing from DocumentStore: key=%s, %s %s %s",
                                key, sqlTxn.occurredAt(), sqlTxn.direction(), sqlTxn.amount()),
                        key,
                        true
                ));
            }
        }

        int unresolvable = (int) discrepancies.stream().filter(d -> !d.repairable()).count();

        // Perform self-healing if requested
        if (repair && !discrepancies.isEmpty()) {
            int repaired = 0;
            Set<String> repairedPointers = new HashSet<>();
            Set<String> recomputedTotals = new HashSet<>();
            Set<String> restoredTxns = new HashSet<>();

            for (Discrepancy d : discrepancies) {
                if (!d.repairable()) {
                    continue;
                }

                switch (d.type()) {
                    case MISSING_POINTER -> {
                        String mid = d.keyOrMessageId();
                        if (repairedPointers.add(mid)) {
                            for (NormalizedTxn t : sqlTxns) {
                                if (t.sourceMessageIds().contains(mid)) {
                                    docStore.writePointer(mid, t);
                                    repaired++;
                                    break;
                                }
                            }
                        }
                    }
                    case CATEGORY_TOTAL_DRIFT -> {
                        String key = d.keyOrMessageId(); // acct#cat
                        if (recomputedTotals.add(key)) {
                            String[] parts = key.split("#");
                            String acct = parts[0];
                            Category cat = Category.valueOf(parts[1]);

                            List<NormalizedTxn> curDocTxns = docStore.allTxns();
                            BigDecimal actualTotal = curDocTxns.stream()
                                    .filter(t -> t.accountLast4().equals(acct) && t.category() == cat)
                                    .map(NormalizedTxn::amount)
                                    .reduce(BigDecimal.ZERO, BigDecimal::add)
                                    .setScale(2);
                            long actualCount = curDocTxns.stream()
                                    .filter(t -> t.accountLast4().equals(acct) && t.category() == cat)
                                    .count();

                            docStore.setCategoryTotal(acct, cat, actualTotal, actualCount);
                            repaired++;
                        }
                    }
                    case MISSING_DOCUMENT_TXN -> {
                        String key = d.keyOrMessageId();
                        if (restoredTxns.add(key)) {
                            NormalizedTxn st = sqlMap.get(key);
                            if (st != null) {
                                docStore.writeTxn(st);
                                repaired++;
                            }
                        }
                    }
                    default -> {}
                }
            }

            // Post-repair verification
            ConsistencyReport postCheck = check(sqlStore, docStore, false);
            printReport(postCheck, true);
            return new ConsistencyReport(
                    postCheck.consistent(),
                    postCheck.discrepancies(),
                    repaired,
                    postCheck.unresolvableConflicts()
            );
        }

        boolean isConsistent = discrepancies.isEmpty();
        ConsistencyReport report = new ConsistencyReport(isConsistent, discrepancies, 0, unresolvable);
        printReport(report, repair);
        return report;
    }

    public static void printReport(ConsistencyReport report, boolean repair) {
        System.out.println("================================================================================");
        System.out.println(" SQL <-> DOCUMENT STORE CONSISTENCY CHECK");
        System.out.println("================================================================================");
        System.out.printf(" Parity Status:           %s%n", report.consistent() ? "CONSISTENT (OK)" : "DIVERGENT");
        System.out.printf(" Discrepancies detected:  %d%n", report.discrepancies().size());
        if (repair) {
            System.out.printf(" Repaired discrepancies:  %d%n", report.repairedCount());
            System.out.printf(" Unresolvable conflicts:  %d%n", report.unresolvableConflicts());
        }
        System.out.println("--------------------------------------------------------------------------------");

        if (!report.discrepancies().isEmpty()) {
            System.out.println("DISCREPANCY DETAILS:");
            for (Discrepancy d : report.discrepancies()) {
                System.out.printf(" [%s] %s%n", d.type(), d.detail());
            }
            System.out.println("--------------------------------------------------------------------------------");
        }
        System.out.println("================================================================================\n");
    }
}
