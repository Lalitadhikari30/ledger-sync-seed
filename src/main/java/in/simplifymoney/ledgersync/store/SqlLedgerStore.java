package in.simplifymoney.ledgersync.store;

import in.simplifymoney.ledgersync.model.Category;
import in.simplifymoney.ledgersync.model.Direction;
import in.simplifymoney.ledgersync.model.NormalizedTxn;
import in.simplifymoney.ledgersync.model.TxnKey;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * The store this service has used since it was written: a single relational
 * table, reached over plain JDBC.
 *
 * Implements idempotent upsert by txn_key, merging source_message_ids.
 */
public final class SqlLedgerStore implements LedgerStore, AutoCloseable {

    private static final String URL_PREFIX = "jdbc:h2:";
    private final Connection conn;

    public SqlLedgerStore(Path dbFile) {
        try {
            this.conn = DriverManager.getConnection(
                    URL_PREFIX + dbFile.toAbsolutePath() + ";MODE=LEGACY", "sa", "");
        } catch (SQLException e) {
            throw new IllegalStateException(
                    "could not open the ledger database at " + dbFile
                            + " (is the H2 driver on the runtime classpath?)", e);
        }
    }

    public Connection connection() {
        return conn;
    }

    /** Applies every db/migration/V*.sql in filename order. */
    public void migrate(Path migrationDir) {
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS schema_history ("
                    + "  filename VARCHAR(200) PRIMARY KEY,"
                    + "  applied_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP)");

            List<Path> files;
            try (var s = Files.list(migrationDir)) {
                files = s.filter(p -> p.getFileName().toString().endsWith(".sql")).sorted().toList();
            }
            for (Path f : files) {
                String name = f.getFileName().toString();
                try (PreparedStatement q = conn.prepareStatement(
                        "SELECT 1 FROM schema_history WHERE filename = ?")) {
                    q.setString(1, name);
                    try (ResultSet rs = q.executeQuery()) {
                        if (rs.next()) continue;
                    }
                }
                if (name.startsWith("V3")) {
                    applyV3Migration(st, f);
                } else {
                    String sql = Files.readString(f);
                    for (String stmt : sql.split(";")) {
                        if (!stmt.isBlank()) st.execute(stmt);
                    }
                }
                try (PreparedStatement ins = conn.prepareStatement(
                        "INSERT INTO schema_history(filename) VALUES (?)")) {
                    ins.setString(1, name);
                    ins.executeUpdate();
                }
                System.out.println("applied " + name);
            }
        } catch (Exception e) {
            throw new IllegalStateException("migration failed", e);
        }
    }

    private void applyV3Migration(Statement st, Path sqlFile) throws Exception {
        String sql = Files.readString(sqlFile);
        for (String stmt : sql.split(";")) {
            String trimmed = stmt.trim();
            while (trimmed.startsWith("--")) {
                int nextLine = trimmed.indexOf('\n');
                if (nextLine != -1) {
                    trimmed = trimmed.substring(nextLine + 1).trim();
                } else {
                    trimmed = "";
                }
            }
            if (trimmed.startsWith("ALTER TABLE")) {
                st.execute(trimmed);
            }
        }

        // Dedupe legacy rows and populate txn_key in Java before adding unique index
        dedupeAndNormalizeLegacyRows(st);

        // Add unique constraint
        st.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_ledger_txn_key ON ledger (txn_key)");
    }

    private void dedupeAndNormalizeLegacyRows(Statement st) throws SQLException {
        record LegacyRow(long id, String account, String occurredAt, String direction,
                         BigDecimal amount, String category, String merchant, String sourceMessageIds) {}

        List<LegacyRow> rows = new ArrayList<>();
        try (ResultSet rs = st.executeQuery("SELECT id, account_last4, occurred_at, direction, amount, category, merchant, source_message_ids FROM ledger")) {
            while (rs.next()) {
                rows.add(new LegacyRow(
                        rs.getLong(1),
                        rs.getString(2),
                        rs.getString(3),
                        rs.getString(4),
                        rs.getBigDecimal(5),
                        rs.getString(6),
                        rs.getString(7),
                        rs.getString(8)));
            }
        }

        Map<String, List<LegacyRow>> grouped = new LinkedHashMap<>();
        Map<Long, String> normalizedTimes = new HashMap<>();

        for (LegacyRow r : rows) {
            String timeStr = normalizeDateString(r.occurredAt());
            OffsetDateTime dt = OffsetDateTime.parse(timeStr);
            normalizedTimes.put(r.id(), dt.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
            String key = TxnKey.compute(TxnKey.canonical(r.account(), dt, Direction.valueOf(r.direction()), r.amount()));
            grouped.computeIfAbsent(key, k -> new ArrayList<>()).add(r);
        }

        for (Map.Entry<String, List<LegacyRow>> entry : grouped.entrySet()) {
            String key = entry.getKey();
            List<LegacyRow> group = entry.getValue();
            LegacyRow primary = group.get(0);

            Set<String> allIds = new TreeSet<>();
            for (LegacyRow row : group) {
                if (row.sourceMessageIds() != null) {
                    for (String id : row.sourceMessageIds().split(",")) {
                        if (!id.isBlank()) allIds.add(id.trim());
                    }
                }
            }
            String mergedIds = String.join(",", allIds);
            String normTime = normalizedTimes.get(primary.id());

            try (PreparedStatement upd = conn.prepareStatement(
                    "UPDATE ledger SET occurred_at = ?, txn_key = ?, source_message_ids = ? WHERE id = ?")) {
                upd.setString(1, normTime);
                upd.setString(2, key);
                upd.setString(3, mergedIds);
                upd.setLong(4, primary.id());
                upd.executeUpdate();
            }

            for (int i = 1; i < group.size(); i++) {
                try (PreparedStatement del = conn.prepareStatement("DELETE FROM ledger WHERE id = ?")) {
                    del.setLong(1, group.get(i).id());
                    del.executeUpdate();
                }
            }
        }
    }

    private static String normalizeDateString(String s) {
        if (s == null) return null;
        s = s.trim();
        if (s.length() == 22 && (s.charAt(16) == '+' || s.charAt(16) == '-')) {
            return s.substring(0, 16) + ":00" + s.substring(16);
        }
        return s;
    }

    @Override
    public void save(NormalizedTxn t) {
        save(TxnKey.of(t), t, null, null, false);
    }

    public void save(NormalizedTxn t, BigDecimal statedBalance, String balanceKind, boolean isCard) {
        save(TxnKey.of(t), t, statedBalance, balanceKind, isCard);
    }

    public void save(String key, NormalizedTxn t, BigDecimal statedBalance, String balanceKind, boolean isCard) {
        try (PreparedStatement check = conn.prepareStatement(
                "SELECT id, source_message_ids, stated_balance FROM ledger WHERE txn_key = ?")) {
            check.setString(1, key);
            try (ResultSet rs = check.executeQuery()) {
                if (rs.next()) {
                    long id = rs.getLong(1);
                    String existingIdsStr = rs.getString(2);
                    BigDecimal oldBal = rs.getBigDecimal(3);

                    Set<String> ids = new TreeSet<>();
                    if (existingIdsStr != null) {
                        for (String s : existingIdsStr.split(",")) {
                            if (!s.isBlank()) ids.add(s.trim());
                        }
                    }
                    ids.addAll(t.sourceMessageIds());
                    String mergedIds = String.join(",", ids);

                    BigDecimal bal = oldBal != null ? oldBal : statedBalance;
                    try (PreparedStatement upd = conn.prepareStatement(
                            "UPDATE ledger SET category = ?, source_message_ids = ?, stated_balance = ?, "
                                    + "balance_kind = COALESCE(balance_kind, ?), is_card = (COALESCE(is_card, FALSE) OR ?) WHERE id = ?")) {
                        upd.setString(1, t.category().name());
                        upd.setString(2, mergedIds);
                        upd.setBigDecimal(3, bal);
                        upd.setString(4, balanceKind);
                        upd.setBoolean(5, isCard);
                        upd.setLong(6, id);
                        upd.executeUpdate();
                    }
                    return;
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("could not check existing txn " + key, e);
        }

        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO ledger(account_last4, occurred_at, direction, amount,"
                        + " category, merchant, source_message_ids, txn_key, stated_balance, balance_kind, is_card)"
                        + " VALUES (?,?,?,?,?,?,?,?,?,?,?)")) {
            ps.setString(1, t.accountLast4());
            ps.setString(2, t.occurredAt().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
            ps.setString(3, t.direction().name());
            ps.setBigDecimal(4, t.amount());
            ps.setString(5, t.category().name());
            ps.setString(6, t.merchant());
            ps.setString(7, String.join(",", t.sourceMessageIds()));
            ps.setString(8, key);
            ps.setBigDecimal(9, statedBalance);
            ps.setString(10, balanceKind);
            ps.setBoolean(11, isCard);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("could not save " + t, e);
        }
    }

    public void updateCategory(NormalizedTxn t) {
        String key = TxnKey.of(t);
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE ledger SET category = ? WHERE txn_key = ?")) {
            ps.setString(1, t.category().name());
            ps.setString(2, key);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("could not update category for " + key, e);
        }
    }

    public Map<String, BigDecimal> allStatedBalances() {
        Map<String, BigDecimal> map = new HashMap<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT txn_key, stated_balance FROM ledger WHERE stated_balance IS NOT NULL")) {
            while (rs.next()) {
                map.put(rs.getString(1), rs.getBigDecimal(2).setScale(2));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("could not read stated balances", e);
        }
        return map;
    }

    @Override
    public Set<String> cardAccounts() {
        Set<String> cards = new TreeSet<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT DISTINCT account_last4 FROM ledger WHERE is_card = TRUE OR UPPER(balance_kind) = 'LIMIT'")) {
            while (rs.next()) {
                cards.add(rs.getString(1));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("could not read card accounts", e);
        }
        return cards;
    }

    @Override
    public List<NormalizedTxn> all() {
        List<NormalizedTxn> out = new ArrayList<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT account_last4, occurred_at, direction, amount, category,"
                             + " merchant, source_message_ids FROM ledger ORDER BY occurred_at")) {
            while (rs.next()) {
                out.add(new NormalizedTxn(
                        rs.getString(1),
                        OffsetDateTime.parse(normalizeDateString(rs.getString(2))),
                        Direction.valueOf(rs.getString(3)),
                        rs.getBigDecimal(4).setScale(2),
                        Category.valueOf(rs.getString(5)),
                        rs.getString(6),
                        Arrays.stream(rs.getString(7).split(","))
                                .filter(s -> !s.isBlank()).toList()));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("could not read the ledger", e);
        }
        return out;
    }

    @Override
    public long count() {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM ledger")) {
            return rs.next() ? rs.getLong(1) : 0L;
        } catch (SQLException e) {
            throw new IllegalStateException("could not count the ledger", e);
        }
    }

    public BigDecimal sumAmounts() {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT SUM(amount) FROM ledger")) {
            return rs.next() && rs.getBigDecimal(1) != null
                    ? rs.getBigDecimal(1).setScale(2) : BigDecimal.ZERO.setScale(2);
        } catch (SQLException e) {
            throw new IllegalStateException("could not total the ledger", e);
        }
    }

    @Override
    public void close() {
        try { conn.close(); } catch (SQLException ignored) { }
    }
}
