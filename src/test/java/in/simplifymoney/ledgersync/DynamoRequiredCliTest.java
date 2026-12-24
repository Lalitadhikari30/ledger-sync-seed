package in.simplifymoney.ledgersync;

import in.simplifymoney.ledgersync.store.SqlLedgerStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class DynamoRequiredCliTest {

    @TempDir
    Path tempDir;

    private Path dbPath;

    @BeforeEach
    void setUp() {
        dbPath = tempDir.resolve("test_ledger");
        try (SqlLedgerStore sqlStore = new SqlLedgerStore(dbPath)) {
            sqlStore.migrate(Path.of("db", "migration"));
        }
    }

    private record CliResult(int exitCode, String output) {}

    private CliResult runCli(String dynamoEndpoint, String... args) throws IOException, InterruptedException {
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = System.getProperty("java.class.path");

        ProcessBuilder pb = new ProcessBuilder();
        pb.command().addAll(List.of(javaBin, "-cp", classpath, App.class.getName()));
        pb.command().addAll(List.of(args));
        pb.redirectErrorStream(true);

        if (dynamoEndpoint == null) {
            pb.environment().remove("DYNAMO_ENDPOINT");
        } else {
            pb.environment().put("DYNAMO_ENDPOINT", dynamoEndpoint);
        }

        Process proc = pb.start();
        byte[] bytes = proc.getInputStream().readAllBytes();
        assertTrue(proc.waitFor(30, TimeUnit.SECONDS), "CLI process timed out");
        return new CliResult(proc.exitValue(), new String(bytes, StandardCharsets.UTF_8));
    }

    @Test
    void backfillFailsWhenDynamoEndpointUnset() throws Exception {
        CliResult res = runCli(null, "backfill", "--db", dbPath.toString());
        assertNotEquals(0, res.exitCode(), "backfill must fail when DYNAMO_ENDPOINT is unset. Output:\n" + res.output());
        assertFalse(res.output().toLowerCase().contains("memory model"),
                "backfill must not fall back to in-memory store. Output:\n" + res.output());
    }

    @Test
    void checkConsistencyFailsWhenDynamoEndpointUnset() throws Exception {
        CliResult res = runCli(null, "check-consistency", "--db", dbPath.toString());
        assertNotEquals(0, res.exitCode(), "check-consistency must fail when DYNAMO_ENDPOINT is unset. Output:\n" + res.output());
        assertFalse(res.output().toLowerCase().contains("memory model"),
                "check-consistency must not fall back to in-memory store. Output:\n" + res.output());
    }

    @Test
    void backfillFailsWhenDynamoEndpointInvalidNoMemoryFallback() throws Exception {
        CliResult res = runCli("http://[::invalid", "backfill", "--db", dbPath.toString());
        assertNotEquals(0, res.exitCode(), "backfill must fail on invalid DYNAMO_ENDPOINT. Output:\n" + res.output());
        assertFalse(res.output().toLowerCase().contains("memory model"),
                "backfill must not swallow provider errors and fall back to memory model. Output:\n" + res.output());
    }

    @Test
    void checkConsistencyFailsWhenDynamoEndpointInvalidNoMemoryFallback() throws Exception {
        CliResult res = runCli("http://[::invalid", "check-consistency", "--db", dbPath.toString());
        assertNotEquals(0, res.exitCode(), "check-consistency must fail on invalid DYNAMO_ENDPOINT. Output:\n" + res.output());
        assertFalse(res.output().toLowerCase().contains("memory model"),
                "check-consistency must not swallow provider errors and fall back to memory model. Output:\n" + res.output());
    }

    @Test
    void backfillFailsWhenDynamoEndpointUnreachable() throws Exception {
        CliResult res = runCli("http://127.0.0.1:1", "backfill", "--db", dbPath.toString());
        assertNotEquals(0, res.exitCode(), "backfill must fail when DynamoDB is unreachable. Output:\n" + res.output());
        assertFalse(res.output().toLowerCase().contains("memory model"),
                "backfill must not fall back to memory model when DynamoDB is unreachable. Output:\n" + res.output());
    }

    @Test
    void checkConsistencyFailsWhenDynamoEndpointUnreachable() throws Exception {
        CliResult res = runCli("http://127.0.0.1:1", "check-consistency", "--db", dbPath.toString());
        assertNotEquals(0, res.exitCode(), "check-consistency must fail when DynamoDB is unreachable. Output:\n" + res.output());
        assertFalse(res.output().toLowerCase().contains("memory model"),
                "check-consistency must not fall back to memory model when DynamoDB is unreachable. Output:\n" + res.output());
    }

    @Test
    void benchFailsWhenRequireDynamoAndEndpointUnset() throws Exception {
        CliResult res = runCli(null, "bench", "--n", "10", "--require-dynamo");
        assertNotEquals(0, res.exitCode(), "bench --require-dynamo must fail when DYNAMO_ENDPOINT is unset. Output:\n" + res.output());
        assertFalse(res.output().toLowerCase().contains("memory model"),
                "bench --require-dynamo must not fall back to memory model. Output:\n" + res.output());
    }

    @Test
    void benchFailsWhenDynamoEndpointUnreachable() throws Exception {
        CliResult res = runCli("http://127.0.0.1:1", "bench", "--n", "10");
        assertNotEquals(0, res.exitCode(), "bench must fail when DYNAMO_ENDPOINT is set but unreachable. Output:\n" + res.output());
        assertFalse(res.output().toLowerCase().contains("memory model"),
                "bench must not fall back to memory model when DYNAMO_ENDPOINT is unreachable. Output:\n" + res.output());
    }
}
