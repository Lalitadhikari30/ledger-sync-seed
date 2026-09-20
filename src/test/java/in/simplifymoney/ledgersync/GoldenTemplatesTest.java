package in.simplifymoney.ledgersync;

import in.simplifymoney.ledgersync.model.RawMessage;
import in.simplifymoney.ledgersync.parse.ParseResult;
import in.simplifymoney.ledgersync.parse.Parsers;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.FileReader;
import java.io.IOException;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class GoldenTemplatesTest {

    private final Parsers parsers = new Parsers();

    @Test
    void goldenCorpusAnalysisMatchesReferenceOracle() throws IOException {
        int total = 0;
        int parsed = 0;
        int skipped = 0;
        Map<String, Integer> skipReasons = new HashMap<>();

        try (BufferedReader br = new BufferedReader(new FileReader("fixtures/corpus-a.jsonl"))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.trim().isEmpty()) continue;
                total++;
                // Simple JSON field extractor
                Map<String, Object> o = in.simplifymoney.ledgersync.json.Json.parseObject(line);
                RawMessage msg = new RawMessage(
                        (String) o.get("message_id"),
                        (String) o.get("channel"),
                        (String) o.get("sender"),
                        OffsetDateTime.parse((String) o.get("received_at")),
                        (String) o.get("device_id"),
                        (String) o.get("body"));
                ParseResult res = parsers.parseResult(msg);

                if (res instanceof ParseResult.Parsed) {
                    parsed++;
                } else if (res instanceof ParseResult.Skipped s) {
                    skipped++;
                    skipReasons.merge(s.reason(), 1, Integer::sum);
                }
            }
        }

        assertEquals(522, total);
        assertEquals(479, parsed, "Exactly 479 messages should parse");
        assertEquals(43, skipped, "Exactly 43 messages should be skipped");

        assertEquals(22, skipReasons.getOrDefault("UNKNOWN_SENDER", 0));
        assertEquals(8, skipReasons.getOrDefault("OTP", 0));
        assertEquals(7, skipReasons.getOrDefault("BALANCE_ENQUIRY", 0));
        assertEquals(4, skipReasons.getOrDefault("PROMO", 0));
        assertEquals(2, skipReasons.getOrDefault("FUTURE_MANDATE", 0));
        assertEquals(0, skipReasons.getOrDefault("NO_TEMPLATE", 0));
    }
}
