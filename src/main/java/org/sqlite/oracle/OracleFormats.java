package org.sqlite.oracle;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.SQLException;
import java.time.*;
import java.time.format.*;
import java.time.temporal.ChronoField;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Oracle date and number format models, and the text form used to store dates. */
final class OracleFormats {

    private static final Pattern ELEMENT =
            Pattern.compile(
                    "\"[^\"]*\"|YYYY|RRRR|YY|MONTH|MON|MM|MI|DDD|DD|DAY|DY|HH24|HH12|HH|SS"
                            + "|FF[1-9]?|AM|PM|FM|TZH:TZM|[-/:.,; ]|.",
                    Pattern.CASE_INSENSITIVE);

    private static final DateTimeFormatter STORED =
            new DateTimeFormatterBuilder()
                    .appendPattern("yyyy-MM-dd")
                    .optionalStart()
                    .optionalStart()
                    .appendLiteral(' ')
                    .optionalEnd()
                    .optionalStart()
                    .appendLiteral('T')
                    .optionalEnd()
                    .appendPattern("HH:mm")
                    .optionalStart()
                    .appendPattern(":ss")
                    .optionalStart()
                    .appendFraction(ChronoField.NANO_OF_SECOND, 0, 9, true)
                    .optionalEnd()
                    .optionalEnd()
                    .optionalEnd()
                    .optionalStart()
                    .appendLiteral(' ')
                    .appendOffset("+HH:MM", "+00:00")
                    .optionalEnd()
                    .parseDefaulting(ChronoField.HOUR_OF_DAY, 0)
                    .toFormatter(Locale.ROOT);

    static LocalDateTime parseStored(String s) {
        return LocalDateTime.parse(s, STORED);
    }

    static String store(LocalDateTime d) {
        String s = d.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        if (d.getNano() == 0) return s;
        return s + String.format(".%09d", d.getNano()).replaceAll("0+$", "");
    }

    static String format(LocalDateTime d, ZoneOffset offset, String model) throws SQLException {
        StringBuilder out = new StringBuilder();
        boolean fill = true;
        Matcher m = ELEMENT.matcher(model);
        while (m.find()) {
            String t = m.group(), u = t.toUpperCase(Locale.ROOT);
            switch (u) {
                case "FM":
                    fill = !fill;
                    break;
                case "YYYY":
                case "RRRR":
                    out.append(number(d.getYear(), 4, fill));
                    break;
                case "YY":
                    out.append(number(d.getYear() % 100, 2, fill));
                    break;
                case "MM":
                    out.append(number(d.getMonthValue(), 2, fill));
                    break;
                case "DD":
                    out.append(number(d.getDayOfMonth(), 2, fill));
                    break;
                case "DDD":
                    out.append(number(d.getDayOfYear(), 3, fill));
                    break;
                case "HH24":
                    out.append(number(d.getHour(), 2, fill));
                    break;
                case "HH":
                case "HH12":
                    out.append(number((d.getHour() + 11) % 12 + 1, 2, fill));
                    break;
                case "MI":
                    out.append(number(d.getMinute(), 2, fill));
                    break;
                case "SS":
                    out.append(number(d.getSecond(), 2, fill));
                    break;
                case "AM":
                case "PM":
                    out.append(cased(t, d.getHour() < 12 ? "AM" : "PM"));
                    break;
                case "MONTH":
                    out.append(cased(t, pad(d.getMonth().name(), fill)));
                    break;
                case "DAY":
                    out.append(cased(t, pad(d.getDayOfWeek().name(), fill)));
                    break;
                case "MON":
                    out.append(cased(t, d.getMonth().name().substring(0, 3)));
                    break;
                case "DY":
                    out.append(cased(t, d.getDayOfWeek().name().substring(0, 3)));
                    break;
                case "TZH:TZM":
                    String id = offset.getId();
                    out.append(id.equals("Z") ? "+00:00" : id);
                    break;
                default:
                    if (u.startsWith("FF")) {
                        int digits = u.length() == 3 ? u.charAt(2) - '0' : 6;
                        out.append(String.format("%09d", d.getNano()), 0, digits);
                    } else if (u.startsWith("\"")) {
                        out.append(t, 1, t.length() - 1);
                    } else if (u.length() == 1 && ("-/:.,; ".contains(u) || u.equals("T"))) {
                        out.append(t);
                    } else {
                        throw OracleMode.unsupported("date format " + model);
                    }
            }
        }
        return out.toString();
    }

    static OffsetDateTime parse(String value, String model, ZoneOffset zone) throws SQLException {
        DateTimeFormatterBuilder b = new DateTimeFormatterBuilder().parseCaseInsensitive();
        boolean year = false, month = false, day = false, hour = false, half = false;
        boolean offset = false;
        Matcher m = ELEMENT.matcher(model);
        while (m.find()) {
            String t = m.group(), u = t.toUpperCase(Locale.ROOT);
            switch (u) {
                case "FM":
                    break;
                case "YYYY":
                case "RRRR":
                    b.appendValue(ChronoField.YEAR, 4);
                    year = true;
                    break;
                case "YY":
                    b.appendValueReduced(ChronoField.YEAR, 2, 2, 2000);
                    year = true;
                    break;
                case "MM":
                    b.appendValue(ChronoField.MONTH_OF_YEAR, 1, 2, SignStyle.NOT_NEGATIVE);
                    month = true;
                    break;
                case "MON":
                    b.appendText(ChronoField.MONTH_OF_YEAR, TextStyle.SHORT);
                    month = true;
                    break;
                case "MONTH":
                    b.appendText(ChronoField.MONTH_OF_YEAR, TextStyle.FULL);
                    month = true;
                    break;
                case "DD":
                    b.appendValue(ChronoField.DAY_OF_MONTH, 1, 2, SignStyle.NOT_NEGATIVE);
                    day = true;
                    break;
                case "HH24":
                    b.appendValue(ChronoField.HOUR_OF_DAY, 1, 2, SignStyle.NOT_NEGATIVE);
                    hour = true;
                    break;
                case "HH":
                case "HH12":
                    b.appendValue(ChronoField.CLOCK_HOUR_OF_AMPM, 1, 2, SignStyle.NOT_NEGATIVE);
                    hour = true;
                    half = true;
                    break;
                case "AM":
                case "PM":
                    b.appendText(ChronoField.AMPM_OF_DAY, TextStyle.SHORT);
                    break;
                case "MI":
                    b.appendValue(ChronoField.MINUTE_OF_HOUR, 1, 2, SignStyle.NOT_NEGATIVE);
                    break;
                case "SS":
                    b.appendValue(ChronoField.SECOND_OF_MINUTE, 1, 2, SignStyle.NOT_NEGATIVE);
                    break;
                case "TZH:TZM":
                    b.appendOffset("+HH:MM", "+00:00");
                    offset = true;
                    break;
                default:
                    if (u.startsWith("FF")) {
                        b.appendFraction(ChronoField.NANO_OF_SECOND, 1, 9, false);
                    } else if (u.startsWith("\"")) {
                        b.appendLiteral(t.substring(1, t.length() - 1));
                    } else if (u.length() == 1 && ("-/:.,; ".contains(u) || u.equals("T"))) {
                        b.appendLiteral(t);
                    } else {
                        throw OracleMode.unsupported("date format " + model);
                    }
            }
        }
        // As in Oracle, a missing year or month is the current one and a missing day is the first
        LocalDate today = LocalDate.now();
        if (!year) b.parseDefaulting(ChronoField.YEAR, today.getYear());
        if (!month) b.parseDefaulting(ChronoField.MONTH_OF_YEAR, today.getMonthValue());
        if (!day) b.parseDefaulting(ChronoField.DAY_OF_MONTH, 1);
        if (!hour) b.parseDefaulting(ChronoField.HOUR_OF_DAY, 0);
        else if (half && !model.toUpperCase(Locale.ROOT).matches(".*[AP]M.*")) {
            b.parseDefaulting(ChronoField.AMPM_OF_DAY, 0);
        }
        DateTimeFormatter f = b.toFormatter(Locale.US).withResolverStyle(ResolverStyle.SMART);
        LocalDateTime local = LocalDateTime.parse(value, f);
        return OffsetDateTime.of(local, offset ? ZoneOffset.from(f.parse(value)) : zone);
    }

    static boolean isNumberModel(String model) {
        return model.matches("(?i)(FM)?\\$?[09,]*(\\.[09]*)?") && model.matches(".*[09].*");
    }

    static String format(BigDecimal value, String model) {
        String p = model.toUpperCase(Locale.ROOT);
        boolean fm = p.startsWith("FM");
        if (fm) p = p.substring(2);
        boolean dollar = p.startsWith("$");
        if (dollar) p = p.substring(1);
        int point = p.indexOf('.');
        String whole = point < 0 ? p : p.substring(0, point);
        String fraction = point < 0 ? "" : p.substring(point + 1);
        BigDecimal v = value.setScale(fraction.length(), RoundingMode.HALF_UP);
        String[] digits = v.abs().toPlainString().split("\\.");
        String number = digits[0].equals("0") ? "" : digits[0];
        int places = whole.replace(",", "").length();
        int width = p.length() + (dollar ? 1 : 0) + 1;
        if (number.length() > places) return String.join("", Collections.nCopies(width, "#"));

        int zero = whole.replace(",", "").indexOf('0');
        int minimum = zero < 0 ? (fraction.isEmpty() ? 1 : 0) : places - zero;
        while (number.length() < minimum) number = "0" + number;
        StringBuilder integer = new StringBuilder();
        int used = number.length() - 1;
        for (int i = whole.length() - 1; i >= 0 && used >= 0; i--) {
            integer.append(whole.charAt(i) == ',' ? ',' : number.charAt(used--));
        }
        String out = integer.reverse().toString();
        if (point >= 0) {
            String decimals = digits.length > 1 ? digits[1] : "";
            if (fm) {
                int keep = fraction.lastIndexOf('0') + 1;
                while (decimals.length() > keep && decimals.endsWith("0")) {
                    decimals = decimals.substring(0, decimals.length() - 1);
                }
            }
            out += "." + decimals;
        }
        out = (v.signum() < 0 ? "-" : "") + (dollar ? "$" : "") + out;
        while (!fm && out.length() < width) out = " " + out;
        return out;
    }

    private static String number(int value, int width, boolean fill) {
        return fill ? String.format("%0" + width + "d", value) : Integer.toString(value);
    }

    private static String pad(String name, boolean fill) {
        return fill ? String.format("%-9s", name) : name;
    }

    private static String cased(String model, String text) {
        if (Character.isLowerCase(model.charAt(0))) return text.toLowerCase(Locale.ROOT);
        if (Character.isLowerCase(model.charAt(1))) {
            return text.charAt(0) + text.substring(1).toLowerCase(Locale.ROOT);
        }
        return text;
    }

    private OracleFormats() {}
}
