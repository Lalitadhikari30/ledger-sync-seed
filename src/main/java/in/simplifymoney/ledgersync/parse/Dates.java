package in.simplifymoney.ledgersync.parse;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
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
            DateTimeFormatter.ofPattern("dd-MMM-yyyy HH:mm", Locale.ENGLISH),
            DateTimeFormatter.ofPattern("dd-MMM-yy HH:mm", Locale.ENGLISH),
            DateTimeFormatter.ofPattern("dd-MM-yyyy HH:mm", Locale.ENGLISH),
            DateTimeFormatter.ofPattern("dd/MM/yy HH:mm", Locale.ENGLISH),
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss", Locale.ENGLISH),
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm", Locale.ENGLISH),
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ENGLISH),
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ENGLISH),
            DateTimeFormatter.ofPattern("dd-MMM-yy", Locale.ENGLISH),
            DateTimeFormatter.ofPattern("dd-MMM-yyyy", Locale.ENGLISH),
            DateTimeFormatter.ofPattern("dd/MM/yyyy", Locale.ENGLISH),
            DateTimeFormatter.ofPattern("dd-MM-yyyy", Locale.ENGLISH)
    );

    private static final Pattern EMAIL_DATE = Pattern.compile(
            "Date:\\s*(?:[A-Za-z]+,\\s*)?(?<day>\\d{1,2})\\s+(?<mon>[A-Za-z]+)\\s+(?<year>\\d{4})\\s+(?<hour>\\d{2}):(?<min>\\d{2})(?::(?<sec>\\d{2}))?\\s*(?<tz>[+-]\\d{2}:?\\d{2}|[A-Za-z]{3,4})?",
            Pattern.CASE_INSENSITIVE);

    /** Parse a local date-time written by a bank, as IST. */
    public static OffsetDateTime ist(String dateAndTime) {
        if (dateAndTime == null) return null;
        String normalized = dateAndTime.trim()
                .replaceAll("(?i)\\bSept\\b", "Sep")
                .replaceAll("\\s+", " ");
        for (DateTimeFormatter f : SMS_FORMATS) {
            try {
                return LocalDateTime.parse(normalized, f).atOffset(IST);
            } catch (Exception ignored) {
                try {
                    return LocalDate.parse(normalized, f).atStartOfDay().atOffset(IST);
                } catch (Exception ignored2) {}
            }
        }
        try {
            return OffsetDateTime.parse(normalized).withOffsetSameInstant(IST);
        } catch (Exception ignored) {}
        return null;
    }

    /**
     * Extract and parse Date: header from email body and convert to IST offset.
     */
    public static OffsetDateTime emailDate(String body) {
        if (body == null) return null;
        Matcher m = EMAIL_DATE.matcher(body);
        if (!m.find()) return null;
        try {
            String day = m.group("day");
            if (day.length() == 1) day = "0" + day;
            String mon = m.group("mon").replaceAll("(?i)\\bSept\\b", "Sep");
            String year = m.group("year");
            String hour = m.group("hour");
            String min = m.group("min");
            String sec = m.group("sec") != null ? m.group("sec") : "00";
            String tzRaw = m.group("tz") != null ? m.group("tz").trim() : "+0530";

            ZoneOffset offset;
            if (tzRaw.equalsIgnoreCase("IST")) {
                offset = IST;
            } else if (tzRaw.equalsIgnoreCase("UTC") || tzRaw.equalsIgnoreCase("GMT")) {
                offset = ZoneOffset.UTC;
            } else {
                String cleanTz = tzRaw.replace(":", "");
                if (cleanTz.matches("^[+-]\\d{4}$")) {
                    int h = Integer.parseInt(cleanTz.substring(0, 3));
                    int mn = Integer.parseInt(cleanTz.substring(3));
                    if (cleanTz.startsWith("-")) mn = -mn;
                    offset = ZoneOffset.ofHoursMinutes(h, mn);
                } else {
                    offset = IST;
                }
            }

            LocalDateTime ldt = LocalDateTime.of(
                    Integer.parseInt(year),
                    parseMonth(mon),
                    Integer.parseInt(day),
                    Integer.parseInt(hour),
                    Integer.parseInt(min),
                    Integer.parseInt(sec)
            );
            return ldt.atOffset(offset).withOffsetSameInstant(IST);
        } catch (Exception e) {
            return null;
        }
    }

    private static int parseMonth(String mon) {
        String m = mon.toLowerCase(Locale.ROOT);
        return switch (m.substring(0, Math.min(3, m.length()))) {
            case "jan" -> 1;
            case "feb" -> 2;
            case "mar" -> 3;
            case "apr" -> 4;
            case "may" -> 5;
            case "jun" -> 6;
            case "jul" -> 7;
            case "aug" -> 8;
            case "sep" -> 9;
            case "oct" -> 10;
            case "nov" -> 11;
            case "dec" -> 12;
            default -> 1;
        };
    }
}
