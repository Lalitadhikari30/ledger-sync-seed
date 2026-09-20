package in.simplifymoney.ledgersync;

import in.simplifymoney.ledgersync.model.Direction;
import in.simplifymoney.ledgersync.model.RawMessage;
import in.simplifymoney.ledgersync.parse.Dates;
import in.simplifymoney.ledgersync.parse.EmailParser;
import in.simplifymoney.ledgersync.parse.ParseResult;
import in.simplifymoney.ledgersync.parse.ParsedTxn;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class EmailParserTest {

    private final EmailParser parser = new EmailParser();

    private RawMessage makeMsg(String id, String sender, String body) {
        return new RawMessage(id, "email", sender, OffsetDateTime.now(Dates.IST), "dev-1", body);
    }

    @Test
    void parsesHdfcDebitEmail() {
        String body = """
                Date: Fri, 24 Jul 2026 13:31:00 +0530
                Subject: Transaction alert on your account

                Dear Customer,

                Your account ending 4821 has been debited with INR 2499.50.
                Merchant / Remarks: IRCTC
                Transaction reference: 6025047729

                This is a system generated email.
                """;
        RawMessage msg = makeMsg("email-1", "alerts@hdfcbank.net", body);
        ParseResult res = parser.parseResult(msg);

        assertInstanceOf(ParseResult.Parsed.class, res);
        ParsedTxn txn = ((ParseResult.Parsed) res).txn();
        assertEquals("4821", txn.accountLast4());
        assertEquals(Direction.DEBIT, txn.direction());
        assertEquals(new BigDecimal("2499.50"), txn.amount());
        assertEquals("IRCTC", txn.merchant());
        assertEquals(OffsetDateTime.parse("2026-07-24T13:31:00+05:30"), txn.occurredAt());
        assertNull(txn.statedBalance());
        assertFalse(txn.isCard());
        assertEquals("email", txn.channel());
    }

    @Test
    void parsesEmailWithTrailingSentenceStopOnWholeRupees() {
        String body = """
                Date: Sat, 01 Aug 2026 09:02:00 +0530
                Subject: Transaction alert on your account

                Dear Customer,

                Your account ending 4821 has been credited with INR 45000.00.
                Merchant / Remarks: SALARY CREDIT
                Transaction reference: 8274907129

                This is a system generated email.
                """;
        RawMessage msg = makeMsg("email-2", "alerts@hdfcbank.net", body);
        ParseResult res = parser.parseResult(msg);

        assertInstanceOf(ParseResult.Parsed.class, res);
        ParsedTxn txn = ((ParseResult.Parsed) res).txn();
        assertEquals("4821", txn.accountLast4());
        assertEquals(Direction.CREDIT, txn.direction());
        assertEquals(new BigDecimal("45000.00"), txn.amount());
        assertEquals("SALARY CREDIT", txn.merchant());
    }

    @Test
    void parsesEmailWithZeroOffsetAndConvertsToIst() {
        // 18 Jul 2026 18:50:00 +0000 is 19 Jul 2026 00:20:00 +0530
        String body = """
                Date: Sat, 18 Jul 2026 18:50:00 +0000
                Subject: Transaction alert on your account

                Dear Customer,

                Your account ending 4821 has been debited with INR 412.67.
                Merchant / Remarks: UBER INDIA
                Transaction reference: 5820491823

                This is a system generated email.
                """;
        RawMessage msg = makeMsg("email-3", "alerts@hdfcbank.net", body);
        ParseResult res = parser.parseResult(msg);

        assertInstanceOf(ParseResult.Parsed.class, res);
        ParsedTxn txn = ((ParseResult.Parsed) res).txn();
        assertEquals(OffsetDateTime.parse("2026-07-19T00:20:00+05:30"), txn.occurredAt());
        assertEquals(new BigDecimal("412.67"), txn.amount());
        assertEquals("UBER INDIA", txn.merchant());
    }

    @Test
    void parsesIciciEmail() {
        String body = """
                Date: Wed, 29 Jul 2026 09:13:00 +0530
                Subject: Transaction alert on your account

                Dear Customer,

                Your account ending 9075 has been debited with Rs.2,499.50.
                Merchant / Remarks: UBER INDIA
                Transaction reference: 2218927230

                This is a system generated email.
                """;
        RawMessage msg = makeMsg("email-4", "alerts@icicibank.com", body);
        ParseResult res = parser.parseResult(msg);

        assertInstanceOf(ParseResult.Parsed.class, res);
        ParsedTxn txn = ((ParseResult.Parsed) res).txn();
        assertEquals("9075", txn.accountLast4());
        assertEquals(new BigDecimal("2499.50"), txn.amount());
    }

    @Test
    void rejectsLookalikeSenders() {
        String body = """
                Date: Fri, 24 Jul 2026 13:31:00 +0530
                Your account ending 4821 has been debited with INR 2499.50.
                Merchant / Remarks: IRCTC
                """;
        RawMessage evil1 = makeMsg("e-1", "alerts@hdfcbank.net.evil.com", body);
        RawMessage evil2 = makeMsg("e-2", "phish@icicibank.com", body);

        assertInstanceOf(ParseResult.Skipped.class, parser.parseResult(evil1));
        assertInstanceOf(ParseResult.Skipped.class, parser.parseResult(evil2));
    }

    @Test
    void fuzzGarbageNeverThrows() {
        Random r = new Random(42);
        for (int i = 0; i < 50; i++) {
            byte[] bytes = new byte[100];
            r.nextBytes(bytes);
            String garbage = new String(bytes);
            RawMessage msg = makeMsg("fuzz-" + i, "alerts@hdfcbank.net", garbage);
            assertDoesNotThrow(() -> {
                ParseResult res = parser.parseResult(msg);
                assertInstanceOf(ParseResult.Skipped.class, res);
            });
        }
    }
}
