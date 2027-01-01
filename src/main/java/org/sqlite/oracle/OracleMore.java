package org.sqlite.oracle;

import org.sqlite.Function;

import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.*;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Conversion, RAW, regular expression and aggregate functions. */
final class OracleMore {

    static void register(Connection c) throws SQLException {
        dates(c);
        raw(c);
        regex(c);
        add(c, "NANVL", 2, 2, a -> a[0]); // SQLite has no NaN
        add(
                c,
                "WIDTH_BUCKET",
                4,
                4,
                strict(
                        a -> {
                            double v = dbl(a[0]), low = dbl(a[1]), high = dbl(a[2]);
                            long n = (long) dbl(a[3]);
                            if (n < 1 || n == Long.MAX_VALUE || n != dbl(a[3]) || low == high) {
                                throw new SQLException("WIDTH_BUCKET: invalid bounds or count");
                            }
                            double position = (v - low) / (high - low);
                            if (position < 0) return 0L;
                            return position >= 1 ? n + 1 : (long) (position * n) + 1;
                        }));
        Function.create(c, "MEDIAN", new Median(), 1, 0);
    }

    private static void dates(Connection c) throws SQLException {
        add(
                c,
                "TO_CHAR",
                1,
                2,
                strict(
                        a -> {
                            if (a.length == 1) return a[0].toString();
                            String model = a[1].toString();
                            if (OracleFormats.isNumberModel(model)) {
                                return OracleFormats.format(
                                        new BigDecimal(a[0].toString().trim()), model);
                            }
                            return OracleFormats.format(
                                    OracleMode.date(a[0]), offset(a[0].toString()), model);
                        }));
        add(
                c,
                "TO_DATE",
                1,
                2,
                strict(
                        a -> {
                            LocalDateTime d =
                                    a.length == 1
                                            ? OracleMode.date(a[0])
                                            : parse(a).toLocalDateTime();
                            return OracleFormats.store(d.withNano(0));
                        }));
        add(
                c,
                "TO_TIMESTAMP",
                1,
                2,
                strict(
                        a ->
                                OracleFormats.store(
                                        a.length == 1
                                                ? OracleMode.date(a[0])
                                                : parse(a).toLocalDateTime())));
        add(
                c,
                "TO_TIMESTAMP_TZ",
                1,
                2,
                strict(
                        a -> {
                            OffsetDateTime d =
                                    a.length == 2
                                            ? parse(a)
                                            : OffsetDateTime.of(
                                                    OracleMode.date(a[0]), offset(a[0].toString()));
                            String id = d.getOffset().getId();
                            return OracleFormats.store(d.toLocalDateTime())
                                    + " "
                                    + (id.equals("Z") ? "+00:00" : id);
                        }));
        add(c, "ora_timezone", 0, 0, a -> offset("").getId().replace("Z", "+00:00"));
    }

    private static OffsetDateTime parse(Object[] a) throws SQLException {
        return OracleFormats.parse(a[0].toString(), a[1].toString(), offset(""));
    }

    /** The offset written at the end of a stored value, else the local one. */
    private static ZoneOffset offset(String value) {
        Matcher m = Pattern.compile(" ([+-]\\d\\d:\\d\\d)$").matcher(value);
        return m.find()
                ? ZoneOffset.of(m.group(1))
                : ZoneId.systemDefault().getRules().getOffset(Instant.now());
    }

    private static void raw(Connection c) throws SQLException {
        add(c, "HEXTORAW", 1, 1, strict(a -> bytes(a[0].toString())));
        add(
                c,
                "RAWTOHEX",
                1,
                1,
                strict(
                        a ->
                                hex(
                                        a[0] instanceof byte[]
                                                ? (byte[]) a[0]
                                                : a[0].toString()
                                                        .getBytes(StandardCharsets.UTF_8))));
        // the built-in replace() returns NULL when the replacement is NULL
        OracleMode.add(
                c,
                "replace",
                2,
                3,
                org.sqlite.Function.FLAG_DETERMINISTIC,
                a -> {
                    if (a[0] == null) return null;
                    String source = a[0].toString();
                    if (a[1] == null || a[1].toString().isEmpty()) return source;
                    String replacement = a.length < 3 || a[2] == null ? "" : a[2].toString();
                    return source.replace(a[1].toString(), replacement);
                });
        add(
                c,
                "SYS_GUID",
                0,
                0,
                a -> {
                    UUID u = UUID.randomUUID();
                    return ByteBuffer.allocate(16)
                            .putLong(u.getMostSignificantBits())
                            .putLong(u.getLeastSignificantBits())
                            .array();
                });
        add(
                c,
                "ASCIISTR",
                1,
                1,
                strict(
                        a -> {
                            StringBuilder b = new StringBuilder();
                            for (char ch : a[0].toString().toCharArray()) {
                                if (ch < 128 && ch != '\\') b.append(ch);
                                else b.append(String.format("\\%04X", (int) ch));
                            }
                            return b.toString();
                        }));
        add(
                c,
                "UNISTR",
                1,
                1,
                strict(
                        a -> {
                            Matcher m =
                                    Pattern.compile("\\\\([0-9a-fA-F]{4}|\\\\)")
                                            .matcher(a[0].toString());
                            StringBuffer b = new StringBuffer();
                            while (m.find()) {
                                String g = m.group(1);
                                String ch =
                                        g.equals("\\")
                                                ? g
                                                : String.valueOf((char) Integer.parseInt(g, 16));
                                m.appendReplacement(b, Matcher.quoteReplacement(ch));
                            }
                            return m.appendTail(b).toString();
                        }));
    }

    static String hex(byte[] bytes) {
        StringBuilder b = new StringBuilder();
        for (byte x : bytes) b.append(String.format("%02X", x & 0xff));
        return b.toString();
    }

    private static byte[] bytes(String hex) throws SQLException {
        if (!hex.matches("([0-9a-fA-F]{2})*|[0-9a-fA-F]([0-9a-fA-F]{2})*")) {
            throw new SQLException("HEXTORAW: not a hexadecimal string");
        }
        if (hex.length() % 2 != 0) hex = "0" + hex;
        byte[] b = new byte[hex.length() / 2];
        for (int i = 0; i < b.length; i++) {
            b[i] = (byte) Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
        }
        return b;
    }

    private static void regex(Connection c) throws SQLException {
        // REGEXP_LIKE(source, pattern [, flags])
        add(
                c,
                "REGEXP_LIKE",
                2,
                3,
                strict(
                        a ->
                                pattern(a[1], a.length > 2 ? a[2] : null)
                                                .matcher(a[0].toString())
                                                .find()
                                        ? 1L
                                        : 0L));
        // REGEXP_COUNT(source, pattern [, position [, flags]])
        add(
                c,
                "REGEXP_COUNT",
                2,
                4,
                strict(
                        a -> {
                            Matcher m =
                                    pattern(a[1], a.length > 3 ? a[3] : null)
                                            .matcher(a[0].toString());
                            int from = position(a, 2, a[0].toString());
                            long n = 0;
                            for (boolean ok = from >= 0 && m.find(from); ok; ok = m.find()) n++;
                            return n;
                        }));
        // REGEXP_SUBSTR(source, pattern [, position [, occurrence [, flags [, group]]]])
        add(
                c,
                "REGEXP_SUBSTR",
                2,
                6,
                strict(
                        a -> {
                            Matcher m =
                                    pattern(a[1], a.length > 4 ? a[4] : null)
                                            .matcher(a[0].toString());
                            if (!find(m, position(a, 2, a[0].toString()), arg(a, 3, 1))) {
                                return null;
                            }
                            return m.group((int) arg(a, 5, 0));
                        }));
        // REGEXP_INSTR(source, pattern [, position [, occurrence [, after [, flags]]]])
        add(
                c,
                "REGEXP_INSTR",
                2,
                6,
                strict(
                        a -> {
                            Matcher m =
                                    pattern(a[1], a.length > 5 ? a[5] : null)
                                            .matcher(a[0].toString());
                            if (!find(m, position(a, 2, a[0].toString()), arg(a, 3, 1))) {
                                return 0L;
                            }
                            int found = arg(a, 4, 0) == 0 ? m.start() : m.end();
                            return a[0].toString().codePointCount(0, found) + 1L;
                        }));
        // REGEXP_REPLACE(source, pattern [, replacement [, position [, occurrence [, flags]]]])
        add(
                c,
                "REGEXP_REPLACE",
                2,
                6,
                a -> {
                    if (a[0] == null || a[1] == null) return a[0];
                    String source = a[0].toString();
                    String replacement =
                            a.length < 3 || a[2] == null
                                    ? ""
                                    : a[2].toString()
                                            .replace("$", "\\$")
                                            .replaceAll("\\\\(\\d)", "\\$$1");
                    Matcher m = pattern(a[1], a.length > 5 ? a[5] : null).matcher(source);
                    int from = position(a, 3, source);
                    long occurrence = arg(a, 4, 0), n = 0;
                    StringBuffer b = new StringBuffer();
                    for (boolean ok = from >= 0 && m.find(from); ok; ok = m.find()) {
                        n++;
                        if (occurrence == 0 || n == occurrence) {
                            m.appendReplacement(b, replacement);
                        }
                    }
                    return m.appendTail(b).toString();
                });
    }

    private static Pattern pattern(Object regex, Object flags) throws SQLException {
        int f = 0;
        for (char ch : (flags == null ? "" : flags.toString()).toCharArray()) {
            if (ch == 'i') f |= Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;
            else if (ch == 'c') f &= ~Pattern.CASE_INSENSITIVE;
            else if (ch == 'n') f |= Pattern.DOTALL;
            else if (ch == 'm') f |= Pattern.MULTILINE;
            else if (ch == 'x') f |= Pattern.COMMENTS;
            else throw new SQLException("unknown regular expression flag: " + ch);
        }
        return Pattern.compile(regex.toString(), f);
    }

    private static long arg(Object[] a, int i, long otherwise) {
        return i < a.length ? (long) dbl(a[i]) : otherwise;
    }

    /** Java index of the one-based start position, or -1 when it is past the end. */
    private static int position(Object[] a, int i, String source) throws SQLException {
        long p = arg(a, i, 1);
        if (p < 1) throw new SQLException("the start position must be at least 1");
        return p - 1 > source.codePointCount(0, source.length())
                ? -1
                : source.offsetByCodePoints(0, (int) (p - 1));
    }

    private static boolean find(Matcher m, int from, long occurrence) {
        if (from < 0 || occurrence < 1 || !m.find(from)) return false;
        for (long n = 1; n < occurrence; n++) {
            if (!m.find()) return false;
        }
        return true;
    }

    /** MEDIAN of the non-NULL values. */
    private static final class Median extends Function.Aggregate {
        private List<BigDecimal> values = new ArrayList<>();
        private int negative, positive; // infinities, which BigDecimal cannot hold

        @Override
        protected void xStep() throws SQLException {
            int type = value_type(0);
            if (type == 1) {
                values.add(BigDecimal.valueOf(value_long(0)));
            } else if (type == 2) {
                double v = value_double(0);
                if (v == Double.NEGATIVE_INFINITY) negative++;
                else if (v == Double.POSITIVE_INFINITY) positive++;
                else values.add(BigDecimal.valueOf(v));
            } else if (type != 5) { // 5 is NULL
                values.add(new BigDecimal(value_text(0).trim()));
            }
        }

        @Override
        protected void xFinal() throws SQLException {
            int n = negative + values.size() + positive;
            if (n == 0) {
                result();
                return;
            }
            Collections.sort(values);
            int low = (n - 1) / 2, high = n / 2;
            if (low < negative || high >= negative + values.size()) {
                result((at(low) + at(high)) / 2);
                return;
            }
            BigDecimal median =
                    values.get(low - negative)
                            .add(values.get(high - negative))
                            .divide(BigDecimal.valueOf(2));
            try {
                result(median.longValueExact());
            } catch (ArithmeticException e) {
                result(median.doubleValue());
            }
        }

        private double at(int i) {
            if (i < negative) return Double.NEGATIVE_INFINITY;
            if (i >= negative + values.size()) return Double.POSITIVE_INFINITY;
            return values.get(i - negative).doubleValue();
        }

        @Override
        public Object clone() throws CloneNotSupportedException {
            Median copy = (Median) super.clone();
            copy.values = new ArrayList<>();
            return copy;
        }
    }

    private static void add(Connection c, String n, int min, int max, OracleMode.Body b)
            throws SQLException {
        OracleMode.add(c, n, min, max, b);
    }

    private static OracleMode.Body strict(OracleMode.Body b) {
        return a -> Arrays.stream(a).anyMatch(Objects::isNull) ? null : b.apply(a);
    }

    private static double dbl(Object o) {
        return o instanceof Number ? ((Number) o).doubleValue() : Double.parseDouble(o.toString());
    }

    private OracleMore() {}
}
