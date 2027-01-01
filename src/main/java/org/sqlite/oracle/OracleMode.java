package org.sqlite.oracle;

import org.sqlite.Function;

import java.io.PushbackReader;
import java.io.Reader;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.*;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Partial Oracle compatibility for SQLite, meant for tests. Requires org.xerial:sqlite-jdbc. */
public final class OracleMode {

    private static final DateTimeFormatter STORED =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** Adds Oracle mode to a connection; SQL sent through the returned wrapper is translated. */
    public static Connection enable(Connection c) throws SQLException {
        register(c);
        OracleExtras.register(c);
        try (Statement s = c.createStatement()) {
            s.execute("CREATE TEMP VIEW IF NOT EXISTS dual AS SELECT 'X' AS dummy");
        }
        return wrap(Connection.class, c, null, null);
    }

    /* ---------- JDBC wrapper: translates SQL before the driver sees it ---------- */

    private static <T> T wrap(Class<T> type, Object target, Object connection, Object statement) {
        InvocationHandler h =
                (proxy, method, args) -> {
                    String name = method.getName();
                    if (connection != null && name.equals("getConnection")) return connection;
                    if (statement != null && name.equals("getStatement")) return statement;
                    if (args != null
                            && args.length > 0
                            && args[0] instanceof String
                            && (name.startsWith("prepare")
                                    || name.startsWith("execute")
                                    || name.equals("addBatch"))) {
                        args[0] = translate((String) args[0]);
                    }
                    // Oracle treats an empty string as NULL, whichever setter is used
                    if (args != null && args.length >= 2) {
                        if ("".equals(args[1])
                                && (name.equals("setString")
                                        || name.equals("setNString")
                                        || name.equals("setObject"))) {
                            args[1] = null;
                        } else if (args[0] instanceof Integer
                                && args[1] instanceof Reader
                                && name.endsWith("CharacterStream")) {
                            PushbackReader reader = new PushbackReader((Reader) args[1]);
                            int first = reader.read();
                            if (first < 0) {
                                ((PreparedStatement) target).setString((Integer) args[0], null);
                                return null;
                            }
                            reader.unread(first);
                            args[1] = reader;
                        }
                    }
                    Object result;
                    try {
                        result = method.invoke(target, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                    if (result == null) return null;
                    Class<?> r = method.getReturnType();
                    Object owner = connection != null ? connection : proxy;
                    if (r == Statement.class
                            || r == PreparedStatement.class
                            || r == CallableStatement.class
                            || r == DatabaseMetaData.class) {
                        return wrap(r, result, owner, null);
                    }
                    if (r == ResultSet.class) {
                        boolean fromStatement = proxy instanceof Statement;
                        return wrap(r, result, null, fromStatement ? proxy : null);
                    }
                    return result;
                };
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, h));
    }

    /* ---------- SQL translation ---------- */

    // Strings, quoted identifiers and comments are single tokens, so they are never rewritten.
    private static final Pattern TOKEN =
            Pattern.compile(
                    "[xX]'[0-9a-fA-F]*'|'(?:[^']|'')*'|\"[^\"]*\"|--[^\\n"
                        + "]*|/\\*.*?\\*/|\\(\\s*\\+\\s*\\)|\\s+|[A-Za-z_][A-Za-z0-9_$#]*|\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?|\\.\\d+|<=|>=|<>|!=|==|\\|\\||<<|>>|[:@$?][A-Za-z0-9_]*|.",
                    Pattern.DOTALL);

    static String translate(String sql) throws SQLException {
        return rewriteCore(OracleRewrites.apply(sql));
    }

    static List<String> tokens(String sql) {
        List<String> t = new ArrayList<>();
        Matcher m = TOKEN.matcher(sql);
        while (m.find()) t.add(m.group());
        return t;
    }

    private static String rewriteCore(String sql) throws SQLException {
        List<String> out = new ArrayList<>();
        List<Integer> code = new ArrayList<>(); // positions of tokens that are not space or comment
        Matcher m = TOKEN.matcher(sql);
        while (m.find()) {
            String t = m.group();
            if (!(t.trim().isEmpty() || t.startsWith("--") || t.startsWith("/*")))
                code.add(out.size());
            out.add(t);
        }
        int rownum = -1;
        for (int i = 0; i < code.size(); i++) {
            int p = code.get(i);
            String word = out.get(p).toUpperCase(Locale.ROOT);
            String next =
                    i + 1 < code.size() ? out.get(code.get(i + 1)).toUpperCase(Locale.ROOT) : "";
            if (word.startsWith("(") && word.contains("+"))
                throw unsupported("(+) outer join, use LEFT JOIN");
            if (word.equals("SYSDATE")) {
                out.set(p, "(datetime('now','localtime'))");
            } else if (word.equals("SYSTIMESTAMP")) {
                out.set(p, "(datetime('now','localtime','subsec'))");
            } else if (word.equals("MINUS")) {
                out.set(p, "EXCEPT");
            } else if (word.equals("CONNECT") && next.equals("BY")) {
                throw unsupported("CONNECT BY, use WITH RECURSIVE");
            } else if (word.equals("MERGE") && next.equals("INTO")) {
                throw unsupported("MERGE");
            } else if (word.equals("ROWNUM")) {
                if (rownum >= 0) throw unsupported("more than one ROWNUM");
                rownum = i;
            }
        }
        return rownum < 0 ? String.join("", out) : rewriteRownum(out, code, rownum);
    }

    /**
     * Only handles a trailing "WHERE|AND ROWNUM <[=] n" on a plain SELECT; anything else is
     * refused.
     */
    private static String rewriteRownum(List<String> out, List<Integer> code, int r)
            throws SQLException {
        List<String> words =
                code.stream()
                        .map(p -> out.get(p).toUpperCase(Locale.ROOT))
                        .collect(Collectors.toList());
        int end = words.size();
        if (words.get(end - 1).equals(";")) end--;
        boolean ok =
                words.get(0).equals("SELECT")
                        && r > 0
                        && r + 3 == end
                        && (words.get(r - 1).equals("WHERE") || words.get(r - 1).equals("AND"))
                        && (words.get(r + 1).equals("<=") || words.get(r + 1).equals("<"))
                        && words.get(r + 2).matches("\\d{1,18}");
        List<String> changesMeaning =
                Arrays.asList(
                        "OR",
                        "ORDER",
                        "GROUP",
                        "DISTINCT",
                        "UNION",
                        "INTERSECT",
                        "MINUS",
                        "EXCEPT",
                        "COUNT",
                        "SUM",
                        "AVG",
                        "MIN",
                        "MAX");
        if (!ok || outer(words).stream().anyMatch(changesMeaning::contains))
            throw unsupported("this use of ROWNUM");
        long n = Long.parseLong(words.get(r + 2));
        if (words.get(r + 1).equals("<")) n = Math.max(0, n - 1);
        return String.join("", out.subList(0, code.get(r - 1))).trim() + " LIMIT " + n;
    }

    private static List<String> outer(List<String> words) {
        List<String> top = new ArrayList<>();
        int depth = 0;
        for (String w : words) {
            if (w.equals(")")) depth--;
            if (depth == 0) top.add(w);
            if (w.equals("(")) depth++;
        }
        return top;
    }

    static SQLException unsupported(String what) {
        return new SQLFeatureNotSupportedException("Oracle mode does not support " + what);
    }

    /* ---------- Functions ---------- */

    interface Body {
        Object apply(Object[] a) throws SQLException;
    }

    static void add(Connection c, String name, int minArgs, int maxArgs, Body body)
            throws SQLException {
        Function.create(
                c,
                name,
                new Function() {
                    @Override
                    protected void xFunc() throws SQLException {
                        int n = args();
                        if (n < minArgs || n > maxArgs)
                            throw new SQLException(name + ": wrong number of arguments");
                        Object[] a = new Object[n];
                        for (int i = 0; i < n; i++) {
                            int type = value_type(i);
                            if (type == 1) a[i] = value_long(i);
                            else if (type == 2) a[i] = value_double(i);
                            else if (type == 3) a[i] = value_text(i);
                            else if (type == 4) a[i] = value_blob(i);
                        }
                        Object v;
                        try {
                            v = body.apply(a);
                        } catch (RuntimeException e) {
                            throw new SQLException(name + ": " + e.getMessage());
                        }
                        if (v == null) result();
                        else if (v instanceof Long) result((long) (Long) v);
                        else if (v instanceof Double) result((double) (Double) v);
                        else if (v instanceof byte[]) result((byte[]) v);
                        else if (v.toString().isEmpty()) result(); // Oracle: '' is NULL
                        else result(v.toString());
                    }
                });
    }

    private static void register(Connection c) throws SQLException {
        add(c, "NVL", 2, 2, a -> a[0] != null ? a[0] : a[1]);
        add(c, "NVL2", 3, 3, a -> a[0] != null ? a[1] : a[2]);
        add(
                c,
                "DECODE",
                3,
                255,
                a -> {
                    int i = 1;
                    for (; i + 1 < a.length; i += 2) {
                        if (same(a[0], a[i])) return a[i + 1];
                    }
                    return i < a.length ? a[i] : null;
                });
        add(
                c,
                "TO_NUMBER",
                1,
                1,
                a -> {
                    if (a[0] == null) return null;
                    String s = a[0].toString().trim();
                    return s.matches("[+-]?\\d+")
                            ? (Object) Long.parseLong(s)
                            : (Object) Double.parseDouble(s);
                });
        add(
                c,
                "TO_CHAR",
                1,
                2,
                a -> {
                    if (a[0] == null) return null;
                    if (a.length == 1) return a[0].toString();
                    return a[1] == null ? null : date(a[0]).format(format(a[1].toString()));
                });
        add(
                c,
                "TO_DATE",
                2,
                2,
                a -> {
                    if (a[0] == null || a[1] == null) return null;
                    DateTimeFormatter f = format(a[1].toString());
                    String pattern = a[1].toString().toUpperCase(Locale.ROOT);
                    LocalDateTime d =
                            pattern.contains("HH24")
                                    ? LocalDateTime.parse(a[0].toString(), f)
                                    : LocalDate.parse(a[0].toString(), f).atStartOfDay();
                    return d.format(STORED);
                });
        add(
                c,
                "ADD_MONTHS",
                2,
                2,
                a -> {
                    if (a[0] == null || a[1] == null) return null;
                    LocalDateTime d = date(a[0]);
                    LocalDateTime r = d.plusMonths(Long.parseLong(a[1].toString()));
                    // Oracle keeps month-end dates at month end
                    if (d.getDayOfMonth() == d.toLocalDate().lengthOfMonth()) {
                        r = r.withDayOfMonth(r.toLocalDate().lengthOfMonth());
                    }
                    return r.format(STORED);
                });
    }

    private static boolean same(Object x, Object y) {
        if (x == null || y == null) return x == y; // DECODE treats NULL = NULL
        if (x instanceof Number && y instanceof Number) {
            return ((Number) x).doubleValue() == ((Number) y).doubleValue();
        }
        return x.toString().equals(y.toString());
    }

    static LocalDateTime date(Object v) {
        String s = v.toString();
        return s.length() == 10
                ? LocalDate.parse(s).atStartOfDay()
                : LocalDateTime.parse(s, STORED);
    }

    private static DateTimeFormatter format(String oracle) throws SQLException {
        Matcher m =
                Pattern.compile("YYYY|HH24|MM|DD|MI|SS|[-/:. ]|.")
                        .matcher(oracle.toUpperCase(Locale.ROOT));
        StringBuilder java = new StringBuilder();
        while (m.find()) {
            String t = m.group();
            if (t.equals("YYYY")) java.append("yyyy");
            else if (t.equals("DD")) java.append("dd");
            else if (t.equals("HH24")) java.append("HH");
            else if (t.equals("MI")) java.append("mm");
            else if (t.equals("SS")) java.append("ss");
            else if (t.equals("MM")) java.append("MM");
            else if ("-/:. ".contains(t)) java.append('\'').append(t).append('\'');
            else throw unsupported("date format " + oracle);
        }
        return DateTimeFormatter.ofPattern(java.toString());
    }

    private OracleMode() {}
}
