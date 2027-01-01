package org.sqlite.oracle;

import java.io.InputStream;
import java.io.Reader;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.*;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * MERGE is run as up to three statements inside a savepoint: a check for ambiguous matches, an
 * UPDATE of the matched rows and an INSERT of the others. Rows to delete are remembered before the
 * changes and deleted after the INSERT, which must still see them as matched.
 */
final class OracleMerge {

    private static final Pattern NUMBERED = Pattern.compile("\\?(\\d+)");

    private final String correlatedCheck; // for targets without a rowid

    // a private name, not to touch a temporary table of the application
    private final String rows = "ora_merge_" + UUID.randomUUID().toString().replace("-", "");
    private String targetName;
    private final List<String> updatedWithDelete = new ArrayList<>();

    final String check;
    final List<String> changes = new ArrayList<>();
    final List<Boolean> counted = new ArrayList<>(); // whether a change adds to the update count

    static boolean isMerge(String sql) {
        List<String> c = words(sql);
        return c.size() > 1
                && c.get(0).equalsIgnoreCase("MERGE")
                && c.get(1).equalsIgnoreCase("INTO");
    }

    private static List<String> words(String sql) {
        List<String> c = OracleMode.tokens(sql);
        c.removeIf(x -> x.trim().isEmpty() || x.startsWith("--") || x.startsWith("/*"));
        return c;
    }

    OracleMerge(String sql) throws SQLException {
        List<String> c = words(sql);
        if (!c.isEmpty() && c.get(c.size() - 1).equals(";")) c.remove(c.size() - 1);
        int parameter = 0;
        for (int i = 0; i < c.size(); i++) {
            if (c.get(i).equals("?")) c.set(i, "?" + ++parameter);
        }

        int using = find(c, 2, "USING");
        String target = c.get(2);
        int i = 3;
        while (i < using && c.get(i).equals(".")) {
            target += "." + c.get(i + 1);
            i += 2;
        }
        targetName = target;
        String alias = c.get(using - 1); // the name itself when there is no alias
        int on = find(c, using, "ON");
        String source = join(c, using + 1, on);
        int open = on + 1;
        if (!c.get(open).equals("(")) throw fail();
        int close = closing(c, open);
        String condition = join(c, open, close + 1);

        String update = null, insert = null;
        String matched = null; // the condition on the rows to remember for the deletion
        String deletion = null;
        boolean deleteOnly = false, hasMatched = false;
        for (int w = close + 1; w < c.size(); ) {
            int next = nextWhen(c, w + 1);
            if (is(c, w, "WHEN") && is(c, w + 1, "MATCHED") && is(c, w + 2, "THEN")) {
                if (hasMatched) throw OracleMode.unsupported("two WHEN MATCHED branches");
                hasMatched = true;
                if (is(c, w + 3, "DELETE")) {
                    deleteOnly = true;
                    matched = "";
                    if (is(c, w + 4, "WHERE")) matched = " AND ( " + join(c, w + 5, next) + " )";
                    else if (w + 4 != next) throw fail();
                    deletion = "";
                } else {
                    if (!is(c, w + 3, "UPDATE") || !is(c, w + 4, "SET")) throw fail();
                    int delete = top(c, w + 5, next, "DELETE");
                    int end = delete < 0 ? next : delete;
                    int where = top(c, w + 5, end, "WHERE");
                    List<String> set = new ArrayList<>(c.subList(w + 5, where < 0 ? end : where));
                    unqualify(set);
                    String filter = where < 0 ? "" : " AND ( " + join(c, where + 1, end) + " )";
                    update =
                            "UPDATE "
                                    + target
                                    + " AS "
                                    + alias
                                    + " SET "
                                    + String.join(" ", set)
                                    + " FROM "
                                    + source
                                    + " WHERE "
                                    + condition
                                    + filter;
                    if (delete >= 0) {
                        if (!is(c, delete + 1, "WHERE")) throw fail();
                        checkOnColumns(c.subList(open, close + 1), set, alias);
                        for (int k = 1; k < set.size(); k++) {
                            if (set.get(k).equals("=")) updatedWithDelete.add(set.get(k - 1));
                        }
                        matched = filter;
                        // evaluated with the updated values
                        deletion =
                                " AND EXISTS ( SELECT 1 FROM "
                                        + source
                                        + " WHERE "
                                        + condition
                                        + " AND ( "
                                        + join(c, delete + 2, next)
                                        + " ) )";
                    }
                }
            } else if (is(c, w, "WHEN")
                    && is(c, w + 1, "NOT")
                    && is(c, w + 2, "MATCHED")
                    && is(c, w + 3, "THEN")
                    && is(c, w + 4, "INSERT")) {
                int columns = w + 5;
                int afterColumns = c.get(columns).equals("(") ? closing(c, columns) + 1 : columns;
                if (!is(c, afterColumns, "VALUES")) throw fail();
                int values = afterColumns + 1;
                int end = closing(c, values);
                List<String> names = new ArrayList<>(c.subList(columns, afterColumns));
                unqualify(names);
                String where = "";
                if (is(c, end + 1, "WHERE")) where = " AND ( " + join(c, end + 2, next) + " )";
                else if (end + 1 != next) throw fail();
                insert =
                        "INSERT INTO "
                                + target
                                + " "
                                + String.join(" ", names)
                                + " SELECT "
                                + join(c, values + 1, end)
                                + " FROM "
                                + source
                                + " WHERE NOT EXISTS ( SELECT 1 FROM "
                                + target
                                + " AS "
                                + alias
                                + " WHERE "
                                + condition
                                + " )"
                                + where;
            } else {
                throw fail();
            }
            w = next;
        }
        if (matched != null) {
            add(
                    "INSERT INTO "
                            + rows
                            + " SELECT "
                            + alias
                            + " . rowid FROM "
                            + target
                            + " AS "
                            + alias
                            + " , "
                            + source
                            + " WHERE "
                            + condition
                            + matched,
                    false);
        }
        if (update != null) add(update, true);
        if (insert != null) add(insert, true);
        if (deletion != null) {
            add(
                    "DELETE FROM "
                            + target
                            + " AS "
                            + alias
                            + " WHERE "
                            + alias
                            + " . rowid IN ( SELECT r FROM "
                            + rows
                            + " )"
                            + deletion,
                    deleteOnly);
        }
        if (changes.isEmpty()) throw fail();
        check =
                !hasMatched
                        ? null
                        : OracleMode.translate(
                                "SELECT 1 FROM "
                                        + target
                                        + " AS "
                                        + alias
                                        + " , "
                                        + source
                                        + " WHERE "
                                        + condition
                                        + " GROUP BY "
                                        + alias
                                        + " . rowid HAVING count ( * ) > 1");
        correlatedCheck =
                !hasMatched
                        ? null
                        : OracleMode.translate(
                                "SELECT 1 FROM "
                                        + target
                                        + " AS "
                                        + alias
                                        + " WHERE ( SELECT count ( * ) FROM "
                                        + source
                                        + " WHERE "
                                        + condition
                                        + " ) > 1 LIMIT 1");
    }

    private void add(String sql, boolean count) throws SQLException {
        changes.add(OracleMode.translate(sql));
        counted.add(count);
    }

    /** As in Oracle (ORA-38104), DELETE WHERE needs the ON columns to keep their values. */
    private static void checkOnColumns(List<String> condition, List<String> set, String alias)
            throws SQLException {
        int depth = 0;
        for (int i = 0; i + 1 < set.size(); i++) {
            if (set.get(i).equals("(")) depth++;
            if (set.get(i).equals(")")) depth--;
            if (depth != 0 || !set.get(i + 1).equals("=")) continue;
            for (int j = 0; j < condition.size(); j++) {
                if (condition.get(j).equalsIgnoreCase(set.get(i))
                        && (j < 2
                                || !condition.get(j - 1).equals(".")
                                || condition.get(j - 2).equalsIgnoreCase(alias))) {
                    throw new SQLException(
                            "ORA-38104: columns referenced in the ON clause cannot be updated: "
                                    + set.get(i));
                }
            }
        }
    }

    private boolean deletes() {
        return counted.contains(false);
    }

    private void dropRows(Connection c) throws SQLException {
        if (deletes() && !c.isClosed()) {
            try (Statement s = c.createStatement()) {
                s.execute("DROP TABLE IF EXISTS temp." + rows);
            }
        }
    }

    private String createRows() {
        return "CREATE TEMP TABLE IF NOT EXISTS " + rows + "(r INTEGER)";
    }

    /** Rows to delete are found by rowid, so the UPDATE must not change it. */
    private void checkRowidKept(Connection c) throws SQLException {
        if (updatedWithDelete.isEmpty()) return;
        List<String> keys = new ArrayList<>(Arrays.asList("rowid", "_rowid_", "oid"));
        int dot = targetName.lastIndexOf('.');
        String schema = dot < 0 ? "" : targetName.substring(0, dot + 1);
        String pragma = "PRAGMA " + schema + "table_info(" + targetName.substring(dot + 1) + ")";
        try (Statement s = c.createStatement();
                ResultSet r = s.executeQuery(pragma)) {
            String key = null;
            int size = 0;
            while (r.next()) {
                if (r.getInt("pk") == 0) continue;
                size++;
                if ("INTEGER".equalsIgnoreCase(r.getString("type"))) key = r.getString("name");
            }
            if (size == 1 && key != null) keys.add(key);
        }
        for (String column : updatedWithDelete) {
            String name =
                    column.startsWith("\"") ? column.substring(1, column.length() - 1) : column;
            if (keys.stream().anyMatch(name::equalsIgnoreCase)) {
                throw OracleMode.unsupported(
                        "DELETE in a MERGE which updates the integer primary key");
            }
        }
    }

    private static SQLException fail() {
        return OracleMode.unsupported("this MERGE statement");
    }

    private static boolean is(List<String> c, int i, String word) {
        return i < c.size() && c.get(i).equalsIgnoreCase(word);
    }

    private static String join(List<String> c, int from, int to) {
        return String.join(" ", c.subList(from, to));
    }

    private static int closing(List<String> c, int open) throws SQLException {
        int depth = 0;
        for (int i = open; i < c.size(); i++) {
            if (c.get(i).equals("(")) depth++;
            if (c.get(i).equals(")") && --depth == 0) return i;
        }
        throw fail();
    }

    /** The first occurrence of the word outside parentheses and CASE, or -1. */
    private static int top(List<String> c, int from, int to, String word) {
        int depth = 0;
        for (int i = from; i < to; i++) {
            if (c.get(i).equals("(") || is(c, i, "CASE")) depth++;
            else if (c.get(i).equals(")") || is(c, i, "END")) depth--;
            else if (depth == 0 && is(c, i, word)) return i;
        }
        return -1;
    }

    private static int find(List<String> c, int from, String word) throws SQLException {
        int i = top(c, from, c.size(), word);
        if (i < 0) throw fail();
        return i;
    }

    private static int nextWhen(List<String> c, int from) {
        int i = top(c, from, c.size(), "WHEN");
        return i < 0 ? c.size() : i;
    }

    /** SQLite does not allow "alias.column" as the column being written. */
    private static void unqualify(List<String> list) {
        int depth = 0;
        for (int i = 0; i + 2 < list.size(); i++) {
            String w = list.get(i);
            if (w.equals("(")) depth++;
            if (w.equals(")")) depth--;
            boolean start = i == 0 || list.get(i - 1).equals(",") || list.get(i - 1).equals("(");
            boolean column =
                    start
                            && list.get(i + 1).equals(".")
                            && (depth == 0 && i + 3 < list.size() && list.get(i + 3).equals("=")
                                    || depth == 1 && list.get(0).equals("("));
            if (column) list.subList(i, i + 2).clear();
        }
    }

    /* ---------- execution ---------- */

    private static int parameters(String sql) {
        int max = 0;
        for (String token : OracleMode.tokens(sql)) { // a string literal is one token
            Matcher m = NUMBERED.matcher(token);
            if (m.matches()) max = Math.max(max, Integer.parseInt(m.group(1)));
        }
        return max;
    }

    private static OracleMerge parse(String sql) throws SQLException {
        try {
            return new OracleMerge(sql);
        } catch (IndexOutOfBoundsException e) {
            throw fail(); // the statement ends too early
        }
    }

    /** A PreparedStatement that binds and runs all the parts of the MERGE. */
    static PreparedStatement prepare(Connection raw, Object wrapper, String sql)
            throws SQLException {
        OracleMerge merge = parse(sql);
        List<String> parts = new ArrayList<>(merge.changes);
        if (merge.check != null) parts.add(0, merge.check);
        List<PreparedStatement> statements = new ArrayList<>();
        List<Integer> counts = new ArrayList<>();
        if (merge.deletes()) {
            merge.checkRowidKept(raw);
            try (Statement temp = raw.createStatement()) {
                temp.execute(merge.createRows());
            }
        }
        try {
            for (String part : parts) {
                PreparedStatement statement;
                try {
                    statement = raw.prepareStatement(part);
                } catch (SQLException e) {
                    String message = String.valueOf(e.getMessage());
                    if (!part.equals(merge.check) || !message.contains("rowid")) {
                        if (merge.deletes() && message.contains("rowid")) {
                            throw OracleMode.unsupported("DELETE in MERGE without a rowid");
                        }
                        throw e;
                    }
                    part = merge.correlatedCheck;
                    statement = raw.prepareStatement(part);
                }
                statements.add(statement);
                counts.add(parameters(part));
            }
        } catch (SQLException e) {
            for (PreparedStatement p : statements) p.close();
            merge.dropRows(raw);
            throw e;
        }
        Handler h = new Handler(raw, wrapper, statements, counts, merge);
        return (PreparedStatement)
                Proxy.newProxyInstance(
                        PreparedStatement.class.getClassLoader(),
                        new Class<?>[] {PreparedStatement.class},
                        h);
    }

    /**
     * Runs a statement returned by prepare() and returns the full row count, without
     * executeLargeUpdate(), which is missing on the Android versions which are supported.
     */
    static long run(PreparedStatement merge) throws SQLException {
        return ((Handler) Proxy.getInvocationHandler(merge)).run();
    }

    private static final class Handler implements InvocationHandler {
        private final Connection raw;
        private final Object wrapper;
        private final List<PreparedStatement> statements;
        private final List<Integer> counts;
        private final boolean checked;
        private final OracleMerge merge;
        private final Map<Integer, Object[]> bound = new TreeMap<>();
        private final List<Map<Integer, Object[]>> batch = new ArrayList<>();
        private long updated = -1;

        Handler(
                Connection raw,
                Object wrapper,
                List<PreparedStatement> statements,
                List<Integer> counts,
                OracleMerge merge) {
            this.raw = raw;
            this.wrapper = wrapper;
            this.statements = statements;
            this.counts = counts;
            this.checked = merge.check != null;
            this.merge = merge;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            if (name.startsWith("set") && args.length >= 2 && args[0] instanceof Integer) {
                bind(method, args);
                return null;
            }
            switch (name) {
                case "executeUpdate":
                    return (int) run();
                case "executeLargeUpdate":
                    return run();
                case "execute":
                    run();
                    return false;
                case "getUpdateCount":
                    return (int) updated;
                case "getLargeUpdateCount":
                    return updated;
                case "getResultSet":
                    return null;
                case "getParameterMetaData":
                    // the part with the highest ?NNN knows about every parameter
                    int widest = counts.indexOf(Collections.max(counts));
                    return statements.get(widest).getParameterMetaData();
                case "getMoreResults":
                    updated = -1;
                    return false;
                case "getConnection":
                    return wrapper;
                case "executeQuery":
                    throw new SQLException("MERGE does not return a result set");
                case "addBatch":
                    batch.add(new TreeMap<>(bound));
                    return null;
                case "clearBatch":
                    batch.clear();
                    return null;
                case "executeBatch":
                    return executeBatch();
                case "executeLargeBatch":
                    return Arrays.stream(executeBatch()).asLongStream().toArray();
                case "clearParameters":
                    bound.clear();
                    for (PreparedStatement p : statements) p.clearParameters();
                    return null;
                case "close":
                    for (PreparedStatement p : statements) p.close();
                    merge.dropRows(raw);
                    return null;
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == args[0];
                default:
                    return call(statements.get(0), method, args);
            }
        }

        private void bind(Method method, Object[] args) throws Throwable {
            Object[] values = args.clone();
            if (values[1] instanceof InputStream || values[1] instanceof Reader) {
                throw OracleMode.unsupported("stream parameters in MERGE");
            }
            if ("".equals(values[1])) values[1] = null; // Oracle: '' is NULL
            int index = (Integer) values[0];
            boolean used = false;
            for (int i = 0; i < statements.size(); i++) {
                if (index <= counts.get(i)) {
                    call(statements.get(i), method, values);
                    used = true;
                }
            }
            if (!used) throw new SQLException("Parameter index out of range: " + index);
            bound.put(index, new Object[] {method, values});
        }

        private static Object call(Object target, Method method, Object[] args) throws Throwable {
            try {
                return method.invoke(target, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        }

        private int[] executeBatch() throws Throwable {
            List<Map<Integer, Object[]>> entries = new ArrayList<>(batch);
            batch.clear();
            Map<Integer, Object[]> current = new TreeMap<>(bound);
            int[] results = new int[entries.size()];
            int i = 0;
            try {
                for (; i < results.length; i++) {
                    rebind(entries.get(i));
                    results[i] = (int) run();
                }
            } catch (SQLException e) {
                throw new BatchUpdateException(
                        e.getMessage(),
                        e.getSQLState(),
                        e.getErrorCode(),
                        Arrays.copyOf(results, i),
                        e);
            } finally {
                rebind(current);
            }
            return results;
        }

        private void rebind(Map<Integer, Object[]> values) throws Throwable {
            bound.clear();
            for (PreparedStatement p : statements) p.clearParameters();
            for (Object[] b : values.values()) bind((Method) b[0], (Object[]) b[1]);
        }

        private long run() throws SQLException {
            try (Statement s = raw.createStatement()) {
                s.execute("SAVEPOINT ora_merge");
                boolean done = false;
                try {
                    int i = 0;
                    if (checked) {
                        try (ResultSet r = statements.get(i++).executeQuery()) {
                            if (r.next()) {
                                throw new SQLException(
                                        "ORA-30926: several source rows match one target row");
                            }
                        }
                    }
                    long total = 0;
                    boolean deletes = merge.deletes();
                    if (deletes) {
                        s.execute(merge.createRows()); // a rollback may have removed it
                        s.execute("DELETE FROM temp." + merge.rows);
                    }
                    for (int change = 0; i < statements.size(); i++, change++) {
                        int count = statements.get(i).executeUpdate();
                        if (merge.counted.get(change)) total += count;
                    }
                    if (deletes) s.execute("DELETE FROM temp." + merge.rows);
                    done = true;
                    return updated = total;
                } finally {
                    if (!done) s.execute("ROLLBACK TO ora_merge");
                    s.execute("RELEASE ora_merge");
                }
            }
        }
    }
}
