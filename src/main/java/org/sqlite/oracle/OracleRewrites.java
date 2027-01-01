package org.sqlite.oracle;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;
import java.util.regex.Pattern;

/** Token-level rewrites of Oracle syntax, applied before the core translation. */
final class OracleRewrites {

    static String apply(String sql, Connection connection) throws SQLException {
        List<String> t = new ArrayList<>(OracleMode.tokens(sql));
        t.removeIf(x -> x.startsWith("--") || x.startsWith("/*") && !x.startsWith("/*+"));
        t.replaceAll(x -> x.trim().isEmpty() ? " " : x.equals("''") ? "NULL" : x);
        List<String> c = new ArrayList<>(t);
        c.removeIf(" "::equals);
        if (c.isEmpty()) return sql;
        mainSequences(c);
        if (is(c, 0, "ALTER") && is(c, 1, "SEQUENCE")) return alterSequence(c, connection);
        if (is(c, 0, "CREATE") && is(c, 1, "SEQUENCE")) return createSequence(c);
        if (is(c, 0, "DROP") && is(c, 1, "SEQUENCE")) {
            return "DELETE FROM oracle_sequences WHERE name = '" + sequenceName(c, 2) + "'";
        }
        String statement = statements(c, connection);
        if (statement != null) return statement;
        OracleDates.literals(c);
        OracleOuterJoins.apply(c, connection);
        sequences(c);
        sysdateArithmetic(c);
        extract(c);
        listagg(c);
        OracleSyntax.nullOrdering(c);
        fetchFirst(c);
        boolean ddl = is(c, 0, "CREATE") || is(c, 0, "ALTER");
        if (ddl) {
            OracleSyntax.ddl(c);
            lengthChecks(c);
            OracleSyntax.defaults(c);
        }
        ratioToReport(c);
        // not in table definitions, which must not depend on the functions of this mode
        if (!ddl || c.stream().anyMatch("SELECT"::equalsIgnoreCase)) {
            OracleDates.arithmetic(c);
        } else {
            refuseDateArithmetic(c);
        }
        concat(c);
        OracleSyntax.rownum(c);
        OracleSyntax.quoteHashNames(c);
        return String.join(" ", c);
    }

    /** Whole statements which SQLite writes differently, or null. */
    private static String statements(List<String> c, Connection connection) throws SQLException {
        OracleSyntax.quoteHashNames(c);
        if (is(c, 0, "TRUNCATE") && is(c, 1, "TABLE")) {
            int end = c.size() > 3 && is(c, 3, ".") ? 5 : 3;
            if (c.size() < end) throw OracleMode.unsupported("this TRUNCATE");
            // Oracle TRUNCATE fires no trigger, which a DELETE would do
            if (connection != null && hasDeleteTrigger(connection, c.get(end - 1))) {
                throw OracleMode.unsupported("TRUNCATE of a table with DELETE triggers");
            }
            return "DELETE FROM " + String.join("", c.subList(2, end));
        }
        if (is(c, 0, "COMMENT") && is(c, 1, "ON")) {
            // accepted, but SQLite has nowhere to keep it
            return "CREATE TEMP VIEW IF NOT EXISTS dual AS SELECT 'X' AS dummy";
        }
        int i = is(c, 1, "OR") && is(c, 2, "REPLACE") ? 3 : 1;
        if (is(c, i, "PUBLIC")) i++;
        if (is(c, 0, "CREATE") && is(c, i, "SYNONYM") && is(c, i + 2, "FOR") && i + 3 < c.size()) {
            if (is(c, 1, "OR")) {
                throw OracleMode.unsupported("OR REPLACE SYNONYM, drop the synonym first");
            }
            // a view, so the synonym can be read but not written
            return "CREATE VIEW "
                    + c.get(i + 1)
                    + " AS SELECT * FROM "
                    + String.join("", c.subList(i + 3, c.size())).replace(";", "");
        }
        if (is(c, 0, "DROP") && is(c, i, "SYNONYM") && i + 1 < c.size()) {
            return "DROP VIEW " + c.get(i + 1);
        }
        return null;
    }

    private static boolean hasDeleteTrigger(Connection c, String table) throws SQLException {
        String name = table.startsWith("\"") ? table.substring(1, table.length() - 1) : table;
        String sql = "SELECT sql FROM %s WHERE type = 'trigger' AND tbl_name = ? COLLATE NOCASE";
        String all =
                String.format(sql, "sqlite_master")
                        + " UNION ALL "
                        + String.format(sql, "sqlite_temp_master");
        try (PreparedStatement p = c.prepareStatement(all)) {
            p.setString(1, name);
            p.setString(2, name);
            try (ResultSet r = p.executeQuery()) {
                Pattern delete = Pattern.compile("(?i)\\bDELETE\\s+ON\\b");
                while (r.next()) {
                    if (delete.matcher(r.getString(1)).find()) return true;
                }
                return false;
            }
        }
    }

    /**
     * Date arithmetic cannot be applied to table definitions, so refuse it there instead of letting
     * SQLite compute with the year.
     */
    private static void refuseDateArithmetic(List<String> c) throws SQLException {
        boolean date = false, operator = false;
        for (int i = 1; i < c.size(); i++) {
            String w = c.get(i);
            if (w.matches("'\\d{4}-\\d{2}-\\d{2}.*'") || w.equalsIgnoreCase("SYSDATE")) date = true;
            if ((w.equals("+") || w.equals("-"))
                    && c.get(i - 1).matches("[A-Za-z0-9_.\"')][\\s\\S]*")
                    && !c.get(i - 1).equalsIgnoreCase("DEFAULT")) operator = true;
        }
        if (date && operator) {
            throw OracleMode.unsupported("date arithmetic in a table definition");
        }
    }

    /** RATIO_TO_REPORT(x) OVER (w) -> x * 1.0 / sum(x) OVER (w) */
    private static void ratioToReport(List<String> c) throws SQLException {
        for (int i = 0; i + 1 < c.size(); i++) {
            if (!is(c, i, "RATIO_TO_REPORT") || !is(c, i + 1, "(")) continue;
            int close = closing(c, i + 1);
            if (!is(c, close + 1, "OVER") || !is(c, close + 2, "(")) {
                throw OracleMode.unsupported("this RATIO_TO_REPORT");
            }
            int end = closing(c, close + 2);
            String x = String.join(" ", c.subList(i + 1, close + 1));
            String window = String.join(" ", c.subList(close + 1, end + 1));
            // x and the window appear twice, which would add parameters
            if (c.subList(i, end + 1).stream().anyMatch(w -> w.matches("[?:@$].*"))) {
                throw OracleMode.unsupported("parameters in RATIO_TO_REPORT");
            }
            replace(c, i, end + 1, "( " + x + " * 1.0 / sum " + x + " " + window + " )");
        }
    }

    private static boolean is(List<String> c, int i, String word) {
        return i >= 0 && i < c.size() && c.get(i).equalsIgnoreCase(word);
    }

    private static void replace(List<String> c, int from, int to, String text) {
        c.subList(from, to).clear();
        c.add(from, text);
    }

    private static int closing(List<String> c, int open) throws SQLException {
        int depth = 0;
        for (int i = open; i < c.size(); i++) {
            if (c.get(i).equals("(")) depth++;
            if (c.get(i).equals(")") && --depth == 0) return i;
        }
        throw new SQLException("Unbalanced parentheses");
    }

    /** The name goes into a string literal, so only plain identifiers are accepted. */
    private static String sequenceName(List<String> c, int i) throws SQLException {
        if (i >= c.size() || !c.get(i).matches("[A-Za-z_][A-Za-z0-9_$#]*")) {
            throw OracleMode.unsupported("this sequence name");
        }
        return c.get(i).toUpperCase(Locale.ROOT);
    }

    private static String createSequence(List<String> c) throws SQLException {
        long start = 1, step = 1;
        int i = 3;
        while (i < c.size() && !c.get(i).equals(";")) {
            if (is(c, i, "START") && is(c, i + 1, "WITH")) {
                start = number(c, i + 2);
                i += c.get(i + 2).equals("-") ? 4 : 3;
            } else if (is(c, i, "INCREMENT") && is(c, i + 1, "BY")) {
                step = number(c, i + 2);
                i += c.get(i + 2).equals("-") ? 4 : 3;
            } else if (is(c, i, "NOCACHE")
                    || is(c, i, "NOCYCLE")
                    || is(c, i, "NOORDER")
                    || is(c, i, "ORDER")) i++;
            else if (is(c, i, "CACHE")) i += 2;
            else throw OracleMode.unsupported("sequence option " + c.get(i));
        }
        return "INSERT INTO oracle_sequences(name, next_value, step) VALUES ('"
                + sequenceName(c, 2)
                + "', "
                + start
                + ", "
                + step
                + ")";
    }

    /** Sequences live in the main database, so its name may qualify them. */
    private static void mainSequences(List<String> c) {
        for (int i = 1; i + 2 < c.size(); i++) {
            boolean named = is(c, i - 1, "SEQUENCE") || is(c, i - 1, "EXISTS");
            boolean used = i + 4 < c.size() && (is(c, i + 4, "NEXTVAL") || is(c, i + 4, "CURRVAL"));
            if (is(c, i, "main") && c.get(i + 1).equals(".") && (named || used)) {
                c.subList(i, i + 2).clear();
            }
        }
    }

    /** ALTER SEQUENCE [IF EXISTS] name [RESTART WITH n] [INCREMENT BY n] */
    private static String alterSequence(List<String> c, Connection connection) throws SQLException {
        boolean ifExists = is(c, 2, "IF") && is(c, 3, "EXISTS");
        int i = ifExists ? 4 : 2;
        String name = sequenceName(c, i++);
        Long restart = null, step = null;
        while (i < c.size() && !c.get(i).equals(";")) {
            boolean restarts = is(c, i, "RESTART") && is(c, i + 1, "WITH");
            if (restarts || is(c, i, "INCREMENT") && is(c, i + 1, "BY")) {
                if (restarts) restart = number(c, i + 2);
                else step = number(c, i + 2);
                i += c.get(i + 2).equals("-") ? 4 : 3;
            } else if (is(c, i, "NOCACHE") || is(c, i, "NOCYCLE") || is(c, i, "NOORDER")) {
                i++;
            } else throw OracleMode.unsupported("sequence option " + c.get(i));
        }
        if (restart == null && step == null) throw OracleMode.unsupported("this ALTER SEQUENCE");
        List<String> set = new ArrayList<>();
        if (restart != null) set.add("next_value = " + restart + ", used = 0");
        // the next value follows the last one by the new step
        else set.add("next_value = next_value + used * (" + step + " - step)");
        if (step != null) set.add("step = " + step);
        if (!ifExists && connection != null) {
            try (PreparedStatement p =
                    connection.prepareStatement("SELECT 1 FROM oracle_sequences WHERE name = ?")) {
                p.setString(1, name);
                try (ResultSet r = p.executeQuery()) {
                    if (!r.next()) throw new SQLException("ORA-02289: sequence does not exist");
                }
            }
        }
        return "UPDATE oracle_sequences SET "
                + String.join(", ", set)
                + " WHERE name = '"
                + name
                + "'";
    }

    private static long number(List<String> c, int i) throws SQLException {
        boolean negative = i < c.size() && c.get(i).equals("-");
        int digits = negative ? i + 1 : i;
        if (digits >= c.size() || !c.get(digits).matches("\\d{1,18}")) {
            throw OracleMode.unsupported("this sequence value");
        }
        long value = Long.parseLong(c.get(digits));
        return negative ? -value : value;
    }

    private static void sequences(List<String> c) throws SQLException {
        for (int i = 2; i < c.size(); i++) {
            if ((is(c, i, "NEXTVAL") || is(c, i, "CURRVAL")) && c.get(i - 1).equals(".")) {
                String call =
                        "ora_"
                                + c.get(i).toLowerCase(Locale.ROOT)
                                + "('"
                                + sequenceName(c, i - 2)
                                + "')";
                replace(c, i - 2, i + 1, call);
                i -= 2;
            }
        }
    }

    /** SYSDATE + n, SYSDATE - n and SYSDATE - n/m, in days. */
    private static void sysdateArithmetic(List<String> c) {
        for (int i = 0; i + 2 < c.size(); i++) {
            if (is(c, i, "SYSDATE")
                    && (c.get(i + 1).equals("+") || c.get(i + 1).equals("-"))
                    && c.get(i + 2).matches("\\d+")) {
                String days = c.get(i + 1) + c.get(i + 2);
                int end = i + 3;
                if (is(c, end, "/") && end + 1 < c.size() && c.get(end + 1).matches("\\d+")) {
                    days += "/" + c.get(end + 1) + ".0";
                    end += 2;
                }
                replace(c, i, end, "datetime(julianday('now','localtime') " + days + ")");
            }
        }
    }

    private static void extract(List<String> c) {
        Map<String, String> parts = new HashMap<>();
        parts.put("YEAR", "%Y");
        parts.put("MONTH", "%m");
        parts.put("DAY", "%d");
        for (int i = 0; i + 3 < c.size(); i++) {
            String format = parts.get(c.get(i + 2).toUpperCase(Locale.ROOT));
            if (is(c, i, "EXTRACT") && format != null && is(c, i + 3, "FROM")) {
                // EXTRACT(YEAR FROM x) -> ora_extract('%Y', x)
                c.subList(i, i + 4).clear();
                c.addAll(i, Arrays.asList("ora_extract", "(", "'" + format + "'", ","));
            }
        }
    }

    /** LISTAGG(x, sep) WITHIN GROUP (ORDER BY y) -> group_concat(x, sep ORDER BY y) */
    private static void listagg(List<String> c) throws SQLException {
        for (int i = 0; i < c.size(); i++) {
            if (!is(c, i, "LISTAGG")) continue;
            int close = closing(c, i + 1);
            if (!(is(c, close + 1, "WITHIN") && is(c, close + 2, "GROUP")))
                throw OracleMode.unsupported("this LISTAGG");
            int end = closing(c, close + 3);
            List<String> order = new ArrayList<>(c.subList(close + 4, end));
            c.subList(close, end + 1).clear();
            order.add(")");
            c.addAll(close, order);
            c.set(i, "group_concat");
        }
    }

    private static void fetchFirst(List<String> c) throws SQLException {
        for (int i = 0; i < c.size(); i++) {
            if (is(c, i, "FETCH") && (is(c, i + 1, "FIRST") || is(c, i + 1, "NEXT"))) {
                boolean counted = i + 2 < c.size() && c.get(i + 2).matches("\\d+|\\?\\d*");
                int r = counted ? i + 3 : i + 2;
                if (!((is(c, r, "ROW") || is(c, r, "ROWS")) && is(c, r + 1, "ONLY"))) {
                    throw OracleMode.unsupported("this FETCH clause");
                }
                String n = counted ? c.get(i + 2) : "1";
                int from = i;
                String offset = "";
                if ((is(c, i - 1, "ROWS") || is(c, i - 1, "ROW")) && is(c, i - 3, "OFFSET")) {
                    offset = " OFFSET " + c.get(i - 2);
                    from = i - 3;
                }
                if (n.equals("?") && offset.contains("?"))
                    throw OracleMode.unsupported("two parameters in OFFSET/FETCH");
                replace(c, from, r + 2, "LIMIT " + n + offset);
            }
        }
    }

    /** SQLite ignores VARCHAR2(20), so add a CHECK constraint that enforces it. */
    private static void lengthChecks(List<String> c) {
        for (int i = 1; i + 3 < c.size(); i++) {
            if ((is(c, i, "VARCHAR2")
                            || is(c, i, "NVARCHAR2")
                            || is(c, i, "CHAR")
                            || is(c, i, "VARCHAR"))
                    && c.get(i + 1).equals("(")
                    && !is(c, i - 1, "AS")) {
                boolean chars = is(c, i, "NVARCHAR2") || is(c, i + 3, "CHAR");
                if (is(c, i + 3, "CHAR") || is(c, i + 3, "BYTE")) c.remove(i + 3);
                String column = c.get(i - 1);
                if (!column.startsWith("\"")) column = "\"" + column + "\""; // may be a keyword
                String value = chars ? column : "CAST ( " + column + " AS BLOB )";
                c.add(i + 4, "CHECK ( length ( " + value + " ) <= " + c.get(i + 2) + " )");
            }
        }
    }

    /** a || b -> ora_concat(a, b), because in Oracle a NULL operand counts as an empty string. */
    private static void concat(List<String> c) throws SQLException {
        for (int i = 1; i + 1 < c.size(); i++) {
            if (!c.get(i).equals("||")) continue;
            int from = leftStart(c, i - 1);
            int to = rightEnd(c, i + 1);
            String left = String.join(" ", c.subList(from, i));
            String right = String.join(" ", c.subList(i + 1, to));
            replace(c, from, to, "ora_concat ( " + left + " , " + right + " )");
            i = from;
        }
    }

    private static boolean name(String s) {
        return s.matches("[A-Za-z_\"][\\s\\S]*")
                && !Arrays.asList(
                                "SELECT",
                                "WHERE",
                                "AND",
                                "OR",
                                "IN",
                                "VALUES",
                                "NOT",
                                "THEN",
                                "ELSE",
                                "WHEN",
                                "ON",
                                "SET",
                                "BY",
                                "LIKE",
                                "BETWEEN",
                                "CASE",
                                "IS",
                                "DISTINCT")
                        .contains(s.toUpperCase(Locale.ROOT));
    }

    private static final List<String> ARITHMETIC = Arrays.asList("+", "-", "*", "/");

    private static boolean endsOperand(String s) {
        return s.equals(")")
                || s.equalsIgnoreCase("END")
                || s.matches("[0-9.'?:@$][\\s\\S]*")
                || name(s);
    }

    /** Everything to the left of || at the same or higher precedence, including unary signs. */
    private static int leftStart(List<String> c, int last) throws SQLException {
        int i = operandStart(c, last);
        while (i > 0 && ARITHMETIC.contains(c.get(i - 1))) {
            if (i > 1 && endsOperand(c.get(i - 2))) {
                i = operandStart(c, i - 2);
            } else {
                i--; // unary sign
            }
        }
        return i;
    }

    /** One signed term to the right of ||, with any * and / that follow it. */
    static int rightEnd(List<String> c, int first) throws SQLException {
        int i = signedEnd(c, first);
        while (i + 1 < c.size() && (c.get(i).equals("*") || c.get(i).equals("/"))) {
            i = signedEnd(c, i + 1);
        }
        return i;
    }

    private static int signedEnd(List<String> c, int i) throws SQLException {
        while (i + 1 < c.size() && (c.get(i).equals("-") || c.get(i).equals("+"))) i++;
        return operandEnd(c, i);
    }

    static int operandStart(List<String> c, int last) throws SQLException {
        int i = last;
        if (is(c, i, "END")) {
            for (int depth = 0; i >= 0; i--) {
                if (is(c, i, "END")) depth++;
                if (is(c, i, "CASE") && --depth == 0) return i;
            }
            throw OracleMode.unsupported("this || expression");
        }
        if (c.get(i).equals(")")) {
            for (int depth = 0; i >= 0; i--) {
                if (c.get(i).equals(")")) depth++;
                if (c.get(i).equals("(") && --depth == 0) break;
            }
            return i > 0 && name(c.get(i - 1)) ? i - 1 : i;
        }
        while (i >= 2 && c.get(i - 1).equals(".")) i -= 2;
        return i;
    }

    private static int operandEnd(List<String> c, int first) throws SQLException {
        int i = first;
        if (is(c, i, "CASE")) {
            for (int depth = 0; i < c.size(); i++) {
                if (is(c, i, "CASE")) depth++;
                if (is(c, i, "END") && --depth == 0) return i + 1;
            }
            throw OracleMode.unsupported("this || expression");
        }
        if (c.get(i).equals("(")) return closing(c, i) + 1;
        while (i + 2 < c.size() && c.get(i + 1).equals(".")) i += 2;
        return i + 1 < c.size() && c.get(i + 1).equals("(") ? closing(c, i + 1) + 1 : i + 1;
    }

    private OracleRewrites() {}
}
