package in.simplifymoney.ledgersync.consistency;

import in.simplifymoney.ledgersync.model.Category;
import in.simplifymoney.ledgersync.model.Direction;
import in.simplifymoney.ledgersync.model.NormalizedTxn;
import in.simplifymoney.ledgersync.model.TxnKey;
import in.simplifymoney.ledgersync.store.DocumentStore;
import in.simplifymoney.ledgersync.store.SqlLedgerStore;

import java.math.BigDecimal;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Continuous consistency checker between SQL and Document Store with self-healing.
 * Verifies:
 * 1. Per-transaction field parity (account, time, direction, amount, category, merchant, source_message_ids).
 * 2. Count parity per account and amount parity per account per direction.
 * 3. Category total parity between transactions and category total items.
 * 4. Bidirectional pointer parity (SQL -> DocStore and DocStore -> SQL).
 * 5. Missing documents in DocumentStore and extra documents (named explicitly).
 */
public final class ConsistencyChecker {

    private static final DateTimeFormatter YM_FMT = DateTimeFormatter.ofPattern("yyyy-MM");

    public enum DiscrepancyType {
        COUNT_MISMATCH,
        AMOUNT_MISMATCH,
        CATEGORY_TOTAL_DRIFT,
        MISSING_POINTER,
        MISDIRECTED_POINTER,
        ORPHAN_POINTER,
        MISSING_DOCUMENT_TXN,
        EXTRA_DOCUMENT_TXN,
        FIELD_MISMATCH,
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
        Map<String, Set<String>> sqlByMsgId = new HashMap<>();
        for (NormalizedTxn t : sqlTxns) {
            String key = TxnKey.of(t);
            sqlMap.put(key, t);
            for (String mid : t.sourceMessageIds()) {
                sqlByMsgId.computeIfAbsent(mid, k -> new LinkedHashSet<>()).add(key);
            }
        }

        Map<String, NormalizedTxn> docMap = new LinkedHashMap<>();
        Map<String, NormalizedTxn> docByTargetKey = new HashMap<>();
        for (NormalizedTxn t : docTxns) {
            String key = TxnKey.of(t);
            docMap.put(key, t);
            docByTargetKey.put(targetKey(txnPk(t), txnSk(t)), t);
        }

        Set<String> allAccounts = new TreeSet<>();
        for (NormalizedTxn t : sqlTxns) allAccounts.add(t.accountLast4());
        for (NormalizedTxn t : docTxns) allAccounts.add(t.accountLast4());

        // 1. Check for DATA_CONFLICT first (by message ID correlation on amount/direction)
        Set<String> conflictedSqlKeys = new HashSet<>();
        Set<String> conflictedDocKeys = new HashSet<>();
        Set<String> conflictedMsgIds = new HashSet<>();
        for (NormalizedTxn s : sqlTxns) {
            for (String mid : s.sourceMessageIds()) {
                Optional<NormalizedTxn> docOpt = docStore.findByMessageId(mid);
                if (docOpt.isPresent()) {
                    NormalizedTxn d = docOpt.get();
                    if (s.amount().compareTo(d.amount()) != 0 || s.direction() != d.direction()) {
                        String sKey = TxnKey.of(s);
                        String dKey = TxnKey.of(d);
                        conflictedDocKeys.add(dKey);
                        conflictedMsgIds.add(mid);
                        if (conflictedSqlKeys.add(sKey)) {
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

        // 2. Per-transaction field-by-field parity for matching TxnKeys
        for (Map.Entry<String, NormalizedTxn> e : sqlMap.entrySet()) {
            String key = e.getKey();
            NormalizedTxn s = e.getValue();
            NormalizedTxn d = docMap.get(key);
            if (d == null) continue;

            if (!Objects.equals(s.accountLast4(), d.accountLast4())) {
                discrepancies.add(new Discrepancy(
                        DiscrepancyType.FIELD_MISMATCH,
                        s.accountLast4(),
                        String.format("Field mismatch (account_last4) for txn key=%s: SQL=%s vs DocStore=%s",
                                key, s.accountLast4(), d.accountLast4()),
                        "account_last4#" + key,
                        false
                ));
            }
            if (!s.occurredAt().isEqual(d.occurredAt())
                    || !Objects.equals(s.occurredAt().getOffset(), d.occurredAt().getOffset())) {
                discrepancies.add(new Discrepancy(
                        DiscrepancyType.FIELD_MISMATCH,
                        s.accountLast4(),
                        String.format("Field mismatch (occurred_at) for txn key=%s: SQL=%s vs DocStore=%s",
                                key,
                                s.occurredAt().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
                                d.occurredAt().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)),
                        "occurred_at#" + key,
                        false
                ));
            }
            if (s.direction() != d.direction()) {
                discrepancies.add(new Discrepancy(
                        DiscrepancyType.FIELD_MISMATCH,
                        s.accountLast4(),
                        String.format("Field mismatch (direction) for txn key=%s: SQL=%s vs DocStore=%s",
                                key, s.direction(), d.direction()),
                        "direction#" + key,
                        false
                ));
            }
            if (s.amount().compareTo(d.amount()) != 0) {
                discrepancies.add(new Discrepancy(
                        DiscrepancyType.FIELD_MISMATCH,
                        s.accountLast4(),
                        String.format("Field mismatch (amount) for txn key=%s: SQL=%s vs DocStore=%s",
                                key, s.amount().setScale(2), d.amount().setScale(2)),
                        "amount#" + key,
                        false
                ));
            }
            if (s.category() != d.category()) {
                discrepancies.add(new Discrepancy(
                        DiscrepancyType.FIELD_MISMATCH,
                        s.accountLast4(),
                        String.format("Field mismatch (category) for txn key=%s: SQL=%s vs DocStore=%s",
                                key, s.category(), d.category()),
                        "category#" + key,
                        true
                ));
            }
            if (!Objects.equals(s.merchant(), d.merchant())) {
                discrepancies.add(new Discrepancy(
                        DiscrepancyType.FIELD_MISMATCH,
                        s.accountLast4(),
                        String.format("Field mismatch (merchant) for txn key=%s: SQL=%s vs DocStore=%s",
                                key, s.merchant(), d.merchant()),
                        "merchant#" + key,
                        false
                ));
            }
            Set<String> sqlIds = new TreeSet<>(s.sourceMessageIds());
            Set<String> docIds = new TreeSet<>(d.sourceMessageIds());
            if (!sqlIds.equals(docIds)) {
                discrepancies.add(new Discrepancy(
                        DiscrepancyType.FIELD_MISMATCH,
                        s.accountLast4(),
                        String.format("Field mismatch (source_message_ids) for txn key=%s: SQL=%s vs DocStore=%s",
                                key, sqlIds, docIds),
                        "source_message_ids#" + key,
                        false
                ));
            }
        }

        // 3. Count parity per account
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

        // 4. Amount parity per account per direction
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

        // 5. Category parity (docTxns actual totals vs category total items)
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

        // 6. Forward pointer parity (SQL -> DocStore)
        Set<String> reportedPointerMsgs = new HashSet<>();
        for (NormalizedTxn t : sqlTxns) {
            String expectedKey = TxnKey.of(t);
            for (String mid : t.sourceMessageIds()) {
                Optional<NormalizedTxn> ptr = docStore.findByMessageId(mid);
                if (ptr.isEmpty()) {
                    reportedPointerMsgs.add(mid);
                    discrepancies.add(new Discrepancy(
                            DiscrepancyType.MISSING_POINTER,
                            t.accountLast4(),
                            String.format("Missing message pointer in DocumentStore for message_id=%s (txn key=%s)", mid, expectedKey),
                            mid,
                            true
                    ));
                } else {
                    String actualKey = TxnKey.of(ptr.get());
                    if (!expectedKey.equals(actualKey) && !conflictedMsgIds.contains(mid)) {
                        reportedPointerMsgs.add(mid);
                        discrepancies.add(new Discrepancy(
                                DiscrepancyType.MISDIRECTED_POINTER,
                                t.accountLast4(),
                                String.format("Misdirected message pointer for message_id=%s: expected txn key=%s, got txn key=%s (%s)",
                                        mid, expectedKey, actualKey, ptr.get().merchant()),
                                mid,
                                true
                        ));
                    }
                }
            }
        }

        // 7. Reverse pointer parity (DocStore -> SQL)
        for (DocumentStore.PointerEntry pe : docStore.allPointers()) {
            String mid = pe.messageId();
            if (conflictedMsgIds.contains(mid) || reportedPointerMsgs.contains(mid)) {
                continue;
            }
            NormalizedTxn target = docByTargetKey.get(targetKey(pe.targetPk(), pe.targetSk()));
            if (target == null) {
                discrepancies.add(new Discrepancy(
                        DiscrepancyType.ORPHAN_POINTER,
                        extractAccountFromPk(pe.targetPk()),
                        String.format("Dangling message pointer in DocumentStore for message_id=%s: target (%s, %s) does not exist",
                                mid, pe.targetPk(), pe.targetSk()),
                        mid,
                        false
                ));
                continue;
            }

            Set<String> expectedSqlKeys = sqlByMsgId.get(mid);
            String targetTxnKey = TxnKey.of(target);
            if (expectedSqlKeys == null || expectedSqlKeys.isEmpty()) {
                discrepancies.add(new Discrepancy(
                        DiscrepancyType.ORPHAN_POINTER,
                        target.accountLast4(),
                        String.format("Orphan message pointer in DocumentStore for message_id=%s pointing to txn key=%s (%s): message_id not present in SQL",
                                mid, targetTxnKey, target.merchant()),
                        mid,
                        false
                ));
            } else if (!expectedSqlKeys.contains(targetTxnKey)) {
                discrepancies.add(new Discrepancy(
                        DiscrepancyType.MISDIRECTED_POINTER,
                        target.accountLast4(),
                        String.format("Misdirected message pointer for message_id=%s: points to txn key=%s (%s), expected one of %s",
                                mid, targetTxnKey, target.merchant(), expectedSqlKeys),
                        mid,
                        true
                ));
            } else if (!target.sourceMessageIds().contains(mid)) {
                discrepancies.add(new Discrepancy(
                        DiscrepancyType.ORPHAN_POINTER,
                        target.accountLast4(),
                        String.format("Inconsistent pointer in DocumentStore for message_id=%s: target txn key=%s (%s) does not list message_id in source_message_ids=%s",
                                mid, targetTxnKey, target.merchant(), target.sourceMessageIds()),
                        mid,
                        false
                ));
            }
        }

        // 8. Missing transactions in document store (only if not already a DATA_CONFLICT)
        for (Map.Entry<String, NormalizedTxn> e : sqlMap.entrySet()) {
            String key = e.getKey();
            NormalizedTxn sqlTxn = e.getValue();
            if (!docMap.containsKey(key) && !conflictedSqlKeys.contains(key)) {
                discrepancies.add(new Discrepancy(
                        DiscrepancyType.MISSING_DOCUMENT_TXN,
                        sqlTxn.accountLast4(),
                        String.format("Transaction in SQL missing from DocumentStore: key=%s, %s %s %s %s %s",
                                key, sqlTxn.occurredAt(), sqlTxn.direction(), sqlTxn.amount(),
                                sqlTxn.merchant(), sqlTxn.sourceMessageIds()),
                        key,
                        true
                ));
            }
        }

        // 9. Extra transactions present only in DocumentStore (named explicitly)
        for (Map.Entry<String, NormalizedTxn> e : docMap.entrySet()) {
            String key = e.getKey();
            NormalizedTxn docTxn = e.getValue();
            if (!sqlMap.containsKey(key) && !conflictedDocKeys.contains(key)) {
                discrepancies.add(new Discrepancy(
                        DiscrepancyType.EXTRA_DOCUMENT_TXN,
                        docTxn.accountLast4(),
                        String.format("Extra document in DocumentStore not present in SQL: key=%s, acct=%s, occurred_at=%s, %s %s, category=%s, merchant=%s, source_message_ids=%s",
                                key, docTxn.accountLast4(),
                                docTxn.occurredAt().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
                                docTxn.direction(), docTxn.amount().setScale(2),
                                docTxn.category(), docTxn.merchant(), docTxn.sourceMessageIds()),
                        key,
                        false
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
            Set<String> repairedCategories = new HashSet<>();

            // Pass 1: restore missing txns and repair txn-level category mismatches first
            for (Discrepancy d : discrepancies) {
                if (!d.repairable()) continue;

                if (d.type() == DiscrepancyType.MISSING_DOCUMENT_TXN) {
                    String key = d.keyOrMessageId();
                    if (restoredTxns.add(key)) {
                        NormalizedTxn st = sqlMap.get(key);
                        if (st != null) {
                            docStore.writeTxn(st);
                            repaired++;
                        }
                    }
                } else if (d.type() == DiscrepancyType.FIELD_MISMATCH
                        && d.keyOrMessageId().startsWith("category#")) {
                    String key = d.keyOrMessageId().substring("category#".length());
                    if (repairedCategories.add(key)) {
                        NormalizedTxn st = sqlMap.get(key);
                        NormalizedTxn dt = docMap.get(key);
                        if (st != null && dt != null && st.category() != dt.category()) {
                            String ym = dt.occurredAt().format(YM_FMT);
                            docStore.updateCategory(dt.accountLast4(), ym, txnSk(dt),
                                    dt.category(), st.category(), dt.amount());
                            repaired++;
                        }
                    }
                }
            }

            // Pass 2: repair missing/misdirected pointers
            for (Discrepancy d : discrepancies) {
                if (!d.repairable()) continue;
                if (d.type() == DiscrepancyType.MISSING_POINTER
                        || d.type() == DiscrepancyType.MISDIRECTED_POINTER) {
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
            }

            // Pass 3: recompute drifted category totals from actual docStore txns
            for (Discrepancy d : discrepancies) {
                if (!d.repairable()) continue;
                if (d.type() == DiscrepancyType.CATEGORY_TOTAL_DRIFT) {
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

    private static String txnPk(NormalizedTxn txn) {
        return "ACCT#" + txn.accountLast4() + "#" + txn.occurredAt().format(YM_FMT);
    }

    private static String txnSk(NormalizedTxn txn) {
        String utcStr = txn.occurredAt().atZoneSameInstant(ZoneOffset.UTC).toInstant().toString();
        return utcStr + "#" + TxnKey.of(txn);
    }

    private static String targetKey(String pk, String sk) {
        return pk + "|" + sk;
    }

    private static String extractAccountFromPk(String pk) {
        if (pk != null && pk.startsWith("ACCT#")) {
            String[] parts = pk.split("#");
            if (parts.length >= 2) return parts[1];
        }
        return "unknown";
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
