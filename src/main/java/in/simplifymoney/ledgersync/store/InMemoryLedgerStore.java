package in.simplifymoney.ledgersync.store;

import in.simplifymoney.ledgersync.model.NormalizedTxn;
import in.simplifymoney.ledgersync.model.TxnKey;

import java.math.BigDecimal;
import java.util.*;

/** Used by SelfCheck and by tests. Implements idempotent upsert semantics. */
public final class InMemoryLedgerStore implements LedgerStore {

    private final Map<String, NormalizedTxn> txns = new LinkedHashMap<>();
    private final Map<String, BigDecimal> statedBalances = new HashMap<>();
    private final Set<String> cardAccounts = new HashSet<>();

    @Override
    public synchronized void save(NormalizedTxn txn) {
        save(TxnKey.of(txn), txn, null, false);
    }

    public synchronized void save(NormalizedTxn txn, BigDecimal statedBalance) {
        save(TxnKey.of(txn), txn, statedBalance, false);
    }

    public synchronized void save(String key, NormalizedTxn txn, BigDecimal statedBalance) {
        save(key, txn, statedBalance, false);
    }

    public synchronized void save(String key, NormalizedTxn txn, BigDecimal statedBalance, boolean isCard) {
        if (isCard) {
            cardAccounts.add(txn.accountLast4());
        }
        NormalizedTxn existing = txns.get(key);
        if (existing == null) {
            txns.put(key, txn);
            if (statedBalance != null) statedBalances.put(key, statedBalance);
        } else {
            Set<String> ids = new TreeSet<>(existing.sourceMessageIds());
            ids.addAll(txn.sourceMessageIds());
            NormalizedTxn merged = new NormalizedTxn(
                    txn.accountLast4(),
                    txn.occurredAt(),
                    txn.direction(),
                    txn.amount(),
                    txn.category(),
                    txn.merchant(),
                    new ArrayList<>(ids));
            txns.put(key, merged);
            if (statedBalance != null && !statedBalances.containsKey(key)) {
                statedBalances.put(key, statedBalance);
            }
        }
    }

    @Override
    public synchronized Set<String> cardAccounts() {
        return Collections.unmodifiableSet(new HashSet<>(cardAccounts));
    }

    public synchronized void updateCategory(NormalizedTxn txn) {
        String key = TxnKey.of(txn);
        if (txns.containsKey(key)) {
            txns.put(key, txn);
        }
    }

    public synchronized void updateCategory(String key, NormalizedTxn txn) {
        if (txns.containsKey(key)) {
            txns.put(key, txn);
        }
    }

    public synchronized BigDecimal statedBalance(String txnKey) {
        return statedBalances.get(txnKey);
    }

    public synchronized Map<String, BigDecimal> allStatedBalances() {
        return Collections.unmodifiableMap(new HashMap<>(statedBalances));
    }

    @Override
    public synchronized List<NormalizedTxn> all() {
        return Collections.unmodifiableList(new ArrayList<>(txns.values()));
    }

    @Override
    public synchronized long count() {
        return txns.size();
    }
}
