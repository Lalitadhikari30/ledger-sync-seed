package in.simplifymoney.ledgersync.parse;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Bank SMS carry a local date and time and no timezone. The customer, the bank
 * and the branch are all in India, so these are IST.
 *
 * Email headers carry their own timezone offset, which must be converted to IST.
 */
public final class Dates {

    private Dates() {}

    public static final ZoneOffset IST = ZoneOffset.ofHoursMinutes(5, 30);

    private static final List<DateTimeFormatter> SMS_FORMATS = List.of(
            DateTimeFormatter.ofPattern("dd-MM-yy HH:mm", Locale.ENGLISH),
            DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm", Locale.ENGLISH),
            DateTimeFormatter.ofPattern("dd MMM yy HH:mm", Locale.ENGLISH),
            DateTimeFormatter.ofPattern("dd-MMM-yyyy HH:mm", Locale.ENGLISH));

    private static final Pattern EMAIL_DATE = Pattern.compile(
            "Date:\\s*(?:[A-Za-z]+,\\s*)?(?<day>\\d{1,2})\\s+(?<mon>[A-Za-z]+)\\s+(?<year>\\d{4})\\s+(?<hour>\\d{2}):(?<min>\\d{2}):(?<sec>\\d{2})\\s*(?<tz>[+-]\\d{4})");

    private static final DateTimeFormatter EMAIL_FMT =
            DateTimeFormatter.ofPattern("dd MMM yyyy HH:mm:ss Z", Locale.ENGLISH);

    /** Parse a local date-time written by a bank, as IST. */
    public static OffsetDateTime ist(String dateAndTime) {
        if (dateAndTime == null) return null;
        String normalized = dateAndTime.trim().replaceAll("(?i)\\bSept\\b", "Sep");
        for (DateTimeFormatter f : SMS_FORMATS) {
            try {
                return LocalDateTime.parse(normalized, f).atOffset(IST);
            } catch (DateTimeParseException ignored) {
                // try the next shape
            }
        }
        return null;
    }

    /**
     * Extract and parse Date: header from email body and convert to IST offset.
     */
    public static OffsetDateTime emailDate(String body) {
        if (body == null) return null;
        Matcher m = EMAIL_DATE.matcher(body);
        if (!m.find()) return null;
        String day = m.group("day");
        if (day.length() == 1) day = "0" + day;
        String mon = m.group("mon").replaceAll("(?i)\\bSept\\b", "Sep");
        String text = day + " " + mon + " " + m.group("year") + " "
                + m.group("hour") + ":" + m.group("min") + ":" + m.group("sec") + " "
                + m.group("tz");
        try {
            OffsetDateTime odt = OffsetDateTime.parse(text, EMAIL_FMT);
            return odt.withOffsetSameInstant(IST);
        } catch (DateTimeParseException e) {
            return null;
        }
    }
}
