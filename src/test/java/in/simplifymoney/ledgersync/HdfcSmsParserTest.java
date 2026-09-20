package in.simplifymoney.ledgersync;

import in.simplifymoney.ledgersync.model.Direction;
import in.simplifymoney.ledgersync.model.RawMessage;
import in.simplifymoney.ledgersync.parse.Dates;
import in.simplifymoney.ledgersync.parse.HdfcSmsParser;
import in.simplifymoney.ledgersync.parse.ParseResult;
import in.simplifymoney.ledgersync.parse.ParsedTxn;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class HdfcSmsParserTest {

    private final HdfcSmsParser parser = new HdfcSmsParser();

    private RawMessage makeMsg(String id, String sender, String body) {
        return new RawMessage(id, "sms", sender, OffsetDateTime.now(Dates.IST), "dev-1", body);
    }

    @Test
    void parsesV1OneLinerDebitWithWholeRupees() {
        String body = "Rs.5 debited from a/c **4821 on 04-07-26 at 07:19 to UPI/WATER CAN. Avl Bal: Rs.92,213.10. Not you? Call 18002586161";
        RawMessage msg = makeMsg("hdfc-1", "AD-HDFCBK-S", body);
        ParseResult res = parser.parseResult(msg);

        assertInstanceOf(ParseResult.Parsed.class, res);
        ParsedTxn txn = ((ParseResult.Parsed) res).txn();
        assertEquals("4821", txn.accountLast4());
        assertEquals(Direction.DEBIT, txn.direction());
        assertEquals(new BigDecimal("5.00"), txn.amount());
        assertEquals("UPI/WATER CAN", txn.merchant());
        assertEquals(new BigDecimal("92213.10"), txn.statedBalance());
        assertEquals(ParsedTxn.BalanceKind.BALANCE, txn.balanceKind());
        assertFalse(txn.isCard());
        assertEquals(OffsetDateTime.parse("2026-07-04T07:19:00+05:30"), txn.occurredAt());
    }

    @Test
    void parsesV1OneLinerCredit() {
        String body = "Rs.45,000.00 credited to a/c **4821 on 01-07-26 at 09:02 by SALARY CREDIT. Avl Bal: Rs.93,211.40";
        RawMessage msg = makeMsg("hdfc-2", "AD-HDFCBK-S", body);
        ParseResult res = parser.parseResult(msg);

        assertInstanceOf(ParseResult.Parsed.class, res);
        ParsedTxn txn = ((ParseResult.Parsed) res).txn();
        assertEquals("4821", txn.accountLast4());
        assertEquals(Direction.CREDIT, txn.direction());
        assertEquals(new BigDecimal("45000.00"), txn.amount());
        assertEquals("SALARY CREDIT", txn.merchant());
        assertEquals(new BigDecimal("93211.40"), txn.statedBalance());
    }

    @Test
    void parsesV2MultiLineSent() {
        String body = """
                Sent INR 5,000
                To: IMPS/P2A/PARAG KAPOOR
                On: 01 Aug 26 14:21
                A/c: XX4821
                Available Balance: INR 53768.76
                -HDFC Bank""";
        RawMessage msg = makeMsg("hdfc-3", "AD-HDFCBK-S", body);
        ParseResult res = parser.parseResult(msg);

        assertInstanceOf(ParseResult.Parsed.class, res);
        ParsedTxn txn = ((ParseResult.Parsed) res).txn();
        assertEquals("4821", txn.accountLast4());
        assertEquals(Direction.DEBIT, txn.direction());
        assertEquals(new BigDecimal("5000.00"), txn.amount());
        assertEquals("IMPS/P2A/PARAG KAPOOR", txn.merchant());
        assertEquals(new BigDecimal("53768.76"), txn.statedBalance());
        assertEquals(OffsetDateTime.parse("2026-08-01T14:21:00+05:30"), txn.occurredAt());
    }

    @Test
    void parsesV2MultiLineReceived() {
        String body = """
                Received INR1,899.67
                From: SALARY CREDIT
                On: 01 Jul 26 10:00
                A/c: XX4821
                Available Balance: INR 95000.00
                -HDFC Bank""";
        RawMessage msg = makeMsg("hdfc-4", "AD-HDFCBK-S", body);
        ParseResult res = parser.parseResult(msg);

        assertInstanceOf(ParseResult.Parsed.class, res);
        ParsedTxn txn = ((ParseResult.Parsed) res).txn();
        assertEquals("4821", txn.accountLast4());
        assertEquals(Direction.CREDIT, txn.direction());
        assertEquals(new BigDecimal("1899.67"), txn.amount());
    }

    @Test
    void parsesCardSpendWithAvlLimit() {
        String body = "Rs 1,249.99 spent on HDFC Bank Card x3310 at BLINKIT on 03-07-26 11:51. Avl Limit: Rs.196,250.03.";
        RawMessage msg = makeMsg("hdfc-5", "AD-HDFCBK-S", body);
        ParseResult res = parser.parseResult(msg);

        assertInstanceOf(ParseResult.Parsed.class, res);
        ParsedTxn txn = ((ParseResult.Parsed) res).txn();
        assertEquals("3310", txn.accountLast4());
        assertEquals(Direction.DEBIT, txn.direction());
        assertEquals(new BigDecimal("1249.99"), txn.amount());
        assertEquals("BLINKIT", txn.merchant());
        assertTrue(txn.isCard());
        assertEquals(ParsedTxn.BalanceKind.LIMIT, txn.balanceKind());
        assertEquals(new BigDecimal("196250.03"), txn.statedBalance());
        assertEquals(OffsetDateTime.parse("2026-07-03T11:51:00+05:30"), txn.occurredAt());
    }

    @Test
    void rejectsNonTransactionsWithCorrectReasons() {
        RawMessage otp = makeMsg("o1", "AD-HDFCBK-S",
                "268880 is your OTP for txn of Rs.5160.00 on HDFC Bank Card ending 3310.");
        ParseResult rOtp = parser.parseResult(otp);
        assertInstanceOf(ParseResult.Skipped.class, rOtp);
        assertEquals("OTP", ((ParseResult.Skipped) rOtp).reason());

        RawMessage bal = makeMsg("b1", "AD-HDFCBK-S",
                "Avl Bal in a/c **9075 is Rs.50,862.08 as on 11-07-26. Download HDFC app.");
        ParseResult rBal = parser.parseResult(bal);
        assertInstanceOf(ParseResult.Skipped.class, rBal);
        assertEquals("BALANCE_ENQUIRY", ((ParseResult.Skipped) rBal).reason());

        RawMessage emandate = makeMsg("m1", "AD-HDFCBK-S",
                "E-mandate! Rs.649.00 will be deducted from your HDFC Bank A/c XX4821 on 22-07-26.");
        ParseResult rMan = parser.parseResult(emandate);
        assertInstanceOf(ParseResult.Skipped.class, rMan);
        assertEquals("FUTURE_MANDATE", ((ParseResult.Skipped) rMan).reason());
    }

    @Test
    void rejectsHostileSenders() {
        RawMessage delhvy = makeMsg("d1", "BP-DELHVY",
                "Your package has been delivered.");
        ParseResult res = parser.parseResult(delhvy);
        assertInstanceOf(ParseResult.Skipped.class, res);
        assertEquals("UNKNOWN_SENDER", ((ParseResult.Skipped) res).reason());
    }

    @Test
    void fuzzGarbageNeverThrows() {
        Random r = new Random(42);
        for (int i = 0; i < 50; i++) {
            byte[] bytes = new byte[100];
            r.nextBytes(bytes);
            String garbage = new String(bytes);
            RawMessage msg = makeMsg("fuzz-" + i, "AD-HDFCBK-S", garbage);
            assertDoesNotThrow(() -> {
                ParseResult res = parser.parseResult(msg);
                assertInstanceOf(ParseResult.Skipped.class, res);
            });
        }
    }
}
