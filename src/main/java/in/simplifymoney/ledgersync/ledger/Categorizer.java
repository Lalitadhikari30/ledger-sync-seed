package in.simplifymoney.ledgersync.ledger;

import in.simplifymoney.ledgersync.model.Category;
import in.simplifymoney.ledgersync.model.Direction;
import in.simplifymoney.ledgersync.model.NormalizedTxn;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.*;

/**
 * Deterministic categorization engine implementing the four-stage decision order:
 * 1. TRANSFER: DEBIT on account A paired 1-to-1 with CREDIT on account B (non-card, same amount, |gap| <= 10m, nearest first)
 * 2. INCOME: remaining CREDITs
 * 3. MICRO: remaining DEBITs with amount <= 100.00, non-card, merchant starting with UPI
 * 4. SPEND: remaining DEBITs
 */
public final class Categorizer {

    private Categorizer() {}

    private static final BigDecimal MICRO_MAX = new BigDecimal("100.00");

    public static List<NormalizedTxn> categorize(List<NormalizedTxn> txns) {
        return categorize(txns, Set.of("3310"));
    }

    public static List<NormalizedTxn> categorize(List<NormalizedTxn> txns, Set<String> cardAccounts) {
        if (txns.isEmpty()) return List.of();

        List<NormalizedTxn> debits = new ArrayList<>();
        List<NormalizedTxn> credits = new ArrayList<>();

        for (NormalizedTxn t : txns) {
            if (cardAccounts.contains(t.accountLast4())) continue;
            if (t.direction() == Direction.DEBIT) {
                debits.add(t);
            } else {
                credits.add(t);
            }
        }

        record Candidate(long gapSeconds, int debitIndex, int creditIndex) implements Comparable<Candidate> {
            @Override
            public int compareTo(Candidate o) {
                return Long.compare(this.gapSeconds, o.gapSeconds);
            }
        }

        List<Candidate> candidates = new ArrayList<>();
        for (int i = 0; i < debits.size(); i++) {
            NormalizedTxn d = debits.get(i);
            for (int j = 0; j < credits.size(); j++) {
                NormalizedTxn c = credits.get(j);
                if (d.accountLast4().equals(c.accountLast4())) continue;
                if (d.amount().compareTo(c.amount()) != 0) continue;

                long gap = Math.abs(Duration.between(d.occurredAt(), c.occurredAt()).toSeconds());
                if (gap <= 600) {
                    candidates.add(new Candidate(gap, i, j));
                }
            }
        }

        Collections.sort(candidates);

        Set<Integer> usedDebits = new HashSet<>();
        Set<Integer> usedCredits = new HashSet<>();
        Set<NormalizedTxn> transferTxns = Collections.newSetFromMap(new IdentityHashMap<>());

        for (Candidate cand : candidates) {
            if (usedDebits.contains(cand.debitIndex()) || usedCredits.contains(cand.creditIndex())) {
                continue;
            }
            usedDebits.add(cand.debitIndex());
            usedCredits.add(cand.creditIndex());
            transferTxns.add(debits.get(cand.debitIndex()));
            transferTxns.add(credits.get(cand.creditIndex()));
        }

        List<NormalizedTxn> result = new ArrayList<>(txns.size());
        for (NormalizedTxn t : txns) {
            Category cat;
            if (transferTxns.contains(t)) {
                cat = Category.TRANSFER;
            } else if (t.direction() == Direction.CREDIT) {
                cat = Category.INCOME;
            } else {
                boolean isCard = cardAccounts.contains(t.accountLast4());
                if (!isCard
                        && t.amount().compareTo(MICRO_MAX) <= 0
                        && t.merchant() != null
                        && t.merchant().trim().toUpperCase(Locale.ROOT).startsWith("UPI")) {
                    cat = Category.MICRO;
                } else {
                    cat = Category.SPEND;
                }
            }

            if (t.category() == cat) {
                result.add(t);
            } else {
                result.add(new NormalizedTxn(
                        t.accountLast4(),
                        t.occurredAt(),
                        t.direction(),
                        t.amount(),
                        cat,
                        t.merchant(),
                        t.sourceMessageIds()));
            }
        }

        return result;
    }
}
