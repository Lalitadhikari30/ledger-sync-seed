package in.simplifymoney.ledgersync;

import in.simplifymoney.ledgersync.ingest.IngestService;
import in.simplifymoney.ledgersync.json.Json;
import in.simplifymoney.ledgersync.model.Category;
import in.simplifymoney.ledgersync.model.NormalizedTxn;
import in.simplifymoney.ledgersync.parse.Parsers;
import in.simplifymoney.ledgersync.report.Reports;
import in.simplifymoney.ledgersync.store.InMemoryLedgerStore;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Runs the whole pipeline in memory against fixtures/corpus-a.jsonl and prints
 * what it produced next to what fixtures/corpus-a-totals.json says it should
 * have produced.
 *
 * No database, no network, no test framework. `./gradlew selfCheck` or `./verify.sh`.
 */
public final class SelfCheck {

    public static void main(String[] args) throws Exception {
        Path corpus = Path.of(args.length > 0 ? args[0] : "fixtures/corpus-a.jsonl");
        Path totals = Path.of(args.length > 1 ? args[1] : "fixtures/corpus-a-totals.json");

        InMemoryLedgerStore store = new InMemoryLedgerStore();
        IngestService ingest = new IngestService(new Parsers(), store);
        IngestService.Stats stats = ingest.ingestFile(corpus);

        System.out.println("INGEST");
        System.out.printf("  messages read        %d%n", stats.messagesRead());
        System.out.printf("  transactions written  %d%n", stats.transactionsWritten());
        System.out.printf("  messages skipped     %d%n", stats.messagesSkipped());
        System.out.printf("  duplicates merged    %d%n", stats.duplicatesMerged());
        if (!stats.skippedByReason().isEmpty()) {
            System.out.println("  skip breakdown:      " + stats.skippedByReason());
        }

        List<NormalizedTxn> ledger = store.all();
        Set<String> cardAccounts = store.cardAccounts();
        Map<Category, BigDecimal> cats = Reports.byCategory(ledger);
        System.out.println("\nBY CATEGORY");
        cats.forEach((c, v) -> System.out.printf("  %-9s %12s%n", c, v.setScale(2).toPlainString()));

        Map<String, Object> want = Json.parseObject(Files.readString(totals));
        @SuppressWarnings("unchecked")
        Map<String, Object> wantAccounts = (Map<String, Object>) want.get("accounts");

        @SuppressWarnings("unchecked")
        Map<String, Object> summaryDoc = (Map<String, Object>) Reports.summary(ledger).get("accounts");

        System.out.println("\nAGAINST " + totals);
        System.out.printf("  transactions   expected %s, produced %d%n",
                want.get("transactions_expected"), ledger.size());

        for (String acct : summaryDoc.keySet()) {
            @SuppressWarnings("unchecked")
            Map<String, Object> got = (Map<String, Object>) summaryDoc.get(acct);
            System.out.printf("\nAccount **%s:%n", acct);
            if (!wantAccounts.containsKey(acct)) {
                String label = cardAccounts.contains(acct)
                        ? "account not in totals file - credit card"
                        : "account not in totals file";
                System.out.println("   (" + label + ")");
                System.out.printf("   spend: %s, micro_count: %s%n", got.get("spend"), got.get("micro_count"));
                continue;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> w = (Map<String, Object>) wantAccounts.get(acct);
            String[] metrics = {"spend", "income", "micro_total", "transferred_out", "transferred_in", "micro_count"};
            for (String m : metrics) {
                Object gVal = got.get(m);
                Object wVal = w.get(m);
                boolean match = Objects.equals(String.valueOf(gVal), String.valueOf(wVal));
                if (match) {
                    System.out.printf("   %-16s %10s (OK)%n", m, gVal);
                } else {
                    BigDecimal diff = new BigDecimal(String.valueOf(wVal)).subtract(new BigDecimal(String.valueOf(gVal)));
                    System.out.printf("   %-16s got %s want %s -> MISMATCH %s%n", m, gVal, wVal, diff.toPlainString());
                }
            }
        }

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> discrepancies = (List<Map<String, Object>>)
                Reports.reconciliation(ledger, store.allStatedBalances(), want, cardAccounts)
                        .get("discrepancies");
        if (discrepancies != null && !discrepancies.isEmpty()) {
            System.out.println("\n== BALANCE-CHAIN DISCREPANCIES");
            for (Map<String, Object> d : discrepancies) {
                System.out.printf("   Account %s: %s%n", d.get("account_last4"), d.get("note"));
            }
        }
    }
}
