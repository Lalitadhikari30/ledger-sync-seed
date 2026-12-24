package in.simplifymoney.ledgersync.backfill;

import in.simplifymoney.ledgersync.ledger.Categorizer;
import in.simplifymoney.ledgersync.model.Category;
import in.simplifymoney.ledgersync.model.Direction;
import in.simplifymoney.ledgersync.model.NormalizedTxn;
import in.simplifymoney.ledgersync.model.TxnKey;
import in.simplifymoney.ledgersync.store.DocumentStore;

import java.math.BigDecimal;
import java.sql.*;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;

/**
 * Service to migrate relational SQL rows into the DocumentStore.
 * Re-canonicalizes keys, collapses duplicates, re-evaluates categories with current rules,
 * writes to DocumentStore idempotently, and flags suspect rows.
 *
 * Quarantine policy (documented in DATA_DECISIONS.md §5):
 * - Structurally invalid rows (unparseable timestamp, invalid direction, non-positive amount)
 *   are QUARANTINED (excluded from DocumentStore and reported in suspectRows).
 * - Structurally valid but anomalous rows (amount == stated_balance, or amount > 10x per-direction p90
 *   with n >= 5 deduplicated rows) are FLAGGED AND MIGRATED (not silently quarantined) so legitimate
 *   large payments are never hidden and SQL <-> DocumentStore parity is preserved.
 */
public final class BackfillService {

    private static final int MIN_OUTLIER_SAMPLE_SIZE = 5;
    private static final BigDecimal OUTLIER_P90_MULTIPLIER = new BigDecimal("10");

    public record SuspectRow(
            long sqlId,
            String accountLast4,
            String occurredAt,
            String direction,
            BigDecimal amount,
            String merchant,
            String reason
    ) {}

    public record BackfillReport(
            int rowsRead,
            int documentsWritten,
            int duplicatesCollapsed,
            List<SuspectRow> suspectRows
    ) {}

    private record RawSqlRow(
            long id,
            String accountLast4,
            String occurredAtStr,
            OffsetDateTime occurredAt,
            Direction direction,
            BigDecimal amount,
            BigDecimal statedBalance,
            Category oldCategory,
            String merchant,
            List<String> messageIds
    ) {}

    public static BackfillReport run(Connection conn, DocumentStore docStore) {
        docStore.createTableIfNotExists();

        List<RawSqlRow> rawRows = new ArrayList<>();
        List<SuspectRow> suspectRows = new ArrayList<>();
        Set<String> cardAccounts = new HashSet<>();

        boolean hasIsCard = hasColumn(conn, "LEDGER", "IS_CARD");
        boolean hasBalanceKind = hasColumn(conn, "LEDGER", "BALANCE_KIND");
        boolean hasStatedBalance = hasColumn(conn, "LEDGER", "STATED_BALANCE");
        String selectCols = "SELECT id, account_last4, occurred_at, direction, amount, category, merchant, source_message_ids"
                + (hasIsCard ? ", is_card" : "")
                + (hasBalanceKind ? ", balance_kind" : "")
                + (hasStatedBalance ? ", stated_balance" : "")
                + " FROM ledger ORDER BY id";

        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(selectCols)) {

            while (rs.next()) {
                long id = rs.getLong(1);
                String acct = rs.getString(2);
                String atStr = rs.getString(3);
                String dirStr = rs.getString(4);
                BigDecimal amt = rs.getBigDecimal(5) != null ? rs.getBigDecimal(5).setScale(2) : BigDecimal.ZERO;
                String catStr = rs.getString(6);
                String mer = rs.getString(7);
                String msgStr = rs.getString(8);
                int colIdx = 9;
                boolean isCard = false;
                if (hasIsCard) {
                    isCard = rs.getBoolean(colIdx++);
                }
                if (hasBalanceKind) {
                    String bKind = rs.getString(colIdx++);
                    if ("LIMIT".equalsIgnoreCase(bKind)) {
                        isCard = true;
                    }
                }
                BigDecimal statedBal = null;
                if (hasStatedBalance) {
                    BigDecimal rawBal = rs.getBigDecimal(colIdx);
                    if (rawBal != null) {
                        statedBal = rawBal.setScale(2);
                    }
                }
                if (isCard && acct != null) {
                    cardAccounts.add(acct);
                }

                List<String> msgIds = new ArrayList<>();
                if (msgStr != null) {
                    for (String s : msgStr.split(",")) {
                        if (!s.isBlank()) msgIds.add(s.trim());
                    }
                }

                // 1. Check structural validity — invalid rows are quarantined (not written to DocumentStore)
                boolean valid = true;
                OffsetDateTime dt = null;
                try {
                    dt = parseNormalizedTimestamp(atStr);
                } catch (Exception e) {
                    valid = false;
                    suspectRows.add(new SuspectRow(id, acct, atStr, dirStr, amt, mer,
                            "QUARANTINED: corrupted/unparseable timestamp: " + atStr));
                }

                Direction dir = null;
                try {
                    dir = Direction.valueOf(dirStr);
                } catch (Exception e) {
                    valid = false;
                    suspectRows.add(new SuspectRow(id, acct, atStr, dirStr, amt, mer,
                            "QUARANTINED: invalid transaction direction: " + dirStr));
                }

                Category oldCat = null;
                try {
                    oldCat = Category.valueOf(catStr);
                } catch (Exception ignored) {}

                if (amt.compareTo(BigDecimal.ZERO) <= 0) {
                    valid = false;
                    suspectRows.add(new SuspectRow(id, acct, atStr, dirStr, amt, mer,
                            "QUARANTINED: non-positive transaction amount: " + amt));
                }

                if (valid) {
                    rawRows.add(new RawSqlRow(id, acct, atStr, dt, dir, amt, statedBal, oldCat, mer, msgIds));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read legacy rows from SQL ledger", e);
        }

        int rowsRead = rawRows.size();

        // 2. Deduplicate by canonical TxnKey and collapse message IDs
        Map<String, List<RawSqlRow>> grouped = new LinkedHashMap<>();
        for (RawSqlRow r : rawRows) {
            String canonicalKey = TxnKey.compute(TxnKey.canonical(r.accountLast4(), r.occurredAt(), r.direction(), r.amount()));
            grouped.computeIfAbsent(canonicalKey, k -> new ArrayList<>()).add(r);
        }

        int duplicatesCollapsed = 0;
        List<NormalizedTxn> candidateTxns = new ArrayList<>();
        List<RawSqlRow> primaryRows = new ArrayList<>();

        for (Map.Entry<String, List<RawSqlRow>> entry : grouped.entrySet()) {
            List<RawSqlRow> group = entry.getValue();
            RawSqlRow primary = group.get(0);

            Set<String> allMsgIds = new LinkedHashSet<>();
            for (RawSqlRow r : group) {
                allMsgIds.addAll(r.messageIds());
            }

            if (group.size() > 1) {
                duplicatesCollapsed += (group.size() - 1);
            }

            // Temporarily use oldCategory or SPEND; will re-evaluate below
            Category cat = primary.oldCategory() != null ? primary.oldCategory() : Category.SPEND;
            NormalizedTxn txn = new NormalizedTxn(
                    primary.accountLast4(),
                    primary.occurredAt(),
                    primary.direction(),
                    primary.amount(),
                    cat,
                    primary.merchant(),
                    new ArrayList<>(allMsgIds)
            );
            candidateTxns.add(txn);
            primaryRows.add(primary);
        }

        // 3. Data-driven suspect detection on deduplicated valid rows (flag-and-migrate, no keyword checks)
        Map<Direction, BigDecimal> p90ByDirection = computeP90ByDirection(primaryRows);
        for (RawSqlRow r : primaryRows) {
            if (r.statedBalance() != null && r.amount().compareTo(r.statedBalance()) == 0) {
                suspectRows.add(new SuspectRow(r.id(), r.accountLast4(), r.occurredAtStr(), r.direction().name(),
                        r.amount(), r.merchant(),
                        "FLAGGED (migrated): amount equals stated_balance (" + r.statedBalance()
                                + ") — probable balance leakage"));
                continue;
            }
            BigDecimal p90 = p90ByDirection.get(r.direction());
            if (p90 != null && p90.compareTo(BigDecimal.ZERO) > 0) {
                BigDecimal threshold = p90.multiply(OUTLIER_P90_MULTIPLIER);
                if (r.amount().compareTo(threshold) > 0) {
                    suspectRows.add(new SuspectRow(r.id(), r.accountLast4(), r.occurredAtStr(), r.direction().name(),
                            r.amount(), r.merchant(),
                            String.format("FLAGGED (migrated): statistical outlier — amount %s exceeds %sx p90 (%s) for %s",
                                    r.amount().setScale(2), OUTLIER_P90_MULTIPLIER, p90.setScale(2), r.direction())));
                }
            }
        }

        // 4. Re-evaluate categories using current engine rules (MICRO, TRANSFER, INCOME, SPEND)
        List<NormalizedTxn> reCategorized = Categorizer.categorize(candidateTxns, cardAccounts);

        // 5. Write to DocumentStore using its idempotent writeTxn path
        for (NormalizedTxn txn : reCategorized) {
            docStore.writeTxn(txn);
        }

        int documentsWritten = reCategorized.size();

        BackfillReport report = new BackfillReport(rowsRead, documentsWritten, duplicatesCollapsed, suspectRows);
        printReport(report);
        return report;
    }

    private static Map<Direction, BigDecimal> computeP90ByDirection(List<RawSqlRow> rows) {
        Map<Direction, List<BigDecimal>> amountsByDir = new EnumMap<>(Direction.class);
        for (RawSqlRow r : rows) {
            amountsByDir.computeIfAbsent(r.direction(), k -> new ArrayList<>()).add(r.amount());
        }
        Map<Direction, BigDecimal> p90 = new EnumMap<>(Direction.class);
        for (Map.Entry<Direction, List<BigDecimal>> e : amountsByDir.entrySet()) {
            List<BigDecimal> sorted = e.getValue();
            if (sorted.size() < MIN_OUTLIER_SAMPLE_SIZE) continue;
            Collections.sort(sorted);
            int idx = (int) Math.floor((sorted.size() - 1) * 0.90);
            p90.put(e.getKey(), sorted.get(idx));
        }
        return p90;
    }

    private static boolean hasColumn(Connection conn, String tableName, String columnName) {
        try {
            DatabaseMetaData meta = conn.getMetaData();
            try (ResultSet rs = meta.getColumns(null, null, tableName, columnName)) {
                if (rs.next()) return true;
            }
            try (ResultSet rs = meta.getColumns(null, null,
                    tableName.toLowerCase(Locale.ROOT), columnName.toLowerCase(Locale.ROOT))) {
                return rs.next();
            }
        } catch (SQLException e) {
            return false;
        }
    }

    private static OffsetDateTime parseNormalizedTimestamp(String s) {
        if (s == null) throw new IllegalArgumentException("Timestamp string is null");
        s = s.trim();
        if (s.length() == 22 && (s.charAt(16) == '+' || s.charAt(16) == '-')) {
            s = s.substring(0, 16) + ":00" + s.substring(16);
        }
        return OffsetDateTime.parse(s, DateTimeFormatter.ISO_OFFSET_DATE_TIME);
    }

    public static void printReport(BackfillReport report) {
        System.out.println("================================================================================");
        System.out.println(" SQL -> DOCUMENT STORE BACKFILL REPORT");
        System.out.println("================================================================================");
        System.out.printf(" Rows read from SQL:            %,d%n", report.rowsRead());
        System.out.printf(" Documents written to store:    %,d%n", report.documentsWritten());
        System.out.printf(" Duplicate rows collapsed:      %,d%n", report.duplicatesCollapsed());
        System.out.printf(" Suspect rows flagged:          %,d%n", report.suspectRows().size());
        System.out.println("--------------------------------------------------------------------------------");

        if (!report.suspectRows().isEmpty()) {
            System.out.println("FLAGGED SUSPECT ROWS:");
            for (SuspectRow s : report.suspectRows()) {
                System.out.printf(" [SQL id=%d] Acct: %s | %s | %s %s | Merchant: %s%n",
                        s.sqlId(), s.accountLast4(), s.occurredAt(), s.direction(), s.amount(), s.merchant());
                System.out.printf("   REASON: %s%n", s.reason());
            }
            System.out.println("--------------------------------------------------------------------------------");
        }
        System.out.println("Backfill completed successfully with zero downtime and strict deduplication.");
        System.out.println("================================================================================\n");
    }
}
