package org.sqlite.oracle;

import java.sql.*;
import java.util.*;

/**
 * Rewrites the Oracle outer join operator {@code (+)} into LEFT JOIN, following the rules of the
 * same feature in H2: only in a WHERE clause, one outer joined table per predicate, no OR, no mix
 * with ANSI outer joins.
 */
final class OracleOuterJoins {

    private static final List<String> SET_OPERATORS =
            Arrays.asList("UNION", "INTERSECT", "MINUS", "EXCEPT");
    private static final List<String> WHERE_END =
            Arrays.asList(
                    "GROUP", "ORDER", "HAVING", "CONNECT", "START", "FETCH", "OFFSET", "WINDOW",
                    "LIMIT", "FOR");
    private static final List<String> JOIN_WORDS =
            Arrays.asList("JOIN", "INNER", "CROSS", "LEFT", "RIGHT", "FULL", "NATURAL");

    /** Words of a predicate which are not column references. */
    private static final List<String> KEYWORDS =
            Arrays.asList(
                    "AND",
                    "OR",
                    "NOT",
                    "IS",
                    "NULL",
                    "LIKE",
                    "GLOB",
                    "REGEXP",
                    "IN",
                    "BETWEEN",
                    "ESCAPE",
                    "CASE",
                    "WHEN",
                    "THEN",
                    "ELSE",
                    "END",
                    "CAST",
                    "AS",
                    "TEXT",
                    "INTEGER",
                    "REAL",
                    "NUMERIC",
                    "BLOB",
                    "NUMBER",
                    "VARCHAR",
                    "VARCHAR2",
                    "CHAR",
                    "DATE",
                    "TIMESTAMP",
                    "INTERVAL",
                    "COLLATE",
                    "NOCASE",
                    "BINARY",
                    "RTRIM",
                    "TRUE",
                    "FALSE",
                    "CURRENT_DATE",
                    "CURRENT_TIME",
                    "CURRENT_TIMESTAMP",
                    "SYSDATE",
                    "SYSTIMESTAMP",
                    "SESSIONTIMEZONE",
                    "DBTIMEZONE",
                    "ROWNUM",
                    "EXISTS",
                    "SELECT");

    /** A table or subquery of a FROM clause. */
    private static final class Item {
        List<String> tokens;
        String alias; // the alias or the table name, null for an unnamed subquery
        String schema; // only for a table without alias
        List<String> columns;
        boolean described;
    }

    private final Connection connection;

    private OracleOuterJoins(Connection connection) {
        this.connection = connection;
    }

    /** Rewrites every query block of {@code c} which uses the operator. */
    static void apply(List<String> c, Connection connection) throws SQLException {
        if (c.stream().noneMatch(OracleOuterJoins::marker)) return;
        // parameters are numbered, because predicates are moved
        numberParameters(c);
        OracleOuterJoins joins = new OracleOuterJoins(connection);
        // from the last SELECT to the first one, so that subqueries are done first
        for (int i = c.size() - 1; i >= 0; i--) {
            if (up(c.get(i)).equals("SELECT")) joins.block(c, i);
        }
        if (c.stream().anyMatch(OracleOuterJoins::marker)) {
            throw OracleMode.unsupported("(+) in this position");
        }
    }

    /** Gives each parameter the number SQLite would give it at its original position. */
    private static void numberParameters(List<String> c) {
        Map<String, Integer> names = new HashMap<>();
        int highest = 0;
        for (int i = 0; i < c.size(); i++) {
            String t = c.get(i);
            if (t.equals("?")) {
                c.set(i, "?" + ++highest);
            } else if (t.matches("\\?\\d{1,9}")) {
                highest = Math.max(highest, Integer.parseInt(t.substring(1)));
            } else if (t.matches("[:@$][A-Za-z0-9_]+")) {
                Integer number = names.get(t);
                if (number == null) names.put(t, number = ++highest);
                c.set(i, "?" + number);
            }
        }
    }

    private static boolean marker(String t) {
        return t.startsWith("(") && t.length() > 1 && t.endsWith(")") && t.contains("+");
    }

    private static String up(String s) {
        return s.toUpperCase(Locale.ROOT);
    }

    private static String plain(String s) {
        return up(s.startsWith("\"") ? s.substring(1, s.length() - 1) : s);
    }

    private static boolean identifier(String s) {
        return s.matches("[A-Za-z_\"][\\s\\S]*");
    }

    private void block(List<String> c, int select) throws SQLException {
        int from = -1, where = -1, whereEnd = -1, end = c.size(), depth = 0;
        for (int i = select + 1; i < c.size(); i++) {
            String w = up(c.get(i));
            if (w.equals("(")) depth++;
            else if (w.equals(")") && depth-- == 0) end = i;
            else if (depth == 0 && (w.equals(";") || SET_OPERATORS.contains(w))) end = i;
            else if (depth == 0 && w.equals("FROM") && from < 0) from = i;
            else if (depth == 0 && w.equals("WHERE") && where < 0) where = i;
            else if (depth == 0 && where >= 0 && whereEnd < 0 && WHERE_END.contains(w)) {
                whereEnd = i;
            }
            if (end == i) break;
        }
        if (from < 0 || where < 0) return;
        if (whereEnd < 0) whereEnd = end;
        List<String> condition = c.subList(where + 1, whereEnd);
        if (condition.stream().noneMatch(OracleOuterJoins::marker)) return;

        List<Item> items = new ArrayList<>();
        List<List<String>> inner = new ArrayList<>(); // ON conditions of inner joins
        fromClause(c.subList(from + 1, where), items, inner);

        List<List<String>> remaining = new ArrayList<>();
        Map<Item, List<List<String>>> on = new HashMap<>();
        Map<Item, Set<Item>> dependencies = new HashMap<>();
        Map<List<String>, Item> local = new LinkedHashMap<>();
        List<List<String>> predicates = new ArrayList<>();
        split(new ArrayList<>(condition), predicates);
        for (List<String> predicate : predicates) {
            if (predicate.stream().noneMatch(OracleOuterJoins::marker)) {
                remaining.add(predicate);
                continue;
            }
            Set<Item> outer = new LinkedHashSet<>();
            Set<Item> others = new LinkedHashSet<>();
            List<String> stripped = columns(predicate, items, outer, others);
            if (outer.size() != 1) {
                throw OracleMode.unsupported("(+) on more than one table in a predicate");
            }
            Item table = outer.iterator().next();
            if (others.contains(table)) {
                throw OracleMode.unsupported("(+) missing on a column of the outer joined table");
            }
            if (others.isEmpty()) {
                local.put(stripped, table);
            } else {
                on.computeIfAbsent(table, k -> new ArrayList<>()).add(stripped);
                dependencies.computeIfAbsent(table, k -> new HashSet<>()).addAll(others);
            }
        }
        // without a join predicate the operator has no effect
        local.forEach((p, table) -> on.getOrDefault(table, remaining).add(p));
        remaining.addAll(inner);

        List<Item> order = new ArrayList<>(items);
        order.removeIf(dependencies::containsKey);
        while (order.size() < items.size()) {
            Item next = null;
            for (Item item : items) {
                if (!order.contains(item) && order.containsAll(dependencies.get(item))) {
                    next = item;
                    break;
                }
            }
            if (next == null) {
                throw OracleMode.unsupported("tables which are outer joined to each other");
            }
            order.add(next);
        }

        List<String> joined = new ArrayList<>();
        for (Item item : order) {
            boolean outer = dependencies.containsKey(item);
            if (outer) joined.addAll(Arrays.asList("LEFT", "JOIN"));
            else if (!joined.isEmpty()) joined.add(",");
            joined.addAll(item.tokens);
            if (outer) {
                joined.add("ON");
                and(joined, on.get(item));
            }
        }
        List<String> rest = new ArrayList<>();
        if (!remaining.isEmpty()) {
            rest.add("WHERE");
            and(rest, remaining);
        }
        c.subList(where, whereEnd).clear();
        c.addAll(where, rest);
        c.subList(from + 1, where).clear();
        c.addAll(from + 1, joined);
        if (!order.equals(items)) expandStar(c, select, from, items);
    }

    /** SELECT * keeps the column order of the FROM clause. */
    private static void expandStar(List<String> c, int select, int from, List<Item> items)
            throws SQLException {
        int depth = 0;
        for (int i = select + 1; i < from; i++) {
            String w = c.get(i);
            if (w.equals("(")) depth++;
            else if (w.equals(")")) depth--;
            String before = up(c.get(i - 1));
            if (depth != 0
                    || !w.equals("*")
                    || !(before.equals("SELECT")
                            || before.equals("DISTINCT")
                            || before.equals("ALL")
                            || before.equals(","))) {
                continue;
            }
            List<String> all = new ArrayList<>();
            for (Item item : items) {
                if (item.alias == null) {
                    throw OracleMode.unsupported("* with (+) and a subquery without alias");
                }
                if (!all.isEmpty()) all.add(",");
                all.addAll(Arrays.asList(item.alias, ".", "*"));
            }
            c.remove(i);
            c.addAll(i, all);
            from += all.size() - 1;
            i += all.size() - 1;
        }
    }

    private static void and(List<String> to, List<List<String>> predicates) {
        for (int i = 0; i < predicates.size(); i++) {
            if (i > 0) to.add("AND");
            List<String> p = predicates.get(i);
            boolean parentheses = predicates.size() > 1 && hasOr(p);
            if (parentheses) to.add("(");
            to.addAll(p);
            if (parentheses) to.add(")");
        }
    }

    private static boolean hasOr(List<String> p) {
        int depth = 0;
        for (String t : p) {
            if (t.equals("(")) depth++;
            else if (t.equals(")")) depth--;
            else if (depth == 0 && t.equalsIgnoreCase("OR")) return true;
        }
        return false;
    }

    private static void fromClause(List<String> c, List<Item> items, List<List<String>> inner)
            throws SQLException {
        int i = 0;
        while (i < c.size()) {
            Item item = new Item();
            int start = i;
            if (c.get(i).equals("(")) {
                int depth = 0;
                do {
                    if (c.get(i).equals("(")) depth++;
                    else if (c.get(i).equals(")")) depth--;
                    i++;
                } while (depth > 0 && i < c.size());
                if (i < start + 3 || !up(c.get(start + 1)).matches("SELECT|WITH")) {
                    throw OracleMode.unsupported("(+) with a parenthesized join");
                }
            } else {
                if (i + 2 < c.size() && c.get(i + 1).equals(".")) {
                    item.schema = c.get(i);
                    i += 2;
                }
                item.alias = c.get(i++);
            }
            if (i < c.size() && up(c.get(i)).equals("AS")) i++;
            if (i < c.size()
                    && identifier(c.get(i))
                    && !up(c.get(i)).equals("ON")
                    && !JOIN_WORDS.contains(up(c.get(i)))) {
                item.alias = c.get(i++);
                item.schema = null;
            }
            item.tokens = new ArrayList<>(c.subList(start, i));
            items.add(item);
            if (i >= c.size()) break;
            String w = up(c.get(i));
            if (w.equals("ON")) {
                int from = ++i, depth = 0;
                for (; i < c.size(); i++) {
                    String t = up(c.get(i));
                    if (t.equals("(")) depth++;
                    else if (t.equals(")")) depth--;
                    else if (depth == 0 && (t.equals(",") || JOIN_WORDS.contains(t))) break;
                }
                inner.add(new ArrayList<>(c.subList(from, i)));
                if (i >= c.size()) break;
                w = up(c.get(i));
            }
            if (w.equals(",") || w.equals("JOIN")) i++;
            else if ((w.equals("INNER") || w.equals("CROSS"))
                    && i + 1 < c.size()
                    && up(c.get(i + 1)).equals("JOIN")) i += 2;
            else throw OracleMode.unsupported("(+) combined with this FROM clause");
        }
    }

    /** Splits a condition into the operands of its AND operators. */
    private static void split(List<String> c, List<List<String>> to) {
        if (hasOr(c)) {
            to.add(c);
            return;
        }
        int depth = 0, cases = 0, start = 0;
        boolean between = false;
        List<List<String>> parts = new ArrayList<>();
        for (int i = 0; i < c.size(); i++) {
            String w = up(c.get(i));
            if (w.equals("(")) depth++;
            else if (w.equals(")")) depth--;
            else if (w.equals("CASE")) cases++;
            else if (w.equals("END")) cases--;
            else if (depth == 0 && cases == 0 && w.equals("BETWEEN")) between = true;
            else if (depth == 0 && cases == 0 && w.equals("AND")) {
                if (between) {
                    between = false;
                } else {
                    parts.add(new ArrayList<>(c.subList(start, i)));
                    start = i + 1;
                }
            }
        }
        parts.add(new ArrayList<>(c.subList(start, c.size())));
        for (List<String> part : parts) {
            if (enclosed(part)) split(new ArrayList<>(part.subList(1, part.size() - 1)), to);
            else to.add(part);
        }
    }

    private static boolean enclosed(List<String> c) {
        if (c.size() < 2 || !c.get(0).equals("(") || up(c.get(1)).equals("SELECT")) return false;
        int depth = 0;
        for (int i = 0; i < c.size(); i++) {
            if (c.get(i).equals("(")) depth++;
            else if (c.get(i).equals(")") && --depth == 0) return i == c.size() - 1;
        }
        return false;
    }

    /** Finds the tables of a predicate, and returns it without the operators. */
    private List<String> columns(
            List<String> predicate, List<Item> items, Set<Item> outer, Set<Item> others)
            throws SQLException {
        List<String> result = new ArrayList<>();
        boolean correlated = false;
        for (int i = 0; i < predicate.size(); i++) {
            String t = predicate.get(i);
            if (marker(t)) throw OracleMode.unsupported("(+) on anything but a column");
            if (up(t).equals("OR")) throw OracleMode.unsupported("(+) with OR");
            if (up(t).equals("SELECT")) throw OracleMode.unsupported("(+) with a subquery");
            result.add(t);
            if (!identifier(t)) continue;
            List<String> chain = new ArrayList<>();
            chain.add(t);
            while (i + 2 < predicate.size() && predicate.get(i + 1).equals(".")) {
                chain.add(predicate.get(i + 2));
                result.add(".");
                result.add(predicate.get(i + 2));
                i += 2;
            }
            boolean marked = i + 1 < predicate.size() && marker(predicate.get(i + 1));
            if (marked) i++;
            else if (i + 1 < predicate.size() && predicate.get(i + 1).equals("(")) continue;
            Item item = chain.size() > 1 ? qualified(chain, items) : unqualified(t, items);
            if (marked) {
                if (item == null) throw new SQLException("Column not found: " + t);
                outer.add(item);
            } else if (item != null) {
                others.add(item);
            } else if (chain.size() > 1 || !KEYWORDS.contains(up(t))) {
                correlated = true;
            }
        }
        if (correlated && !outer.isEmpty()) {
            throw OracleMode.unsupported("(+) in a predicate with a correlation column");
        }
        return result;
    }

    private static Item qualified(List<String> chain, List<Item> items) {
        String table = plain(chain.get(chain.size() - 2));
        String schema = chain.size() > 2 ? plain(chain.get(chain.size() - 3)) : null;
        for (Item item : items) {
            if (item.alias != null
                    && plain(item.alias).equals(table)
                    && (schema == null
                            || item.schema == null
                            || plain(item.schema).equals(schema))) {
                return item;
            }
        }
        return null;
    }

    private Item unqualified(String column, List<Item> items) throws SQLException {
        Item result = null;
        boolean unknown = false;
        for (Item item : items) {
            List<String> columns = describe(item);
            if (columns == null) {
                unknown = true;
            } else if (columns.contains(plain(column))) {
                if (result != null) throw new SQLException("Ambiguous column name: " + column);
                result = item;
            }
        }
        if (unknown && !KEYWORDS.contains(up(column))) {
            throw OracleMode.unsupported("(+) here unless column names are qualified");
        }
        return result;
    }

    /** The column names of a table or subquery, or null if they can't be found. */
    private List<String> describe(Item item) throws SQLException {
        if (!item.described && connection != null) {
            item.described = true;
            List<String> source = new ArrayList<>(item.tokens);
            String query =
                    OracleMode.translate(
                            "SELECT * FROM " + String.join(" ", source) + " LIMIT 0", connection);
            try (PreparedStatement p = connection.prepareStatement(query)) {
                ResultSetMetaData m = p.getMetaData();
                List<String> names = new ArrayList<>();
                for (int i = 1; i <= m.getColumnCount(); i++) names.add(up(m.getColumnName(i)));
                item.columns = names;
            } catch (SQLException e) {
                item.columns = null; // for example a common table expression
            }
        }
        return item.columns;
    }
}
