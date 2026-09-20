package in.simplifymoney.ledgersync;

import in.simplifymoney.ledgersync.model.Direction;
import in.simplifymoney.ledgersync.model.RawMessage;
import in.simplifymoney.ledgersync.parse.Dates;
import in.simplifymoney.ledgersync.parse.IciciSmsParser;
import in.simplifymoney.ledgersync.parse.ParseResult;
import in.simplifymoney.ledgersync.parse.ParsedTxn;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class IciciSmsParserTest {

    private final IciciSmsParser parser = new IciciSmsParser();

    private RawMessage makeMsg(String id, String sender, String body) {
        return new RawMessage(id, "sms", sender, OffsetDateTime.now(Dates.IST), "dev-1", body);
    }

    @Test
    void parsesV1DebitWithStatedBalance() {
        String body = "Dear Customer, Acct XX9075 is debited with INR 2,750 on 07/07/2026 16:48. Info: APOLLO PHARMACY. Avl Bal Rs.54,797.58 -ICICI Bank";
        RawMessage msg = makeMsg("icici-1", "VM-ICICIB-T", body);
        ParseResult res = parser.parseResult(msg);

        assertInstanceOf(ParseResult.Parsed.class, res);
        ParsedTxn txn = ((ParseResult.Parsed) res).txn();
        assertEquals("9075", txn.accountLast4());
        assertEquals(Direction.DEBIT, txn.direction());
        assertEquals(new BigDecimal("2750.00"), txn.amount());
        assertEquals("APOLLO PHARMACY", txn.merchant());
        assertEquals(new BigDecimal("54797.58"), txn.statedBalance());
        assertEquals(ParsedTxn.BalanceKind.BALANCE, txn.balanceKind());
        assertEquals(OffsetDateTime.parse("2026-07-07T16:48:00+05:30"), txn.occurredAt());
    }

    @Test
    void parsesV2DrSingleRupeeAmount() {
        String body = "ICICI Bank Acct XX9075 Dr INR 5 on 23-Jul-2026 18:41; UPI/BARBER ref no 154245459403. BalAvl Rs 52,841.30";
        RawMessage msg = makeMsg("icici-2", "VM-ICICIB-T", body);
        ParseResult res = parser.parseResult(msg);

        assertInstanceOf(ParseResult.Parsed.class, res);
        ParsedTxn txn = ((ParseResult.Parsed) res).txn();
        assertEquals("9075", txn.accountLast4());
        assertEquals(Direction.DEBIT, txn.direction());
        assertEquals(new BigDecimal("5.00"), txn.amount());
        assertEquals("UPI/BARBER", txn.merchant());
        assertEquals(new BigDecimal("52841.30"), txn.statedBalance());
        assertEquals(OffsetDateTime.parse("2026-07-23T18:41:00+05:30"), txn.occurredAt());
    }

    @Test
    void parsesV2CreditRefund() {
        String body = "ICICI Bank Acct XX9075 Cr INR 4,200 on 27-Jul-2026 13:05; MYNTRA REFUND ref no 5109283741. BalAvl Rs 56,991.30";
        RawMessage msg = makeMsg("icici-3", "VM-ICICIB-T", body);
        ParseResult res = parser.parseResult(msg);

        assertInstanceOf(ParseResult.Parsed.class, res);
        ParsedTxn txn = ((ParseResult.Parsed) res).txn();
        assertEquals("9075", txn.accountLast4());
        assertEquals(Direction.CREDIT, txn.direction());
        assertEquals(new BigDecimal("4200.00"), txn.amount());
        assertEquals("MYNTRA REFUND", txn.merchant());
    }

    @Test
    void rejectsPromoMessagesWithPromoReason() {
        String body = "Get a pre-approved Personal Loan of upto Rs.5,00,000 at 10.5% interest rate. Click to know more.";
        RawMessage msg = makeMsg("icici-p", "VM-ICICIB-T", body);
        ParseResult res = parser.parseResult(msg);

        assertInstanceOf(ParseResult.Skipped.class, res);
        assertEquals("PROMO", ((ParseResult.Skipped) res).reason());
    }

    @Test
    void rejectsHostileSenders() {
        String body = "Dear Customer, Acct XX9075 is debited with INR 2,750 on 07/07/2026 16:48. Info: APOLLO PHARMACY. Avl Bal Rs.54,797.58";
        RawMessage phish = makeMsg("p-1", "VK-ICICIB", body);
        ParseResult res = parser.parseResult(phish);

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
            RawMessage msg = makeMsg("fuzz-" + i, "VM-ICICIB-T", garbage);
            assertDoesNotThrow(() -> {
                ParseResult res = parser.parseResult(msg);
                assertInstanceOf(ParseResult.Skipped.class, res);
            });
        }
    }
}
