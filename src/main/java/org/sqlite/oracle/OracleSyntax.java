package org.sqlite.oracle;

import java.sql.SQLException;
import java.util.*;

/** NULL ordering, ROWNUM, DDL options and identifiers. Works on tokens without spaces. */
final class OracleSyntax {

    private static final List<String> ORDER_END =
            Arrays.asList(
                    ",",
                    ")",
                    ";",
                    "LIMIT",
                    "OFFSET",
                    "FETCH",
                    "ROWS",
                    "RANGE",
                    "GROUPS",
                    "UNION",
                    "INTERSECT",
                    "EXCEPT",
                    "MINUS");
    private static final List<String> SET_OPERATORS =
            Arrays.asList("UNION", "INTERSECT", "EXCEPT", "MINUS");
    private static final List<String> NOT_WITH_ROWNUM =
            Arrays.asList("ORDER", "GROUP", "DISTINCT", "LIMIT", "OFFSET", "FETCH");
    private static final List<String> AGGREGATES =
            Arrays.asList("COUNT", "SUM", "AVG", "MIN", "MAX", "MEDIAN", "LISTAGG");

    private static String up(List<String> c, int i) {
        return i >= 0 && i < c.size() ? c.get(i).toUpperCase(Locale.ROOT) : "";
    }

    /** As in Oracle, NULL sorts as the largest value. */
    static void nullOrdering(List<String> c) {
        for (int i = 0; i + 1 < c.size(); i++) {
            if (!up(c, i).equals("ORDER") || !up(c, i + 1).equals("BY")) continue;
            int depth = 0, start = i + 2;
            boolean specified = false;
            for (int j = start; j <= c.size(); j++) {
                String w = j == c.size() ? ";" : up(c, j);
                if (w.equals("(")) depth++;
                else if (w.equals(")") && depth > 0) depth--;
                else if (depth == 0 && w.equals("NULLS")) specified = true;
                else if (depth == 0 && ORDER_END.contains(w) && j > start) {
                    if (!specified) {
                        c.add(j, up(c, j - 1).equals("DESC") ? "NULLS FIRST" : "NULLS LAST");
                        j++;
                    }
                    if (!w.equals(",")) break;
                    start = j + 1;
                    specified = false;
                }
            }
        }
    }

    /** ROWNUM as a "first n rows" filter or as a column in the select list. */
    static void rownum(List<String> c) throws SQLException {
        for (int r = 0; r < c.size(); r++) {
            if (!up(c, r).equals("ROWNUM")) continue;
            int select = blockStart(c, r);
            int end = blockEnd(c, select);
            List<Integer> top = topLevel(c, select, end);
            int from = -1, where = -1;
            for (int i : top) {
                if (up(c, i).equals("FROM") && from < 0) from = i;
                if (up(c, i).equals("WHERE") && where < 0) where = i;
                if (NOT_WITH_ROWNUM.contains(up(c, i))) throw refuse();
            }
            if (from < 0) throw refuse();
            if (r < from) {
                c.set(r, "row_number ( ) OVER ( )");
                continue;
            }
            for (int i = select + 1; i < from; i++) {
                if (AGGREGATES.contains(up(c, i)) && up(c, i + 1).equals("(")) throw refuse();
            }
            r = limit(c, r, where, end, top);
        }
    }

    private static int limit(List<String> c, int r, int where, int end, List<Integer> top)
            throws SQLException {
        String operator = up(c, r + 1), n = up(c, r + 2), before = up(c, r - 1);
        boolean ok =
                where >= 0
                        && top.contains(r)
                        && (before.equals("WHERE") || before.equals("AND"))
                        && (operator.equals("<=")
                                || operator.equals("<")
                                || operator.equals("=") && n.equals("1"))
                        && n.matches("\\d{1,18}|\\?\\d*")
                        && (r + 3 == end || up(c, r + 3).equals("AND"));
        for (int i : top) {
            if (i > where && up(c, i).equals("OR")) ok = false;
        }
        // moving a ? must not renumber the parameters that follow it; only ?NNN keeps its number
        if (n.startsWith("?")) {
            for (String later : c.subList(r + 3, end)) {
                if (later.matches("[:@$?].*") && (n.equals("?") || !later.matches("\\?\\d+"))) {
                    ok = false;
                }
            }
        }
        if (!ok) throw refuse();
        String count = c.get(r + 2);
        if (operator.equals("<")) count = "max ( 0 , " + count + " - 1 )";
        // drop "ROWNUM < n" with the WHERE or AND that joins it to the rest
        int start = before.equals("WHERE") && up(c, r + 3).equals("AND") ? r : r - 1;
        c.subList(start, start + 4).clear();
        end -= 4;
        r = start - 1;
        c.add(end, "LIMIT " + count);
        return r;
    }

    private static SQLException refuse() {
        return OracleMode.unsupported("this use of ROWNUM");
    }

    private static int blockStart(List<String> c, int i) throws SQLException {
        int depth = 0;
        for (int j = i - 1; j >= 0; j--) {
            if (c.get(j).equals(")")) depth++;
            else if (c.get(j).equals("(")) depth = Math.max(0, depth - 1);
            else if (depth == 0 && up(c, j).equals("SELECT")) return j;
        }
        throw refuse();
    }

    private static int blockEnd(List<String> c, int select) throws SQLException {
        int depth = 0;
        for (int i = select; i < c.size(); i++) {
            String w = up(c, i);
            if (w.equals("(")) depth++;
            else if (w.equals(")") && depth-- == 0) return i;
            else if (depth == 0 && w.equals(";")) return i;
            else if (depth == 0 && SET_OPERATORS.contains(w)) throw refuse();
        }
        return c.size();
    }

    private static List<Integer> topLevel(List<String> c, int from, int to) {
        List<Integer> top = new ArrayList<>();
        int depth = 0;
        for (int i = from; i < to; i++) {
            if (c.get(i).equals(")")) depth--;
            if (depth == 0) top.add(i);
            if (c.get(i).equals("(")) depth++;
        }
        return top;
    }

    /** Oracle column and constraint options that SQLite does not parse. */
    static void ddl(List<String> c) throws SQLException {
        boolean alter = up(c, 0).equals("ALTER");
        for (int i = 0; i < c.size(); i++) {
            String w = up(c, i);
            if (alter && w.equals("MODIFY")) {
                throw OracleMode.unsupported("ALTER TABLE MODIFY, recreate the table instead");
            }
            if (w.equals("ENABLE") || w.equals("DISABLE")) {
                boolean off = w.equals("DISABLE"); // ENABLE NOVALIDATE still checks new rows
                int to = i + 1;
                if (up(c, to).equals("VALIDATE") || up(c, to).equals("NOVALIDATE")) to++;
                int from = i;
                boolean afterNotNull = up(c, i - 2).equals("NOT") && up(c, i - 1).equals("NULL");
                if (alter && !afterNotNull) {
                    throw OracleMode.unsupported("changing a constraint with ALTER TABLE");
                }
                if (off) {
                    if (!afterNotNull) {
                        throw OracleMode.unsupported("disabled constraints other than NOT NULL");
                    }
                    from = i - 2;
                }
                c.subList(from, to).clear();
                i = from - 1;
            } else if (w.equals("LONG") && i > 1 && !up(c, i - 1).matches("[(,]")) {
                if (up(c, i + 1).equals("RAW")) {
                    c.set(i, "BLOB");
                    c.remove(i + 1);
                } else if (up(c, i + 1).matches("|,|\\)|;|NOT|NULL|DEFAULT")) {
                    c.set(i, "TEXT");
                }
            }
        }
    }

    /** SQLite only accepts a function call as a column default inside parentheses. */
    static void defaults(List<String> c) throws SQLException {
        for (int i = 0; i + 1 < c.size(); i++) {
            if (!up(c, i).equals("DEFAULT")) continue;
            if (up(c, i + 1).startsWith("ORA_NEXTVAL")) {
                c.set(i + 1, "( " + c.get(i + 1) + " )");
            } else if (up(c, i + 2).equals("(") && c.get(i + 1).matches("[A-Za-z_]\\w*")) {
                int depth = 0, j = i + 2;
                for (; j < c.size(); j++) {
                    if (c.get(j).equals("(")) depth++;
                    if (c.get(j).equals(")") && --depth == 0) break;
                }
                if (j == c.size()) throw new SQLException("Unbalanced parentheses");
                c.add(j + 1, ")");
                c.add(i + 1, "(");
            }
        }
    }

    /** Oracle allows # in names. */
    static void quoteHashNames(List<String> c) {
        c.replaceAll(x -> x.matches("[A-Za-z_][A-Za-z0-9_$]*#[A-Za-z0-9_$#]*") ? '"' + x + '"' : x);
    }

    private OracleSyntax() {}
}
