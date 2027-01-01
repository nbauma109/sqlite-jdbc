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

    /**
     * Without FX, Oracle lets any punctuation stand for any other, and blanks after names are
     * skipped. A missing year or month is the current one and a missing day is the first.
     */
    static OffsetDateTime parse(String value, String model, ZoneOffset zone) throws SQLException {
        List<String> elements = new ArrayList<>();
        Matcher m = ELEMENT.matcher(model);
        while (m.find()) {
            if (!m.group().equalsIgnoreCase("FM")) elements.add(m.group());
        }
        Reading in = new Reading(value.trim(), model);
        LocalDate today = LocalDate.now();
        int year = today.getYear(), month = today.getMonthValue(), day = 1;
        Integer dayOfYear = null;
        String weekday = null;
        int hour = 0, minute = 0, second = 0, nanos = 0;
        boolean halfDay = false, afternoon = false;
        ZoneOffset offset = zone;
        for (int i = 0; i < elements.size(); i++) {
            String t = elements.get(i), u = t.toUpperCase(Locale.ROOT);
            String next = i + 1 < elements.size() ? elements.get(i + 1) : "";
            // digits run into the next number unless something separates them
            boolean fixed = next.matches("(?i)YYYY|RRRR|YY|MM|DDD|DD|HH24|HH12|HH|MI|SS|FF.?");
            String two = fixed ? "\\d{2}" : "\\d{1,2}";
            switch (u) {
                case "YYYY":
                case "RRRR":
                    year = in.number("\\d{4}");
                    break;
                case "YY":
                    year = 2000 + in.number("\\d{2}");
                    break;
                case "MM":
                    month = in.number(two);
                    break;
                case "MON":
                case "MONTH":
                    month = in.month();
                    break;
                case "DD":
                    day = in.number(two);
                    break;
                case "DDD":
                    dayOfYear = in.number(fixed ? "\\d{3}" : "\\d{1,3}");
                    break;
                case "DY":
                case "DAY":
                    weekday = in.take("\\p{L}+").toUpperCase(Locale.ROOT);
                    in.take(" *");
                    break;
                case "HH24":
                    hour = in.number(two);
                    break;
                case "HH":
                case "HH12":
                    hour = in.number(two);
                    if (hour < 1 || hour > 12) throw in.mismatch();
                    halfDay = true;
                    break;
                case "AM":
                case "PM":
                    afternoon =
                            in.take("(?i)[AP]\\.?M\\.?").toUpperCase(Locale.ROOT).startsWith("P");
                    break;
                case "MI":
                    minute = in.number(two);
                    break;
                case "SS":
                    second = in.number(two);
                    break;
                case "TZH:TZM":
                    offset = ZoneOffset.of(in.take("[+-]\\d{2}:\\d{2}"));
                    break;
                default:
                    if (u.startsWith("FF")) {
                        // FF3 takes at most three digits
                        int most = u.length() == 3 ? u.charAt(2) - '0' : 9;
                        String digits = in.take("\\d{1," + most + "}");
                        nanos = Integer.parseInt((digits + "00000000").substring(0, 9));
                    } else if (u.startsWith("\"")) {
                        in.take("(?i)" + Pattern.quote(t.substring(1, t.length() - 1)));
                    } else if (u.equals("T")) {
                        in.take("[Tt]");
                    } else if (u.length() == 1 && "-/:.,; ".contains(u)) {
                        // keep the sign of a time zone
                        in.take(next.equalsIgnoreCase("TZH:TZM") ? " *" : "[\\p{Punct} ]*");
                    } else {
                        throw OracleMode.unsupported("date format " + model);
                    }
            }
        }
        in.end();
        if (halfDay) hour = hour % 12 + (afternoon ? 12 : 0);
        // LocalDate refuses impossible dates such as 30 February
        LocalDate date =
                dayOfYear != null
                        ? LocalDate.ofYearDay(year, dayOfYear)
                        : LocalDate.of(year, month, day);
        if (weekday != null) {
            String name = date.getDayOfWeek().name();
            if (!weekday.equals(name) && !weekday.equals(name.substring(0, 3))) {
                throw in.mismatch();
            }
        }
        return OffsetDateTime.of(date.atTime(hour, minute, second, nanos), offset);
    }

    /** The part of a date value that has not been read yet. */
    private static final class Reading {
        private final String value;
        private final String model;
        private int at;

        Reading(String value, String model) {
            this.value = value;
            this.model = model;
        }

        String take(String regex) throws SQLException {
            Matcher m = Pattern.compile(regex).matcher(value).region(at, value.length());
            if (!m.lookingAt()) throw mismatch();
            at = m.end();
            return m.group();
        }

        int number(String regex) throws SQLException {
            return Integer.parseInt(take(regex));
        }

        int month() throws SQLException {
            String name = take("\\p{L}+").toUpperCase(Locale.ROOT);
            take(" *");
            for (Month month : Month.values()) {
                if (month.name().equals(name) || month.name().substring(0, 3).equals(name)) {
                    return month.getValue();
                }
            }
            throw mismatch();
        }

        void end() throws SQLException {
            if (at != value.length()) throw mismatch();
        }

        SQLException mismatch() {
            return new SQLException("'" + value + "' does not match the date format " + model);
        }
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
