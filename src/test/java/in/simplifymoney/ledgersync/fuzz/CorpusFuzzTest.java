package in.simplifymoney.ledgersync.fuzz;

import in.simplifymoney.ledgersync.ingest.IngestService;
import in.simplifymoney.ledgersync.model.RawMessage;
import in.simplifymoney.ledgersync.parse.*;
import in.simplifymoney.ledgersync.store.InMemoryLedgerStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class CorpusFuzzTest {

    private Parsers parsers;
    private HdfcSmsParser hdfcParser;
    private IciciSmsParser iciciParser;
    private EmailParser emailParser;

    @BeforeEach
    void setUp() {
        parsers = new Parsers();
        hdfcParser = new HdfcSmsParser();
        iciciParser = new IciciSmsParser();
        emailParser = new EmailParser();
    }

    @Test
    void testMutatedBodiesNeverThrowOnParsers() {
        List<String> validTemplates = List.of(
                "Rs.5 debited from a/c **4821 on 04-07-26 at 07:19 to UPI/WATER CAN. Avl Bal: Rs.92,213.10. Not you? Call 18002586161",
                "Sent INR 5,000\nTo: IMPS/P2A/PARAG KAPOOR\nOn: 01 Aug 26 14:21\nA/c: XX4821\nAvailable Balance: INR 53768.76\n-HDFC Bank",
                "Rs 1,249.99 spent on HDFC Bank Card x3310 at BLINKIT on 03-07-26 11:51. Avl Limit: INR 88750.01",
                "Dear Customer, Acct XX9075 is debited with INR 2,750 on 07/07/2026 16:48. Info: APOLLO PHARMACY. Avl Bal Rs.54,797.58 -ICICI Bank",
                "ICICI Bank Acct XX9075 Dr INR 5 on 23-Jul-2026 18:41; UPI/BARBER ref no 154245459403. BalAvl Rs 52,841.30",
                "Date: Wed, 01 Jul 2026 09:02:00 +0530\nSubject: Alert\nDear Customer,\nYour account ending 4821 has been debited with INR 2499.50.\nMerchant / Remarks: IRCTC\nRef: 123"
        );

        Random rng = new Random(1337);

        for (String base : validTemplates) {
            for (int i = 0; i < 500; i++) {
                String mutated = mutate(base, rng);

                RawMessage hdfcMsg = new RawMessage("m-fuzz", "sms", HdfcSmsParser.SENDER, OffsetDateTime.now(), "dev-1", mutated);
                RawMessage iciciMsg = new RawMessage("m-fuzz", "sms", IciciSmsParser.SENDER, OffsetDateTime.now(), "dev-1", mutated);
                RawMessage emailMsg = new RawMessage("m-fuzz", "email", "alerts@hdfcbank.net", OffsetDateTime.now(), "dev-1", mutated);

                assertDoesNotThrow(() -> {
                    ParseResult r1 = hdfcParser.parseResult(hdfcMsg);
                    assertNotNull(r1);
                    ParseResult r2 = iciciParser.parseResult(iciciMsg);
                    assertNotNull(r2);
                    ParseResult r3 = emailParser.parseResult(emailMsg);
                    assertNotNull(r3);
                    ParseResult r4 = parsers.parseResult(hdfcMsg);
                    assertNotNull(r4);
                });
            }
        }
    }

    @Test
    void testIngest10000RandomStringsPipelineResilience() {
        Random rng = new Random(42);
        List<RawMessage> garbageMessages = new ArrayList<>(10_000);
        String[] senders = {"AD-HDFCBK-S", "VM-ICICIB-T", "alerts@hdfcbank.net", "alerts@icicibank.com", "UNKNOWN-SENDER", "DELHIVERY"};
        String[] channels = {"sms", "email", "push", "whatsapp"};

        for (int i = 0; i < 10_000; i++) {
            String ch = channels[rng.nextInt(channels.length)];
            String snd = senders[rng.nextInt(senders.length)];
            String body = generateRandomGarbage(rng);
            garbageMessages.add(new RawMessage("m-rand-" + i, ch, snd, OffsetDateTime.now(), "dev-1", body));
        }

        InMemoryLedgerStore store = new InMemoryLedgerStore();
        IngestService service = new IngestService(parsers, store);

        assertDoesNotThrow(() -> {
            IngestService.Stats stats = service.ingestMessages(garbageMessages);
            assertEquals(10_000, stats.messagesRead());
            assertTrue(stats.transactionsWritten() >= 0);
            assertTrue(stats.messagesSkipped() >= 0);
        });
    }

    @Test
    void testAlternateDateFormatsResilience() {
        assertNotNull(Dates.ist("07-Aug-26 14:21"));
        assertNotNull(Dates.ist("07/08/2026 14:21"));
        assertNotNull(Dates.ist("2026-08-07T14:21:00"));
        assertNotNull(Dates.ist("2026-08-07 14:21"));
        assertNotNull(Dates.ist("07-Aug-26"));
        assertNotNull(Dates.ist("07/08/2026"));

        // Email dates with alternate offsets and zone names
        String emailIst = "Date: Wed, 01 Jul 2026 09:02:00 +0530\nBody";
        assertNotNull(Dates.emailDate(emailIst));

        String emailColon = "Date: Wed, 01 Jul 2026 09:02:00 +05:30\nBody";
        assertNotNull(Dates.emailDate(emailColon));

        String emailUtc = "Date: Wed, 01 Jul 2026 03:32:00 UTC\nBody";
        assertNotNull(Dates.emailDate(emailUtc));

        String emailIstName = "Date: Wed, 01 Jul 2026 09:02:00 IST\nBody";
        assertNotNull(Dates.emailDate(emailIstName));
    }

    @Test
    void testAmountParsingEdgeCases() {
        assertEquals(new BigDecimal("0.00"), Amounts.parseAmount("0"));
        assertEquals(new BigDecimal("0.00"), Amounts.parseAmount("Rs. 0"));
        assertEquals(new BigDecimal("0.00"), Amounts.parseAmount("INR 0.00"));
        assertEquals(new BigDecimal("100000.00"), Amounts.parseAmount("1,00,000.00"));
        assertEquals(new BigDecimal("45000.00"), Amounts.parseAmount("45,000."));
        assertEquals(new BigDecimal("5.00"), Amounts.parseAmount("5"));
        assertEquals(new BigDecimal("18000.00"), Amounts.parseAmount("18,000"));

        assertNull(Amounts.parseAmount(null));
        assertNull(Amounts.parseAmount(""));
        assertNull(Amounts.parseAmount("abc"));
    }

    private static String mutate(String text, Random rng) {
        int mutationType = rng.nextInt(6);
        return switch (mutationType) {
            case 0 -> text.substring(0, rng.nextInt(text.length())); // Truncated
            case 1 -> text + text; // Repeated blocks
            case 2 -> text.replaceAll("[0-9]", ""); // Dropped numbers
            case 3 -> "\u0000\uFEFF\uD83D\uDE00" + text + "\uD83D\uDCB8"; // Injected unicode / emojis / null
            case 4 -> text.replace(" ", "   \t  \n  "); // Excessive whitespace
            default -> text + " random tail " + rng.nextInt();
        };
    }

    private static String generateRandomGarbage(Random rng) {
        int len = 1 + rng.nextInt(200);
        char[] chars = new char[len];
        for (int i = 0; i < len; i++) {
            chars[i] = (char) (32 + rng.nextInt(95));
        }
        return new String(chars);
    }
}
