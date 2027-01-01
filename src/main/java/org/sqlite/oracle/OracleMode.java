package org.sqlite.oracle;

import java.io.IOException;
import java.io.PushbackReader;
import java.io.Reader;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.time.LocalDateTime;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.sqlite.Function;

/** Partial Oracle compatibility for SQLite, meant for tests. Requires org.xerial:sqlite-jdbc. */
public final class OracleMode {

    /** Adds Oracle mode to a connection; SQL sent through the returned wrapper is translated. */
    public static Connection enable(Connection c) throws SQLException {
        register(c);
        OracleExtras.register(c);
        OracleMore.register(c);
        OracleDates.register(c);
        OracleStatistics.register(c);
        add(c, "TO_CLOB", 1, 1, a -> a[0] == null ? null : a[0].toString());
        add(
                c,
                "LENGTHB",
                1,
                1,
                a -> {
                    if (a[0] == null) return null;
                    if (a[0] instanceof byte[]) return (long) ((byte[]) a[0]).length;
                    return (long) a[0].toString().getBytes(StandardCharsets.UTF_8).length;
                });
        try (Statement s = c.createStatement()) {
            s.execute("CREATE TEMP VIEW IF NOT EXISTS dual AS SELECT 'X' AS dummy");
        }
        return wrap(Connection.class, c, null, null);
    }

    /* ---------- JDBC wrapper: translates SQL before the driver sees it ---------- */

    private static <T> T wrap(Class<T> type, Object target, Object connection, Object statement) {
        long[] merged = {-1}; // update count of a MERGE run through a plain Statement
        InvocationHandler h =
                (proxy, method, args) -> {
                    String name = method.getName();
                    if (connection != null && name.equals("getConnection")) return connection;
                    if (statement != null && name.equals("getStatement")) return statement;
                    if (merged[0] >= 0) {
                        if (name.equals("getUpdateCount")) return (int) merged[0];
                        if (name.equals("getLargeUpdateCount")) return merged[0];
                        if (name.equals("getResultSet")) return null;
                        if (name.equals("getMoreResults") || name.startsWith("execute")) {
                            merged[0] = -1;
                            if (name.equals("getMoreResults")) return false;
                        }
                    }
                    if (args != null
                            && args.length > 0
                            && args[0] instanceof String
                            && (name.startsWith("prepare")
                                    || name.startsWith("execute")
                                    || name.equals("addBatch"))
                            && OracleMerge.isMerge((String) args[0])) {
                        Object owner = connection != null ? connection : proxy;
                        if (name.equals("prepareStatement")) {
                            return OracleMerge.prepare(
                                    (Connection) target, owner, (String) args[0]);
                        }
                        if (!name.equals("execute")
                                && !name.equals("executeUpdate")
                                && !name.equals("executeLargeUpdate")) {
                            throw unsupported("MERGE through " + name);
                        }
                        closeResults((Statement) target);
                        Connection raw = ((Statement) target).getConnection();
                        try (PreparedStatement p =
                                OracleMerge.prepare(raw, owner, (String) args[0])) {
                            // executeLargeUpdate() is missing on the Android versions which are
                            // supported
                            long count = p.executeUpdate();
                            merged[0] = count;
                            if (name.equals("executeUpdate")) return (int) count;
                            if (name.equals("executeLargeUpdate")) return count;
                            return false;
                        }
                    }
                    if (args != null
                            && args.length > 0
                            && args[0] instanceof String
                            && (name.startsWith("prepare")
                                    || name.startsWith("execute")
                                    || name.equals("addBatch"))
                            && OracleModify.isModify((String) args[0])) {
                        if (!name.equals("execute")
                                && !name.equals("executeUpdate")
                                && !name.equals("executeLargeUpdate")) {
                            throw unsupported("ALTER TABLE MODIFY through " + name);
                        }
                        closeResults((Statement) target);
                        OracleModify.run(((Statement) target).getConnection(), (String) args[0]);
                        merged[0] = 0;
                        if (name.equals("executeUpdate")) return 0;
                        if (name.equals("executeLargeUpdate")) return 0L;
                        return false;
                    }
                    if (args != null
                            && args.length > 0
                            && args[0] instanceof String
                            && (name.startsWith("prepare")
                                    || name.startsWith("execute")
                                    || name.equals("addBatch"))
                            && OracleUnique.handles(
                                    target instanceof Connection
                                            ? (Connection) target
                                            : ((Statement) target).getConnection(),
                                    (String) args[0])) {
                        if (!name.equals("execute")
                                && !name.equals("executeUpdate")
                                && !name.equals("executeLargeUpdate")) {
                            throw unsupported("unique indexes through " + name);
                        }
                        closeResults((Statement) target);
                        OracleUnique.run(((Statement) target).getConnection(), (String) args[0]);
                        merged[0] = 0;
                        if (name.equals("executeUpdate")) return 0;
                        if (name.equals("executeLargeUpdate")) return 0L;
                        return false;
                    }
                    if (args != null
                            && args.length > 0
                            && args[0] instanceof String
                            && (name.startsWith("prepare")
                                    || name.startsWith("execute")
                                    || name.equals("addBatch"))) {
                        Connection raw =
                                target instanceof Connection
                                        ? (Connection) target
                                        : ((Statement) target).getConnection();
                        args[0] = translate((String) args[0], raw);
                    }
                    // Oracle treats an empty string as NULL, whichever setter is used
                    if (args != null && args.length >= 2) {
                        if ("".equals(args[1])
                                && (name.equals("setString")
                                        || name.equals("setNString")
                                        || name.equals("setObject"))) {
                            args[1] = null;
                        } else if (target instanceof PreparedStatement
                                && args[0] instanceof Integer
                                && args[1] instanceof Reader
                                && name.endsWith("CharacterStream")) {
                            PushbackReader reader = new PushbackReader((Reader) args[1]);
                            try {
                                int first = reader.read();
                                if (first < 0) {
                                    ((PreparedStatement) target).setString((Integer) args[0], null);
                                    return null;
                                }
                                reader.unread(first);
                            } catch (IOException e) {
                                throw new SQLException("Cannot read the character stream", e);
                            }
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
                        return wrap(r, result, owner, fromStatement ? proxy : null);
                    }
                    return result;
                };
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, h));
    }

    /** Ends the previous results of a statement which is about to run something itself. */
    private static void closeResults(Statement s) throws SQLException {
        s.execute("CREATE TEMP VIEW IF NOT EXISTS dual AS SELECT 'X' AS dummy");
    }

    /* ---------- SQL translation ---------- */

    // Strings, quoted identifiers and comments are single tokens, so they are never rewritten.
    private static final Pattern TOKEN =
            Pattern.compile(
                    "[xX]'[0-9a-fA-F]*'|'(?:[^']|'')*'|\"(?:[^\"]*+\"\")*+[^\"]*\"|--[^\\n"
                        + "]*|/\\*.*?\\*/|\\(\\s*\\+\\s*\\)|\\s+|[A-Za-z_][A-Za-z0-9_$#]*|\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?|\\.\\d+|<=|>=|<>|!=|==|\\|\\||<<|>>|[:@$?][A-Za-z0-9_]*|.",
                    Pattern.DOTALL);

    static String translate(String sql) throws SQLException {
        return translate(sql, null);
    }

    /** The connection, if any, is used to find the tables of unqualified columns. */
    static String translate(String sql, Connection c) throws SQLException {
        return rewriteCore(OracleRewrites.apply(sql, c));
    }

    static List<String> tokens(String sql) {
        List<String> t = new ArrayList<>();
        Matcher m = TOKEN.matcher(sql);
        while (m.find()) t.add(m.group());
        return t;
    }

    private static String rewriteCore(String sql) throws SQLException {
        List<String> out = tokens(sql);
        List<Integer> code = new ArrayList<>(); // positions of tokens that are not space or comment
        for (int i = 0; i < out.size(); i++) {
            String t = out.get(i);
            if (!(t.trim().isEmpty() || t.startsWith("--") || t.startsWith("/*"))) code.add(i);
        }
        for (int i = 0; i < code.size(); i++) {
            int p = code.get(i);
            String word = out.get(p).toUpperCase(Locale.ROOT);
            String next =
                    i + 1 < code.size() ? out.get(code.get(i + 1)).toUpperCase(Locale.ROOT) : "";
            if (word.startsWith("(") && word.contains("+"))
                throw unsupported("(+) in this position");
            if (word.equals("SYSDATE")) {
                out.set(p, "(datetime('now','localtime'))");
            } else if (word.equals("SYSTIMESTAMP")) {
                out.set(p, "(datetime('now','localtime','subsec'))");
            } else if (word.equals("SESSIONTIMEZONE") || word.equals("DBTIMEZONE")) {
                out.set(p, "ora_timezone()");
            } else if (word.equals("MINUS")) {
                out.set(p, "EXCEPT");
            } else if (word.equals("CONNECT") && next.equals("BY")) {
                throw unsupported("CONNECT BY, use WITH RECURSIVE");
            } else if (word.equals("MERGE") && next.equals("INTO")) {
                throw unsupported("MERGE here");
            }
        }
        return String.join("", out);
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
        add(c, name, minArgs, maxArgs, 0, body);
    }

    static void add(Connection c, String name, int minArgs, int maxArgs, int flags, Body body)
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
                },
                flags);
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
                    return OracleFormats.store(r);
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
        return OracleFormats.parseStored(v.toString());
    }

    private OracleMode() {}
}
