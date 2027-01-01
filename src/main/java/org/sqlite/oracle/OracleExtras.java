package org.sqlite.oracle;

import java.math.BigDecimal;
import java.sql.*;
import java.time.DayOfWeek;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAdjusters;
import java.util.*;

/** Sequences and the larger set of Oracle functions. */
final class OracleExtras {

    static void register(Connection c) throws SQLException {
        sequences(c);
        add(c, "ora_concat", 2, 2, a -> text(a[0]) + text(a[1]));
        add(c, "CONCAT", 2, 2, a -> text(a[0]) + text(a[1]));
        add(
                c,
                "ora_extract",
                2,
                2,
                a ->
                        a[1] == null
                                ? null
                                : (Object)
                                        Long.parseLong(
                                                OracleMode.date(a[1])
                                                        .format(
                                                                DateTimeFormatter.ofPattern(
                                                                        a[0].equals("%Y")
                                                                                ? "yyyy"
                                                                                : a[0].equals("%m")
                                                                                        ? "MM"
                                                                                        : "dd"))));
        add(c, "LPAD", 2, 3, a -> pad(a, true));
        add(c, "RPAD", 2, 3, a -> pad(a, false));
        add(
                c,
                "SUBSTR",
                2,
                3,
                strict(
                        a -> {
                            String s = a[0].toString();
                            long length = s.codePointCount(0, s.length());
                            long start = num(a[1]);
                            long from = start > 0 ? start - 1 : start == 0 ? 0 : length + start;
                            if (from < 0 || from >= length) return null;
                            long len = a.length == 3 ? num(a[2]) : length;
                            if (len < 1) return null;
                            int begin = s.offsetByCodePoints(0, (int) from);
                            int count = (int) Math.min(len, length - from);
                            return s.substring(begin, s.offsetByCodePoints(begin, count));
                        }));
        add(
                c,
                "INSTR",
                2,
                4,
                strict(
                        a -> {
                            String s = a[0].toString(), find = a[1].toString();
                            long start = a.length > 2 ? num(a[2]) : 1,
                                    nth = a.length > 3 ? num(a[3]) : 1;
                            if (start == 0 || nth < 1) return 0L;
                            long length = s.codePointCount(0, s.length());
                            long first = start > 0 ? start - 1 : length + start;
                            if (first < 0 || first >= length) return 0L;
                            int at = s.offsetByCodePoints(0, (int) first);
                            while (at >= 0 && at < s.length()) {
                                at = start > 0 ? s.indexOf(find, at) : s.lastIndexOf(find, at);
                                if (at < 0) break;
                                if (--nth == 0) return s.codePointCount(0, at) + 1L;
                                at += start > 0 ? 1 : -1;
                            }
                            return 0L;
                        }));
        add(
                c,
                "INITCAP",
                1,
                1,
                strict(
                        a -> {
                            StringBuilder b =
                                    new StringBuilder(a[0].toString().toLowerCase(Locale.ROOT));
                            for (int i = 0; i < b.length(); i++) {
                                if (i == 0 || !Character.isLetterOrDigit(b.charAt(i - 1)))
                                    b.setCharAt(i, Character.toUpperCase(b.charAt(i)));
                            }
                            return b.toString();
                        }));
        add(
                c,
                "REVERSE",
                1,
                1,
                strict(a -> new StringBuilder(a[0].toString()).reverse().toString()));
        add(
                c,
                "TRANSLATE",
                3,
                3,
                strict(
                        a -> {
                            String from = a[1].toString(), to = a[2].toString();
                            StringBuilder b = new StringBuilder();
                            for (char ch : a[0].toString().toCharArray()) {
                                int i = from.indexOf(ch);
                                if (i < 0) b.append(ch);
                                else if (i < to.length()) b.append(to.charAt(i));
                            }
                            return b.toString();
                        }));
        add(c, "CHR", 1, 1, strict(a -> String.valueOf((char) num(a[0]))));
        add(c, "ASCII", 1, 1, strict(a -> (long) a[0].toString().charAt(0)));
        add(c, "BITAND", 2, 2, strict(a -> num(a[0]) & num(a[1])));
        add(c, "REMAINDER", 2, 2, strict(a -> Math.IEEEremainder(dbl(a[0]), dbl(a[1]))));
        add(
                c,
                "GREATEST",
                1,
                255,
                strict(a -> Arrays.stream(sameType(a)).max(OracleExtras::compare).get()));
        add(
                c,
                "LEAST",
                1,
                255,
                strict(a -> Arrays.stream(sameType(a)).min(OracleExtras::compare).get()));
        add(
                c,
                "LAST_DAY",
                1,
                1,
                strict(
                        a ->
                                OracleFormats.store(
                                        OracleMode.date(a[0])
                                                .withNano(0) // Oracle returns a DATE
                                                .with(TemporalAdjusters.lastDayOfMonth()))));
        add(
                c,
                "NEXT_DAY",
                2,
                2,
                strict(
                        a -> {
                            String day = a[1].toString().toUpperCase(Locale.ROOT);
                            for (DayOfWeek d : DayOfWeek.values()) {
                                if (d.name().startsWith(day.substring(0, 3))) {
                                    return OracleFormats.store(
                                            OracleMode.date(a[0])
                                                    .withNano(0)
                                                    .with(TemporalAdjusters.next(d)));
                                }
                            }
                            throw new SQLException("NEXT_DAY: unknown day " + day);
                        }));
        add(
                c,
                "MONTHS_BETWEEN",
                2,
                2,
                strict(
                        a -> {
                            LocalDateTime x = OracleMode.date(a[0]), y = OracleMode.date(a[1]);
                            double months =
                                    (x.getYear() - y.getYear()) * 12
                                            + x.getMonthValue()
                                            - y.getMonthValue();
                            boolean bothLast =
                                    x.getDayOfMonth() == x.toLocalDate().lengthOfMonth()
                                            && y.getDayOfMonth() == y.toLocalDate().lengthOfMonth();
                            if (x.getDayOfMonth() == y.getDayOfMonth() || bothLast) return months;
                            return months
                                    + (x.getDayOfMonth()
                                                    - y.getDayOfMonth()
                                                    + (x.toLocalTime().toSecondOfDay()
                                                                    - y.toLocalTime()
                                                                            .toSecondOfDay())
                                                            / 86400.0)
                                            / 31;
                        }));
        add(
                c,
                "TRUNC",
                1,
                2,
                strict(
                        a -> {
                            if (a[0] instanceof Long && (a.length == 1 || num(a[1]) >= 0)) {
                                return a[0];
                            }
                            if (a[0] instanceof Number) {
                                double f = Math.pow(10, a.length == 2 ? num(a[1]) : 0),
                                        v = dbl(a[0]) * f;
                                double r = (v < 0 ? Math.ceil(v) : Math.floor(v)) / f;
                                return r == Math.rint(r) ? (Object) (long) r : (Object) r;
                            }
                            LocalDateTime d = OracleMode.date(a[0]);
                            String unit =
                                    a.length == 2 ? a[1].toString().toUpperCase(Locale.ROOT) : "DD";
                            LocalDateTime day = d.toLocalDate().atStartOfDay();
                            if (unit.equals("DD")) return OracleFormats.store(day);
                            if (unit.equals("MM") || unit.equals("MONTH"))
                                return OracleFormats.store(day.withDayOfMonth(1));
                            if (unit.equals("YYYY") || unit.equals("YEAR"))
                                return OracleFormats.store(day.withDayOfYear(1));
                            throw OracleMode.unsupported("TRUNC unit " + unit);
                        }));
    }

    private static void sequences(Connection c) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute(
                    "CREATE TABLE IF NOT EXISTS oracle_sequences(name TEXT PRIMARY KEY, "
                            + "next_value INTEGER NOT NULL, step INTEGER NOT NULL, "
                            + "used INTEGER NOT NULL DEFAULT 0)");
            try (ResultSet r =
                    s.executeQuery(
                            "SELECT 1 FROM pragma_table_info('oracle_sequences') "
                                    + "WHERE name = 'used'")) {
                if (!r.next()) {
                    // a table of an earlier version: its sequences are taken as used
                    s.execute(
                            "ALTER TABLE oracle_sequences "
                                    + "ADD COLUMN used INTEGER NOT NULL DEFAULT 0");
                    s.execute("UPDATE oracle_sequences SET used = 1");
                }
            }
        } catch (SQLException e) {
            if ((e.getErrorCode() & 0xff) != 8)
                throw e; // SQLITE_READONLY: no sequences, rest works
        }
        Map<String, Long> current = new HashMap<>(); // CURRVAL is per session, as in Oracle
        add(
                c,
                "ora_nextval",
                1,
                1,
                a -> {
                    try (PreparedStatement p =
                            c.prepareStatement(
                                    "UPDATE oracle_sequences SET next_value = next_value + step,"
                                            + " used = 1 WHERE name = ? RETURNING next_value - step")) {
                        p.setString(1, a[0].toString());
                        try (ResultSet r = p.executeQuery()) {
                            if (!r.next())
                                throw new SQLException("sequence does not exist: " + a[0]);
                            long v = r.getLong(1);
                            current.put(a[0].toString(), v);
                            return v;
                        }
                    }
                });
        add(
                c,
                "ora_currval",
                1,
                1,
                a -> {
                    Long v = current.get(a[0].toString());
                    if (v == null) throw new SQLException("CURRVAL used before NEXTVAL: " + a[0]);
                    return v;
                });
    }

    private static void add(Connection c, String n, int min, int max, OracleMode.Body b)
            throws SQLException {
        OracleMode.add(c, n, min, max, b);
    }

    /** NULL in, NULL out. */
    private static OracleMode.Body strict(OracleMode.Body b) {
        return a -> Arrays.stream(a).anyMatch(Objects::isNull) ? null : b.apply(a);
    }

    private static String text(Object o) {
        if (o instanceof byte[]) { // RAW to text, as in Oracle
            return OracleMore.hex((byte[]) o);
        }
        return o == null ? "" : o.toString();
    }

    private static long num(Object o) {
        return o instanceof Number ? ((Number) o).longValue() : Long.parseLong(o.toString());
    }

    private static double dbl(Object o) {
        return o instanceof Number ? ((Number) o).doubleValue() : Double.parseDouble(o.toString());
    }

    private static Object[] sameType(Object[] a) {
        boolean numeric = a[0] instanceof Number;
        return Arrays.stream(a)
                .map(v -> numeric ? (v instanceof Number ? v : number(v)) : v.toString())
                .toArray();
    }

    /** A Long or Double, so that SQLite gets a number back and not text. */
    private static Number number(Object o) {
        BigDecimal d = decimal(o);
        try {
            return d.longValueExact();
        } catch (ArithmeticException e) {
            return d.doubleValue();
        }
    }

    private static BigDecimal decimal(Object o) {
        return new BigDecimal(o.toString().trim());
    }

    private static int compare(Object x, Object y) {
        return x instanceof Number
                ? decimal(x).compareTo(decimal(y))
                : x.toString().compareTo(y.toString());
    }

    private static String pad(Object[] a, boolean left) {
        if (Arrays.stream(a).anyMatch(Objects::isNull)) return null;
        String s = a[0].toString(), fill = a.length == 3 ? a[2].toString() : " ";
        int n = (int) Math.max(0, num(a[1]));
        if (s.length() >= n) return s.substring(0, n);
        String padding =
                String.join("", Collections.nCopies(n - s.length(), fill))
                        .substring(0, n - s.length());
        return left ? padding + s : s + padding;
    }

    private OracleExtras() {}
}
