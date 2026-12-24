package in.simplifymoney.ledgersync;

import in.simplifymoney.ledgersync.model.RawMessage;
import in.simplifymoney.ledgersync.parse.EmailParser;
import in.simplifymoney.ledgersync.parse.HdfcSmsParser;
import in.simplifymoney.ledgersync.parse.IciciSmsParser;
import in.simplifymoney.ledgersync.parse.ParseResult;
import in.simplifymoney.ledgersync.parse.Parsers;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.OffsetDateTime;

import static org.junit.jupiter.api.Assertions.*;

class FailedTxnSkipTest {

    private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-07-10T10:00:00+05:30");

    private static RawMessage sms(String sender, String body) {
        return new RawMessage("m-test", "sms", sender, NOW, "dev-1", body);
    }

    private static RawMessage email(String sender, String body) {
        return new RawMessage("m-test", "email", sender, NOW, "dev-1", body);
    }

    @Test
    void hdfcSmsSkipsFailedV1Debit() {
        HdfcSmsParser parser = new HdfcSmsParser();
        RawMessage m = sms(HdfcSmsParser.SENDER,
                "Rs.500.00 debited from a/c **1111 on 04-07-26 at 07:19 to UPI/STORE. Transaction failed. Avl Bal: Rs.10,000.00.");
        ParseResult r = parser.parseResult(m);
        assertInstanceOf(ParseResult.Skipped.class, r, "Failed HDFC V1 SMS must be skipped");
    }

    @Test
    void hdfcSmsSkipsFailedV2Debit() {
        HdfcSmsParser parser = new HdfcSmsParser();
        RawMessage m = sms(HdfcSmsParser.SENDER,
                "Sent INR 5,000\nTo: IMPS/P2A/JOHN\nOn: 01 Aug 26 14:21\nA/c: XX1111\nStatus: Failed\n-HDFC Bank");
        ParseResult r = parser.parseResult(m);
        assertInstanceOf(ParseResult.Skipped.class, r, "Failed HDFC V2 SMS must be skipped");
    }

    @Test
    void hdfcSmsSkipsDeclinedCardTransaction() {
        HdfcSmsParser parser = new HdfcSmsParser();
        RawMessage m = sms(HdfcSmsParser.SENDER,
                "Rs 1,249.99 spent on HDFC Bank Card x5555 at BLINKIT on 03-07-26 11:51. Transaction DECLINED due to insufficient limit.");
        ParseResult r = parser.parseResult(m);
        assertInstanceOf(ParseResult.Skipped.class, r, "Declined HDFC Card SMS must be skipped");
    }

    @Test
    void iciciSmsSkipsDeclinedV1Transaction() {
        IciciSmsParser parser = new IciciSmsParser();
        RawMessage m = sms(IciciSmsParser.SENDER,
                "Dear Customer, Acct XX2222 is debited with INR 2,750 on 07/07/2026 16:48. Info: APOLLO PHARMACY. Transaction declined. -ICICI Bank");
        ParseResult r = parser.parseResult(m);
        assertInstanceOf(ParseResult.Skipped.class, r, "Declined ICICI V1 SMS must be skipped");
    }

    @Test
    void iciciSmsSkipsFailedV2Transaction() {
        IciciSmsParser parser = new IciciSmsParser();
        RawMessage m = sms(IciciSmsParser.SENDER,
                "ICICI Bank Acct XX2222 Dr INR 500 on 23-Jul-2026 18:41; UPI/SHOP ref no 154245459403. Status: FAILED");
        ParseResult r = parser.parseResult(m);
        assertInstanceOf(ParseResult.Skipped.class, r, "Failed ICICI V2 SMS must be skipped");
    }

    @Test
    void emailParserSkipsFailedAndDeclinedAlerts() {
        EmailParser parser = new EmailParser();
        RawMessage declined = email("alerts@hdfcbank.net",
                "Date: Wed, 01 Jul 2026 09:02:00 +0530\n"
                        + "Subject: Transaction alert on your account\n\n"
                        + "Dear Customer,\n\n"
                        + "Your account ending 1111 has been debited with INR 2499.50.\n"
                        + "Merchant / Remarks: IRCTC\n"
                        + "Status: Declined\n"
                        + "Transaction reference: 6025047729");
        assertInstanceOf(ParseResult.Skipped.class, parser.parseResult(declined),
                "Declined email alert must be skipped");

        RawMessage unsuccessful = email("alerts@icicibank.com",
                "Date: Wed, 01 Jul 2026 09:02:00 +0530\n"
                        + "Subject: Transaction alert\n\n"
                        + "Dear Customer,\n\n"
                        + "Your account ending 2222 has been debited with INR 100.00.\n"
                        + "Merchant / Remarks: CAFE\n"
                        + "This payment was unsuccessful and could not be completed.");
        assertInstanceOf(ParseResult.Skipped.class, parser.parseResult(unsuccessful),
                "Unsuccessful email alert must be skipped");
    }

    @Test
    void parsersFacadeStillParsesReversalCredit() {
        Parsers parsers = new Parsers();
        RawMessage reversal = sms(HdfcSmsParser.SENDER,
                "Rs.3,000.00 credited to a/c **1111 on 16-07-26 at 11:30 by REVERSAL ATM WDL NOIDA. Avl Bal: Rs.72,863.77");
        ParseResult r = parsers.parseResult(reversal);
        ParseResult.Parsed parsed = assertInstanceOf(ParseResult.Parsed.class, r,
                "REVERSAL credit actually moves money and must still parse");
        assertEquals(new BigDecimal("3000.00"), parsed.txn().amount());
    }

    @Test
    void parsersFacadeSkipsRejectedPayment() {
        Parsers parsers = new Parsers();
        RawMessage rejected = sms(HdfcSmsParser.SENDER,
                "Rs.250.00 debited from a/c **1111 on 12-07-26 at 15:00 to UPI/CAFE. Payment rejected by beneficiary bank.");
        assertInstanceOf(ParseResult.Skipped.class, parsers.parseResult(rejected),
                "Rejected payment SMS must be skipped");
    }
}
