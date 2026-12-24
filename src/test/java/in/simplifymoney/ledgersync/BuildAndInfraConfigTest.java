package in.simplifymoney.ledgersync;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class BuildAndInfraConfigTest {

    @Test
    void gradlewIsExecutableInGitIndex() throws Exception {
        ProcessBuilder pb = new ProcessBuilder("git", "ls-files", "--stage", "gradlew");
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        assertEquals(0, p.waitFor(), "git ls-files failed: " + output);
        assertTrue(output.startsWith("100755 "),
                "gradlew must be executable (mode 100755) in git index, got: " + output);
    }

    @Test
    void dockerComposeDefinesAppAndDynamoDb() throws Exception {
        String compose = Files.readString(Path.of("docker-compose.yml"));
        assertTrue(compose.contains("dynamodb-local:"), "docker-compose.yml must define dynamodb-local service");
        assertTrue(compose.contains("\n  app:") || compose.contains("\r\n  app:"),
                "docker-compose.yml must define an app service");
        assertTrue(compose.contains("DYNAMO_ENDPOINT"),
                "docker-compose.yml app service must set DYNAMO_ENDPOINT");
        assertTrue(Files.exists(Path.of("Dockerfile")),
                "Dockerfile must exist for docker-compose app service");
    }

    @Test
    void ciWorkflowRunsAllTestsIncludingDynamoDb() throws Exception {
        String ci = Files.readString(Path.of(".github", "workflows", "ci.yml"));
        assertTrue(ci.contains("./gradlew test"),
                "CI workflow must run ./gradlew test, not just ./verify.sh");
        assertTrue(ci.contains("dynamodb-local"),
                "CI workflow must start dynamodb-local so integration tests execute");
        assertTrue(ci.contains("DYNAMO_ENDPOINT"),
                "CI workflow must set DYNAMO_ENDPOINT for integration tests");
    }
}
