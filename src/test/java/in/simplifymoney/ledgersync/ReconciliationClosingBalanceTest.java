package in.simplifymoney.ledgersync;

import in.simplifymoney.ledgersync.ingest.IngestService;
import in.simplifymoney.ledgersync.json.Json;
import in.simplifymoney.ledgersync.model.Category;
import in.simplifymoney.ledgersync.model.Direction;
import in.simplifymoney.ledgersync.model.NormalizedTxn;
import in.simplifymoney.ledgersync.model.TxnKey;
import in.simplifymoney.ledgersync.parse.Parsers;
import in.simplifymoney.ledgersync.report.Reports;
import in.simplifymoney.ledgersync.store.InMemoryLedgerStore;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ReconciliationClosingBalanceTest {

    @Test
    @SuppressWarnings("unchecked")
    void singleMissingDebitShowsTrueComputedClosingBalanceWithoutReAnchoring() {
        // Opening = 1000.00
        // T1: debit 100.00 -> computed 900.00, stated 900.00 (OK)
        // [Missing debit of 250.00]
        // T2: debit 50.00  -> computed 850.00, stated 600.00 (gap -250.00)
        // T3: credit 20.00 -> computed 870.00, stated 620.00 (NO new gap)
        NormalizedTxn t1 = new NormalizedTxn("1111", OffsetDateTime.parse("2026-07-01T10:00:00+05:30"),
                Direction.DEBIT, new BigDecimal("100.00"), Category.SPEND, "SHOP 1", List.of("m-1"));
        NormalizedTxn t2 = new NormalizedTxn("1111", OffsetDateTime.parse("2026-07-02T10:00:00+05:30"),
                Direction.DEBIT, new BigDecimal("50.00"), Category.SPEND, "SHOP 2", List.of("m-2"));
        NormalizedTxn t3 = new NormalizedTxn("1111", OffsetDateTime.parse("2026-07-03T10:00:00+05:30"),
                Direction.CREDIT, new BigDecimal("20.00"), Category.INCOME, "REFUND", List.of("m-3"));

        Map<String, BigDecimal> balances = Map.of(
                TxnKey.of(t1), new BigDecimal("900.00"),
                TxnKey.of(t2), new BigDecimal("600.00"),
                TxnKey.of(t3), new BigDecimal("620.00"));
        Map<String, Object> totals = Map.of(
                "accounts", Map.of(
                        "1111", Map.of(
                                "opening_balance", "1000.00",
                                "closing_balance", "620.00")));

        Map<String, Object> doc = Reports.reconciliation(List.of(t1, t2, t3), balances, totals);
        Map<String, Object> acct = (Map<String, Object>) ((Map<String, Object>) doc.get("accounts")).get("1111");
        List<Map<String, Object>> discs = (List<Map<String, Object>>) acct.get("discrepancies");

        assertEquals("DISCREPANCY", acct.get("status"));
        assertEquals("1000.00", acct.get("opening_balance"));
        assertEquals("870.00", acct.get("ledger_closing_balance"),
                "ledger_closing_balance must be opening + credits - debits (870.00), not re-anchored to 620.00");
        assertEquals("620.00", acct.get("bank_closing_balance"));
        assertEquals(1, discs.size(), "Gap should be reported exactly once, not repeated on T3");
        assertEquals("250.00", discs.get(0).get("amount"));
        assertEquals("-250.00", discs.get(0).get("residual"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void multipleGapsReportEachIncrementAndUnAnchoredClosingBalance() {
        // Opening = 1000.00
        // T1: debit 100 -> computed 900, stated 800 (gap 1: -100)
        // T2: credit 50 -> computed 950, stated 900 (gap 2: +50)
        // Computed closing = 1000 - 100 + 50 = 950.00; bank closing = 900.00
        NormalizedTxn t1 = new NormalizedTxn("1111", OffsetDateTime.parse("2026-07-01T10:00:00+05:30"),
                Direction.DEBIT, new BigDecimal("100.00"), Category.SPEND, "A", List.of("m-1"));
        NormalizedTxn t2 = new NormalizedTxn("1111", OffsetDateTime.parse("2026-07-02T10:00:00+05:30"),
                Direction.CREDIT, new BigDecimal("50.00"), Category.INCOME, "B", List.of("m-2"));

        Map<String, BigDecimal> balances = Map.of(
                TxnKey.of(t1), new BigDecimal("800.00"),
                TxnKey.of(t2), new BigDecimal("900.00"));
        Map<String, Object> totals = Map.of(
                "accounts", Map.of(
                        "1111", Map.of(
                                "opening_balance", "1000.00",
                                "closing_balance", "900.00")));

        Map<String, Object> doc = Reports.reconciliation(List.of(t1, t2), balances, totals);
        Map<String, Object> acct = (Map<String, Object>) ((Map<String, Object>) doc.get("accounts")).get("1111");
        List<Map<String, Object>> discs = (List<Map<String, Object>>) acct.get("discrepancies");

        assertEquals("950.00", acct.get("ledger_closing_balance"));
        assertEquals("900.00", acct.get("bank_closing_balance"));
        assertEquals(2, discs.size());
        assertEquals("-100.00", discs.get(0).get("residual"));
        assertEquals("50.00", discs.get(1).get("residual"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void corpusAAccount4821ClosingBalanceReflectsMissing7500() throws Exception {
        InMemoryLedgerStore store = new InMemoryLedgerStore();
        new IngestService(new Parsers(), store).ingestFile(Path.of("fixtures", "corpus-a.jsonl"));
        Map<String, Object> totals = Json.parseObject(Files.readString(Path.of("fixtures", "corpus-a-totals.json")));

        Map<String, Object> doc = Reports.reconciliation(
                store.all(), store.allStatedBalances(), totals, store.cardAccounts());
        Map<String, Object> acct4821 = (Map<String, Object>) ((Map<String, Object>) doc.get("accounts")).get("4821");

        assertEquals("DISCREPANCY", acct4821.get("status"));
        assertEquals("48211.40", acct4821.get("opening_balance"));
        assertEquals("48626.34", acct4821.get("ledger_closing_balance"),
                "Computed closing balance must be 48626.34 (7500.00 above bank closing 41126.34)");
        assertEquals("41126.34", acct4821.get("bank_closing_balance"));

        List<Map<String, Object>> discs = (List<Map<String, Object>>) acct4821.get("discrepancies");
        assertEquals(1, discs.size());
        assertEquals("7500.00", discs.get(0).get("amount"));
    }
}
