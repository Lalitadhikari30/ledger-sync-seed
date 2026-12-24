package in.simplifymoney.ledgersync;

import in.simplifymoney.ledgersync.json.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ReportCommandTest {

    private static final Path DEFAULT_DB = Path.of("data", "ledger.mv.db");
    private static boolean createdTempDb = false;

    @BeforeAll
    static void ensureDbExists() throws Exception {
        if (!Files.exists(DEFAULT_DB)) {
            App.main(new String[]{"ingest", "fixtures/corpus-a.jsonl"});
            createdTempDb = true;
        }
    }

    @AfterAll
    static void cleanupTempDb() throws Exception {
        if (createdTempDb) {
            Files.deleteIfExists(DEFAULT_DB);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void reportWithoutTotalsFlagDoesNotLoadDefaultTotalsFile(@TempDir Path outDir) throws Exception {
        assertTrue(Files.exists(Path.of("fixtures", "corpus-a-totals.json")),
                "Precondition: fixtures/corpus-a-totals.json exists in working directory");

        App.main(new String[]{"report", outDir.toString()});

        Path reconciliationPath = outDir.resolve("reconciliation.json");
        assertTrue(Files.exists(reconciliationPath));

        Map<String, Object> doc = Json.parseObject(Files.readString(reconciliationPath));
        Map<String, Object> accounts = (Map<String, Object>) doc.get("accounts");
        assertNotNull(accounts);
        assertFalse(accounts.isEmpty());

        for (Map.Entry<String, Object> entry : accounts.entrySet()) {
            Map<String, Object> acctReport = (Map<String, Object>) entry.getValue();
            assertFalse(acctReport.containsKey("bank_closing_balance"),
                    "Account " + entry.getKey()
                            + " should not include bank_closing_balance when --totals was not passed");
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void reportWithTotalsFlagLoadsSpecifiedTotalsFile(@TempDir Path outDir) throws Exception {
        App.main(new String[]{"report", outDir.toString(), "--totals", "fixtures/corpus-a-totals.json"});

        Map<String, Object> doc = Json.parseObject(Files.readString(outDir.resolve("reconciliation.json")));
        Map<String, Object> accounts = (Map<String, Object>) doc.get("accounts");
        assertNotNull(accounts);

        Map<String, Object> acct4821 = (Map<String, Object>) accounts.get("4821");
        assertNotNull(acct4821);
        assertEquals("48211.40", acct4821.get("opening_balance"));
        assertEquals("41126.34", acct4821.get("bank_closing_balance"));

        Map<String, Object> acct9075 = (Map<String, Object>) accounts.get("9075");
        assertNotNull(acct9075);
        assertEquals("31904.75", acct9075.get("opening_balance"));
        assertEquals("51210.63", acct9075.get("bank_closing_balance"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void reportWithCustomTotalsFileUsesCustomValues(@TempDir Path tempDir) throws Exception {
        Path customTotals = tempDir.resolve("custom-totals.json");
        Files.writeString(customTotals, """
                {
                  "accounts": {
                    "4821": {
                      "opening_balance": "50000.00",
                      "closing_balance": "42000.00"
                    }
                  }
                }
                """);
        Path outDir = tempDir.resolve("out");

        App.main(new String[]{"report", outDir.toString(), "--totals", customTotals.toString()});

        Map<String, Object> doc = Json.parseObject(Files.readString(outDir.resolve("reconciliation.json")));
        Map<String, Object> accounts = (Map<String, Object>) doc.get("accounts");
        Map<String, Object> acct4821 = (Map<String, Object>) accounts.get("4821");
        assertEquals("50000.00", acct4821.get("opening_balance"));
        assertEquals("42000.00", acct4821.get("bank_closing_balance"));

        Map<String, Object> acct9075 = (Map<String, Object>) accounts.get("9075");
        assertFalse(acct9075.containsKey("bank_closing_balance"),
                "Account not present in custom totals file should not have bank_closing_balance");
    }
}
