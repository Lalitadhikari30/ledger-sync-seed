package in.simplifymoney.ledgersync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import in.simplifymoney.ledgersync.model.RawMessage;
import in.simplifymoney.ledgersync.parse.ParsedTxn;
import in.simplifymoney.ledgersync.parse.Parsers;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Reproduces INC-2026-09-11: the Rs.5 water can message was parsed as
 * Rs.92,213.10 (the available balance) because Amounts.first() requires
 * a two-digit decimal and skips whole-rupee amounts.
 *
 * This test must FAIL before the fix and PASS after.
 */
class IncidentReproductionTest {

    private static final Parsers PARSERS = new Parsers();

    private static RawMessage sms(String id, String sender, String body) {
        return new RawMessage(id, "sms", sender,
                OffsetDateTime.parse("2026-09-10T22:14:51+05:30"), "dev-test", body);
    }

    @Test
    @DisplayName("INC-2026-09-11: Rs.5 water can must parse as 5.00, not 92213.10")
    void waterCanAmountIsFiveNotBalance() {
        RawMessage m = sms("m-00004-9c11ae", "AD-HDFCBK-S",
                "Rs.5 debited from a/c **4821 on 04-07-26 at 07:19 to UPI/WATER CAN. "
                        + "Avl Bal: Rs.92,213.10. Not you? Call 18002586161");
        Optional<ParsedTxn> result = PARSERS.parse(m);
        assertTrue(result.isPresent(), "message should parse as a transaction");
        assertEquals(new BigDecimal("5.00"), result.get().amount(),
                "amount should be 5.00, not the balance 92213.10");
    }

    @Test
    @DisplayName("Rs 20 whole-rupee debit must parse as 20.00")
    void wholeRupeeRsSpace() {
        RawMessage m = sms("m-test-rs20", "AD-HDFCBK-S",
                "Rs 20 debited from a/c **4821 on 05-07-26 at 10:00 to UPI/MILK. "
                        + "Avl Bal: Rs.92,000.10. Not you? Call 18002586161");
        Optional<ParsedTxn> result = PARSERS.parse(m);
        assertTrue(result.isPresent());
        assertEquals(new BigDecimal("20.00"), result.get().amount());
    }

    @Test
    @DisplayName("INR 18,000 credit must parse as 18000.00")
    void inrWithCommaAndNoDecimals() {
        RawMessage m = sms("m-test-inr18k", "VM-ICICIB-T",
                "Dear Customer, Acct XX9075 is credited with INR 18,000 on "
                        + "01/07/2026 21:14. Info: NEFT INWARD SELF. Avl Bal Rs.49,882.25 -ICICI Bank");
        Optional<ParsedTxn> result = PARSERS.parse(m);
        assertTrue(result.isPresent());
        assertEquals(new BigDecimal("18000.00"), result.get().amount(),
                "amount should be 18000.00, not the balance 49882.25");
    }

    @Test
    @DisplayName("INR15 (no space) must parse as 15.00")
    void inrNoSpace() {
        RawMessage m = sms("m-test-inr15", "AD-HDFCBK-S",
                "Sent INR15\nTo: UPI/PARKING\nOn: 10 Jul 26 08:30\nA/c: XX4821\n"
                        + "Available Balance: INR 91,500.00\n-HDFC Bank");
        Optional<ParsedTxn> result = PARSERS.parse(m);
        assertTrue(result.isPresent());
        assertEquals(new BigDecimal("15.00"), result.get().amount());
    }

    @Test
    @DisplayName("Sent INR 5,000 V2 format must parse as 5000.00")
    void v2SentInr5000() {
        RawMessage m = sms("m-test-sent5k", "AD-HDFCBK-S",
                "Sent INR 5,000\nTo: IMPS/P2A/PARAG KAPOOR\nOn: 01 Aug 26 14:21\n"
                        + "A/c: XX4821\nAvailable Balance: INR 53768.76\n-HDFC Bank");
        Optional<ParsedTxn> result = PARSERS.parse(m);
        assertTrue(result.isPresent());
        assertEquals(new BigDecimal("5000.00"), result.get().amount(),
                "amount should be 5000.00, not the balance 53768.76");
    }
}
