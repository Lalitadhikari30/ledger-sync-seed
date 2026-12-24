package in.simplifymoney.ledgersync.bench;

import in.simplifymoney.ledgersync.model.Category;
import in.simplifymoney.ledgersync.model.Direction;
import in.simplifymoney.ledgersync.model.NormalizedTxn;
import in.simplifymoney.ledgersync.store.DocumentStore;
import in.simplifymoney.ledgersync.store.InMemoryDocumentStore;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.TimeUnit;

public final class BenchmarkRunner {

    private static final String[] ACCOUNTS = {"1001", "1002", "1003", "1042", "2053", "3064", "4075", "5086", "6097", "7108"};
    private static final String[] MERCHANTS = {"SWIGGY", "ZOMATO", "AMAZON", "UBER", "FLIPKART", "BLINKIT", "CRED", "NETFLIX", "STARBUCKS", "APOLLO"};

    public static void run(DocumentStore store, int n) {
        System.out.println("================================================================================");
        System.out.println(" DYNAMODB SINGLE-TABLE DESIGN BENCHMARK");
        System.out.printf(" Populating %,d synthetic transactions across %d accounts & 12 months...%n", n, ACCOUNTS.length);
        System.out.println("================================================================================");

        store.createTableIfNotExists();

        long popStart = System.nanoTime();
        Random rng = new Random(42);
        List<String> sampleMessageIds = new ArrayList<>();

        for (int i = 0; i < n; i++) {
            String acct = ACCOUNTS[rng.nextInt(ACCOUNTS.length)];
            int month = 1 + (i % 12);
            int day = 1 + (rng.nextInt(28));
            int hour = rng.nextInt(24);
            int min = rng.nextInt(60);
            int sec = rng.nextInt(60);
            OffsetDateTime at = OffsetDateTime.of(2026, month, day, hour, min, sec, 0, ZoneOffset.ofHoursMinutes(5, 30));

            Direction dir = (rng.nextInt(10) < 7) ? Direction.DEBIT : Direction.CREDIT;
            BigDecimal amt = BigDecimal.valueOf(10 + rng.nextInt(9900)).setScale(2, RoundingMode.UNNECESSARY);
            Category cat = Category.values()[rng.nextInt(Category.values().length)];
            String merchant = MERCHANTS[rng.nextInt(MERCHANTS.length)];
            String msgId = "m-bench-" + i;
            if (i % 100 == 0) {
                sampleMessageIds.add(msgId);
            }

            NormalizedTxn txn = new NormalizedTxn(acct, at, dir, amt, cat, merchant, List.of(msgId));
            store.writeTxn(txn);
            if ((i + 1) % 25_000 == 0) {
                System.out.printf("  populated %,d / %,d transactions...%n", i + 1, n);
            }
        }

        long popDurationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - popStart);
        System.out.printf("Population completed in %,d ms.%n%n", popDurationMs);

        // Warm up
        for (int i = 0; i < 50; i++) {
            store.queryAccountMonth(ACCOUNTS[0], "2026-07");
            store.queryCategoryTotals(ACCOUNTS[0]);
            if (!sampleMessageIds.isEmpty()) {
                store.findByMessageId(sampleMessageIds.get(0));
            }
        }

        // Benchmark Q1: Account month query, newest first (real ScannedCount / Count)
        int q1Iterations = 500;
        long[] q1Latencies = new long[q1Iterations];
        long q1ScannedTotal = 0;
        long q1ReturnedTotal = 0;
        for (int i = 0; i < q1Iterations; i++) {
            String acct = ACCOUNTS[i % ACCOUNTS.length];
            String ym = String.format("2026-%02d", 1 + (i % 12));
            long t0 = System.nanoTime();
            DocumentStore.QueryResult<List<NormalizedTxn>> res = store.queryAccountMonthWithMetrics(acct, ym);
            q1Latencies[i] = System.nanoTime() - t0;
            q1ScannedTotal += res.metrics().scannedCount();
            q1ReturnedTotal += res.metrics().returnedCount();
        }
        Arrays.sort(q1Latencies);
        double q1AvgScanned = (double) q1ScannedTotal / q1Iterations;
        double q1AvgReturned = (double) q1ReturnedTotal / q1Iterations;

        // Benchmark Q2: Category totals query (real ScannedCount / Count)
        int q2Iterations = 1000;
        long[] q2Latencies = new long[q2Iterations];
        long q2ScannedTotal = 0;
        long q2ReturnedTotal = 0;
        for (int i = 0; i < q2Iterations; i++) {
            String acct = ACCOUNTS[i % ACCOUNTS.length];
            long t0 = System.nanoTime();
            DocumentStore.QueryResult<Map<Category, DocumentStore.CategoryTotal>> res =
                    store.queryCategoryTotalsWithMetrics(acct);
            q2Latencies[i] = System.nanoTime() - t0;
            q2ScannedTotal += res.metrics().scannedCount();
            q2ReturnedTotal += res.metrics().returnedCount();
        }
        Arrays.sort(q2Latencies);
        double q2AvgScanned = (double) q2ScannedTotal / q2Iterations;
        double q2AvgReturned = (double) q2ReturnedTotal / q2Iterations;

        // Benchmark Q3: Message pointer lookup (real ScannedCount / Count)
        int q3Iterations = Math.min(1000, sampleMessageIds.size());
        long[] q3Latencies = new long[q3Iterations];
        long q3ScannedTotal = 0;
        long q3ReturnedTotal = 0;
        for (int i = 0; i < q3Iterations; i++) {
            String mid = sampleMessageIds.get(i % sampleMessageIds.size());
            long t0 = System.nanoTime();
            DocumentStore.QueryResult<Optional<NormalizedTxn>> res = store.findByMessageIdWithMetrics(mid);
            q3Latencies[i] = System.nanoTime() - t0;
            q3ScannedTotal += res.metrics().scannedCount();
            q3ReturnedTotal += res.metrics().returnedCount();
        }
        Arrays.sort(q3Latencies);
        double q3AvgScanned = q3Iterations > 0 ? (double) q3ScannedTotal / q3Iterations : 0.0;
        double q3AvgReturned = q3Iterations > 0 ? (double) q3ReturnedTotal / q3Iterations : 0.0;

        // Real paginated full-table Scan for naive cost baseline
        DocumentStore.QueryMetrics fullScanMetrics = store.scanCountMetrics(null);
        long scanScannedCount = fullScanMetrics.scannedCount();
        long scanMatchedCount = fullScanMetrics.returnedCount();

        // Print Latency Results
        System.out.println("LATENCY & THROUGHPUT BENCHMARK");
        System.out.println("--------------------------------------------------------------------------------");
        System.out.printf("%-10s | %-16s | %-10s | %-10s | %-10s | %-14s%n",
                "Query", "Access Pattern", "p50 (us)", "p95 (us)", "p99 (us)", "Avg Returned");
        System.out.println("--------------------------------------------------------------------------------");
        printRow("Q1", "Account Month", q1Latencies, q1AvgReturned);
        printRow("Q2", "Category Totals", q2Latencies, q2AvgReturned);
        printRow("Q3", "Message Pointer", q3Latencies, q3AvgReturned);
        System.out.println("--------------------------------------------------------------------------------");

        // Cost Analysis: real measured ScannedCount / Count vs real paginated Scan
        System.out.println("\nCOST ANALYSIS: SINGLE-TABLE QUERY VS NAIVE FULL SCAN (REAL SCANNEDCOUNT/COUNT)");
        System.out.println("--------------------------------------------------------------------------------");
        System.out.printf("%-6s | %-15s | %-15s | %-15s | %-15s%n",
                "Query", "Avg ScannedCnt", "Avg Count", "Scan ScannedCnt", "Efficiency Gain");
        System.out.println("--------------------------------------------------------------------------------");
        System.out.printf("%-6s | %15.1f | %15.1f | %,15d | %10.1fx fewer%n",
                "Q1", q1AvgScanned, q1AvgReturned, scanScannedCount, scanScannedCount / Math.max(1.0, q1AvgScanned));
        System.out.printf("%-6s | %15.1f | %15.1f | %,15d | %10.1fx fewer%n",
                "Q2", q2AvgScanned, q2AvgReturned, scanScannedCount, scanScannedCount / Math.max(1.0, q2AvgScanned));
        System.out.printf("%-6s | %15.1f | %15.1f | %,15d | %10.1fx fewer%n",
                "Q3", q3AvgScanned, q3AvgReturned, scanScannedCount, scanScannedCount / Math.max(1.0, q3AvgScanned));
        System.out.println("--------------------------------------------------------------------------------");
        System.out.printf("Q1 (%d runs): total ScannedCount=%,d, total Count=%,d, avg ScannedCount=%.1f, avg Count=%.1f%n",
                q1Iterations, q1ScannedTotal, q1ReturnedTotal, q1AvgScanned, q1AvgReturned);
        System.out.printf("Q2 (%d runs): total ScannedCount=%,d, total Count=%,d, avg ScannedCount=%.1f, avg Count=%.1f%n",
                q2Iterations, q2ScannedTotal, q2ReturnedTotal, q2AvgScanned, q2AvgReturned);
        System.out.printf("Q3 (%d runs): total ScannedCount=%,d, total Count=%,d, avg ScannedCount=%.1f, avg Count=%.1f%n",
                q3Iterations, q3ScannedTotal, q3ReturnedTotal, q3AvgScanned, q3AvgReturned);
        System.out.printf("Full-table Scan (Select=COUNT): ScannedCount=%,d, Count=%,d%n", scanScannedCount, scanMatchedCount);
        System.out.println("================================================================================\n");
    }

    private static void printRow(String name, String desc, long[] latenciesNanos, double avgReturned) {
        double p50 = latenciesNanos[(int) (latenciesNanos.length * 0.50)] / 1_000.0;
        double p95 = latenciesNanos[(int) (latenciesNanos.length * 0.95)] / 1_000.0;
        double p99 = latenciesNanos[(int) (latenciesNanos.length * 0.99)] / 1_000.0;
        System.out.printf("%-10s | %-16s | %10.1f | %10.1f | %10.1f | %14.1f%n",
                name, desc, p50, p95, p99, avgReturned);
    }
}
