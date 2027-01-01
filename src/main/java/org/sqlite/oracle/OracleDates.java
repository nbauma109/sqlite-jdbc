package org.sqlite.oracle;

import org.sqlite.Function;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.DateTimeException;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Date literals and date arithmetic. SQLite has no date type: dates are text, which its + and -
 * would read as the number of the year. Those operators are therefore replaced by functions which
 * look at the values.
 */
final class OracleDates {

    private static final Pattern DATE =
            Pattern.compile(
                    "(\\d{4}-\\d{2}-\\d{2}( \\d{2}:\\d{2}(:\\d{2}(?:\\.\\d{1,9})?)?)?)"
                            + "( ?[+-]\\d{2}:\\d{2})?");
    private static final Pattern NUMBER_PREFIX =
            Pattern.compile("\\s*[+-]?(\\d+(\\.\\d*)?|\\.\\d+)([eE][+-]?\\d+)?");
    private static final double DAY_NANOS = 86_400e9;

    /** Words after which + or - is a sign. */
    private static final List<String> BEFORE_SIGN =
            Arrays.asList(
                    "SELECT",
                    "WHERE",
                    "AND",
                    "OR",
                    "NOT",
                    "IN",
                    "VALUES",
                    "THEN",
                    "ELSE",
                    "WHEN",
                    "CASE",
                    "ON",
                    "SET",
                    "BY",
                    "LIKE",
                    "BETWEEN",
                    "IS",
                    "DISTINCT",
                    "ALL",
                    "LIMIT",
                    "OFFSET",
                    "HAVING",
                    "RETURNING",
                    "ESCAPE");

    /* ---------- literals ---------- */

    /** DATE '...', TIMESTAMP '...' and INTERVAL '...' unit. */
    static void literals(List<String> c) throws SQLException {
        for (int i = 0; i + 1 < c.size(); i++) {
            String word = c.get(i).toUpperCase(Locale.ROOT);
            String value = c.get(i + 1);
            if (!value.startsWith("'")) continue;
            value = value.substring(1, value.length() - 1);
            if (word.equals("DATE") || word.equals("TIMESTAMP")) {
                c.set(i, "'" + literal(value) + "'");
                c.remove(i + 1);
            } else if (word.equals("INTERVAL")) {
                interval(c, i, value);
            }
        }
    }

    private static String literal(String value) throws SQLException {
        String text = value.trim();
        if (text.length() == 10) text += " 00:00:00";
        try {
            LocalDateTime d = OracleFormats.parseStored(text);
            // a time zone is kept as written
            return text.matches(".*[+-]\\d{2}:\\d{2}") ? text : OracleFormats.store(d);
        } catch (DateTimeParseException e) {
            throw new SQLException("ORA-01861: literal does not match format: " + value);
        }
    }

    private static void interval(List<String> c, int i, String value) throws SQLException {
        String unit = i + 2 < c.size() ? c.get(i + 2).toUpperCase(Locale.ROOT) : "";
        boolean compound = i + 3 < c.size() && c.get(i + 3).equalsIgnoreCase("TO");
        if (compound || !value.matches("-?\\d{1,9}")) {
            throw OracleMode.unsupported("this INTERVAL, use a single field");
        }
        String[] replacement;
        switch (unit) {
            case "YEAR":
                replacement = new String[] {"ora_months", "(", value, "* 12", ")"};
                break;
            case "MONTH":
                replacement = new String[] {"ora_months", "(", value, ")"};
                break;
            case "DAY":
                replacement = new String[] {"(", value, ")"};
                break;
            case "HOUR":
                replacement = new String[] {"(", value, "/ 24.0", ")"};
                break;
            case "MINUTE":
                replacement = new String[] {"(", value, "/ 1440.0", ")"};
                break;
            case "SECOND":
                replacement = new String[] {"(", value, "/ 86400.0", ")"};
                break;
            default:
                throw OracleMode.unsupported("this INTERVAL");
        }
        c.subList(i, i + 3).clear();
        c.addAll(i, Arrays.asList(replacement));
    }

    /* ---------- operators ---------- */

    /** a + b -> ora_add(a, b) and a - b -> ora_sub(a, b), from left to right. */
    static void arithmetic(List<String> c) throws SQLException {
        for (int i = 1; i + 1 < c.size(); i++) {
            String operator = c.get(i);
            if (!(operator.equals("+") || operator.equals("-")) || !endsOperand(c.get(i - 1))) {
                continue;
            }
            int from = OracleRewrites.operandStart(c, i - 1);
            while (from > 1 && c.get(from - 1).matches("[*/%]")) {
                from = OracleRewrites.operandStart(c, from - 2);
            }
            while (from > 0
                    && c.get(from - 1).matches("[+-]")
                    && (from < 2 || !endsOperand(c.get(from - 2)))) {
                from--; // a sign
            }
            int to = OracleRewrites.rightEnd(c, i + 1);
            if (c.get(i + 1).equalsIgnoreCase("ora_months")) {
                // date + INTERVAL '1' MONTH
                List<String> months = new ArrayList<>(c.subList(i + 3, to - 1));
                if (operator.equals("-")) {
                    months.add(0, "- (");
                    months.add(")");
                }
                c.set(i, ",");
                c.subList(i + 1, to).clear();
                months.add(")");
                c.addAll(i + 1, months);
                c.addAll(from, Arrays.asList("ADD_MONTHS", "("));
            } else {
                c.add(to, ")");
                c.set(i, ",");
                c.addAll(from, Arrays.asList(operator.equals("+") ? "ora_add" : "ora_sub", "("));
            }
            i = from + 1; // the operands may hold more operators
        }
    }

    private static boolean endsOperand(String s) {
        if (s.equals(")")) return true;
        return s.matches("[A-Za-z0-9_.\"'?:@$][\\s\\S]*")
                && !BEFORE_SIGN.contains(s.toUpperCase(Locale.ROOT));
    }

    static void register(Connection c) throws SQLException {
        // deterministic, so that SQLite can still use an index for "id = ? + 1"
        int flags = Function.FLAG_DETERMINISTIC;
        // fixed for the connection, as a deterministic function must be
        ZoneId session = ZoneId.systemDefault();
        OracleMode.add(c, "ora_add", 2, 2, flags, a -> add(a[0], a[1]));
        OracleMode.add(c, "ora_sub", 2, 2, flags, a -> subtract(a[0], a[1], session));
        OracleMode.add(
                c,
                "ora_months",
                1,
                1,
                a -> {
                    throw new SQLException("A month or year interval needs a date before it");
                });
    }

    /** A stored date, with the time zone offset which it may end with. */
    private static final class Moment {
        final LocalDateTime local;
        final String zone; // as written, or empty

        Moment(LocalDateTime local, String zone) {
            this.local = local;
            this.zone = zone;
        }

        LocalDateTime utc(ZoneId session) {
            if (zone.isEmpty()) {
                ZonedDateTime here = local.atZone(session);
                return here.withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
            }
            return local.minusSeconds(ZoneOffset.of(zone.trim()).getTotalSeconds());
        }
    }

    private static Moment date(Object v) {
        if (!(v instanceof String)) return null;
        Matcher m = DATE.matcher((String) v);
        if (!m.matches()) return null;
        String text = m.group(1);
        String zone = m.group(4) == null ? "" : m.group(4);
        try {
            if (text.length() == 10) text += " 00:00:00";
            Moment moment = new Moment(OracleFormats.parseStored(text), zone);
            if (!zone.isEmpty()) ZoneOffset.of(zone.trim()); // checks the offset
            return moment;
        } catch (DateTimeException e) {
            return null;
        }
    }

    private static String shift(Moment d, double days) {
        // rounded to microseconds, as a fraction of a day is not exact
        long micros = Math.round(days * DAY_NANOS / 1000);
        return OracleFormats.store(d.local.plus(micros, ChronoUnit.MICROS)) + d.zone;
    }

    private static Object add(Object x, Object y) throws SQLException {
        if (x == null || y == null) return null;
        Moment a = date(x), b = date(y);
        if (a != null && b != null) {
            throw new SQLException("ORA-00975: date + date not allowed");
        }
        if (a != null) return shift(a, number(y).doubleValue());
        if (b != null) return shift(b, number(x).doubleValue());
        Number m = number(x), n = number(y);
        if (m instanceof Long && n instanceof Long) {
            long r = m.longValue() + n.longValue();
            if (((m.longValue() ^ r) & (n.longValue() ^ r)) >= 0) return r;
        }
        return m.doubleValue() + n.doubleValue();
    }

    private static Object subtract(Object x, Object y, ZoneId session) {
        if (x == null || y == null) return null;
        Moment a = date(x), b = date(y);
        if (a != null && b != null) {
            // a value without a time zone is in the one of the session
            boolean zoned = !a.zone.isEmpty() || !b.zone.isEmpty();
            LocalDateTime from = zoned ? b.utc(session) : b.local;
            LocalDateTime to = zoned ? a.utc(session) : a.local;
            double days = ChronoUnit.NANOS.between(from, to) / DAY_NANOS;
            if (days == Math.rint(days)) return (long) days;
            return days;
        }
        if (a != null) return shift(a, -number(y).doubleValue());
        Number m = number(x), n = number(y);
        if (m instanceof Long && n instanceof Long) {
            long r = m.longValue() - n.longValue();
            if (((m.longValue() ^ n.longValue()) & (m.longValue() ^ r)) >= 0) return r;
        }
        return m.doubleValue() - n.doubleValue();
    }

    /** The value as SQLite's arithmetic reads it. */
    private static Number number(Object v) {
        if (v instanceof Number) return (Number) v;
        if (!(v instanceof String)) return 0L;
        Matcher m = NUMBER_PREFIX.matcher((String) v);
        if (!m.lookingAt()) return 0L;
        String s = m.group().trim();
        if (s.matches("[+-]?\\d{1,18}")) return Long.parseLong(s);
        return Double.parseDouble(s);
    }

    private OracleDates() {}
}
