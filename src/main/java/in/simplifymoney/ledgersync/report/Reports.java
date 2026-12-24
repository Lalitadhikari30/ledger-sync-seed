package in.simplifymoney.ledgersync.report;

import in.simplifymoney.ledgersync.model.Category;
import in.simplifymoney.ledgersync.model.Direction;
import in.simplifymoney.ledgersync.model.NormalizedTxn;
import in.simplifymoney.ledgersync.model.TxnKey;

import java.math.BigDecimal;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Report generation: ledger.json, summary.json, and reconciliation.json.
 */
public final class Reports {

    private Reports() {}

    private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(2);

    public static Map<String, Object> summary(List<NormalizedTxn> ledger) {
        Map<String, Object> accounts = new LinkedHashMap<>();
        for (String acct : new TreeSet<>(ledger.stream()
                .map(NormalizedTxn::accountLast4).toList())) {

            BigDecimal spend = ZERO;
            BigDecimal income = ZERO;
            BigDecimal microTotal = ZERO;
            int microCount = 0;
            BigDecimal transferredOut = ZERO;
            BigDecimal transferredIn = ZERO;

            for (NormalizedTxn t : ledger) {
                if (!t.accountLast4().equals(acct)) continue;
                switch (t.category()) {
                    case SPEND -> spend = spend.add(t.amount());
                    case INCOME -> income = income.add(t.amount());
                    case MICRO -> {
                        microTotal = microTotal.add(t.amount());
                        microCount++;
                    }
                    case TRANSFER -> {
                        if (t.direction() == Direction.DEBIT) {
                            transferredOut = transferredOut.add(t.amount());
                        } else {
                            transferredIn = transferredIn.add(t.amount());
                        }
                    }
                }
            }

            Map<String, Object> a = new LinkedHashMap<>();
            a.put("spend", spend.setScale(2).toPlainString());
            a.put("income", income.setScale(2).toPlainString());
            a.put("micro_count", microCount);
            a.put("micro_total", microTotal.setScale(2).toPlainString());
            a.put("transferred_out", transferredOut.setScale(2).toPlainString());
            a.put("transferred_in", transferredIn.setScale(2).toPlainString());
            accounts.put(acct, a);
        }
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("accounts", accounts);
        return doc;
    }

    public static Map<String, Object> ledgerDocument(List<NormalizedTxn> ledger) {
        Comparator<NormalizedTxn> cmp = Comparator
                .comparing(NormalizedTxn::occurredAt)
                .thenComparing(NormalizedTxn::accountLast4)
                .thenComparing(NormalizedTxn::direction)
                .thenComparing(NormalizedTxn::amount)
                .thenComparing(TxnKey::of);

        List<Object> rows = ledger.stream()
                .sorted(cmp)
                .map(t -> {
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("account_last4", t.accountLast4());
                    r.put("occurred_at", t.occurredAt().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
                    r.put("direction", t.direction().name().toLowerCase(Locale.ROOT));
                    r.put("amount", t.amount().setScale(2).toPlainString());
                    r.put("category", t.category().name());
                    r.put("merchant", t.merchant());
                    r.put("source_message_ids", t.sourceMessageIds());
                    return (Object) r;
                }).toList();
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("transactions", rows);
        return doc;
    }

    public static Map<String, Object> reconciliation(List<NormalizedTxn> ledger) {
        return reconciliation(ledger, Map.of(), null);
    }

    public static Map<String, Object> reconciliation(List<NormalizedTxn> ledger, Map<String, BigDecimal> balances) {
        return reconciliation(ledger, balances, null);
    }

    public static Map<String, Object> reconciliation(List<NormalizedTxn> ledger,
                                                     Map<String, BigDecimal> balances,
                                                     Map<String, Object> totalsConfig) {
        return reconciliation(ledger, balances, totalsConfig, Set.of());
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> reconciliation(List<NormalizedTxn> ledger,
                                                     Map<String, BigDecimal> balances,
                                                     Map<String, Object> totalsConfig,
                                                     Set<String> cardAccounts) {
        Map<String, Object> totalsAccounts = null;
        if (totalsConfig != null && totalsConfig.containsKey("accounts")) {
            totalsAccounts = (Map<String, Object>) totalsConfig.get("accounts");
        }

        Map<String, Object> accountsReport = new LinkedHashMap<>();
        List<Map<String, Object>> topDiscrepancies = new ArrayList<>();

        Set<String> cards = cardAccounts != null ? cardAccounts : Set.of();
        Set<String> nonCardAccounts = new TreeSet<>();
        for (NormalizedTxn t : ledger) {
            if (!cards.contains(t.accountLast4())) {
                nonCardAccounts.add(t.accountLast4());
            }
        }

        Comparator<NormalizedTxn> timeCmp = Comparator
                .comparing(NormalizedTxn::occurredAt)
                .thenComparing(NormalizedTxn::direction)
                .thenComparing(NormalizedTxn::amount);

        for (String acct : nonCardAccounts) {
            List<NormalizedTxn> txns = ledger.stream()
                    .filter(t -> t.accountLast4().equals(acct))
                    .sorted(timeCmp)
                    .toList();

            BigDecimal opening = null;
            BigDecimal expectedClosing = null;
            if (totalsAccounts != null && totalsAccounts.containsKey(acct)) {
                Map<String, Object> a = (Map<String, Object>) totalsAccounts.get(acct);
                opening = new BigDecimal(String.valueOf(a.get("opening_balance"))).setScale(2);
                expectedClosing = new BigDecimal(String.valueOf(a.get("closing_balance"))).setScale(2);
            }

            // Find first transaction with stated balance if opening is not configured
            if (opening == null) {
                for (NormalizedTxn t : txns) {
                    BigDecimal sb = balances.get(TxnKey.of(t));
                    if (sb != null) {
                        opening = t.direction() == Direction.CREDIT
                                ? sb.subtract(t.amount())
                                : sb.add(t.amount());
                        break;
                    }
                }
            }
            if (opening == null) opening = ZERO;

            BigDecimal computed = opening; // Never re-anchored: opening + credits - debits
            BigDecimal anchored = opening; // Re-anchored after each gap solely to isolate incremental gaps
            NormalizedTxn prevWithBalance = null;
            BigDecimal prevStatedBalance = opening;
            List<Map<String, Object>> acctDiscrepancies = new ArrayList<>();

            for (NormalizedTxn t : txns) {
                computed = t.direction() == Direction.CREDIT
                        ? computed.add(t.amount())
                        : computed.subtract(t.amount());
                anchored = t.direction() == Direction.CREDIT
                        ? anchored.add(t.amount())
                        : anchored.subtract(t.amount());

                BigDecimal sb = balances.get(TxnKey.of(t));
                if (sb != null) {
                    if (sb.compareTo(anchored) != 0) {
                        BigDecimal residual = sb.subtract(anchored);
                        BigDecimal gapAmount = residual.abs().setScale(2);
                        String dirStr = residual.compareTo(BigDecimal.ZERO) < 0 ? "missing_debit" : "missing_credit";

                        String prevInfo = prevWithBalance != null
                                ? prevWithBalance.merchant() + " (stated: " + prevStatedBalance + ") at " + prevWithBalance.occurredAt().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
                                : "opening balance " + opening;
                        String currInfo = t.merchant() + " (stated: " + sb + ") at " + t.occurredAt().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);

                        String note = String.format(
                                "Balance fell %s more than recorded transactions explain (%s). Bracketing: %s and %s.",
                                gapAmount.toPlainString(), dirStr, prevInfo, currInfo);

                        Map<String, Object> disc = new LinkedHashMap<>();
                        disc.put("account_last4", acct);
                        disc.put("occurred_at", t.occurredAt().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
                        disc.put("amount", gapAmount.toPlainString());
                        disc.put("direction", dirStr);
                        disc.put("residual", residual.setScale(2).toPlainString());
                        disc.put("note", note);

                        acctDiscrepancies.add(disc);
                        topDiscrepancies.add(disc);

                        // Re-anchor only the gap tracker so subsequent transactions don't repeat this gap
                        anchored = sb;
                    }
                    prevWithBalance = t;
                    prevStatedBalance = sb;
                }
            }

            Map<String, Object> acctReport = new LinkedHashMap<>();
            acctReport.put("status", acctDiscrepancies.isEmpty() ? "MATCHED" : "DISCREPANCY");
            acctReport.put("opening_balance", opening.setScale(2).toPlainString());
            acctReport.put("ledger_closing_balance", computed.setScale(2).toPlainString());
            if (expectedClosing != null) {
                acctReport.put("bank_closing_balance", expectedClosing.setScale(2).toPlainString());
            }
            acctReport.put("discrepancies", acctDiscrepancies);
            accountsReport.put(acct, acctReport);
        }

        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("accounts", accountsReport);
        doc.put("discrepancies", topDiscrepancies);
        return doc;
    }

    public static Map<Category, BigDecimal> byCategory(List<NormalizedTxn> ledger) {
        Map<Category, BigDecimal> out = new LinkedHashMap<>();
        for (Category c : Category.values()) out.put(c, ZERO);
        for (NormalizedTxn t : ledger) {
            out.put(t.category(), out.get(t.category()).add(t.amount()));
        }
        return out;
    }
}
