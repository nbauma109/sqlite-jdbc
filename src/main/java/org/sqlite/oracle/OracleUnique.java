package org.sqlite.oracle;

import static org.sqlite.oracle.OracleModify.plain;
import static org.sqlite.oracle.OracleModify.quote;
import static org.sqlite.oracle.OracleModify.up;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * In Oracle, keys of a unique index on several columns are duplicates when they have the same
 * values and the same NULLs, unless all are NULL. SQLite never finds keys with a NULL to be
 * duplicates, so a second unique index, on the columns with NULL replaced by a value, is created
 * next to the first.
 */
final class OracleUnique {
    private static final String SUFFIX = "$ora_null";
    private static final String NULL = "x'6f72615f6e756c6c5f9d3c1a7b5e'";

    static boolean handles(Connection c, String sql) throws SQLException {
        List<String> w = OracleModify.words(sql);
        if (w.size() < 3) return false;
        if (up(w.get(0)).equals("CREATE") && up(w.get(1)).equals("UNIQUE")) {
            return columns(w) != null;
        }
        return up(w.get(0)).equals("DROP") && up(w.get(1)).equals("INDEX") && helper(c, w) != null;
    }

    static void run(Connection c, String sql) throws SQLException {
        List<String> w = OracleModify.words(sql);
        if (up(w.get(w.size() - 1)).equals(";")) w.remove(w.size() - 1);
        List<String> statements = new ArrayList<>();
        statements.add(OracleMode.translate(sql, c));
        if (up(w.get(0)).equals("DROP")) {
            statements.add("DROP INDEX " + helper(c, w));
        } else {
            int open = w.indexOf("(");
            int on = open - 2;
            List<String> keys = new ArrayList<>();
            List<String> present = new ArrayList<>();
            for (String column : columns(w)) {
                keys.add("ifnull(" + column + ", " + NULL + ")");
                present.add(column + " IS NOT NULL");
            }
            String schema = w.get(on - 2).equals(".") ? w.get(on - 3) + "." : "";
            statements.add(
                    "CREATE UNIQUE INDEX "
                            + schema
                            + quote(plain(w.get(on - 1)) + SUFFIX)
                            + " ON "
                            + w.get(open - 1)
                            + " ("
                            + String.join(", ", keys)
                            + ") WHERE "
                            + String.join(" OR ", present));
        }
        OracleModify.execute(c, "SAVEPOINT ora_unique");
        boolean done = false;
        try (Statement s = c.createStatement()) {
            for (String statement : statements) s.execute(statement);
            done = true;
        } finally {
            if (!done) OracleModify.execute(c, "ROLLBACK TO ora_unique");
            OracleModify.execute(c, "RELEASE ora_unique");
        }
    }

    /** The columns of CREATE UNIQUE INDEX name ON table (a, b), or null if it is anything else. */
    private static List<String> columns(List<String> w) throws SQLException {
        int end = w.size() - (w.get(w.size() - 1).equals(";") ? 1 : 0);
        int open = w.indexOf("(");
        if (open < 5 || !up(w.get(2)).equals("INDEX") || !up(w.get(open - 2)).equals("ON")) {
            return null;
        }
        if (!w.get(end - 1).equals(")")) return null;
        List<String> columns = new ArrayList<>();
        for (List<String> part : OracleModify.split(w.subList(open + 1, end - 1))) {
            if (part.isEmpty() || part.size() > 2 || part.contains("(")) return null;
            if (part.size() == 2 && !up(part.get(1)).matches("ASC|DESC")) return null;
            columns.add(part.get(0));
        }
        return columns.size() > 1 ? columns : null;
    }

    /** The name of the second index of the one which DROP INDEX names, or null. */
    private static String helper(Connection c, List<String> w) throws SQLException {
        int end = w.size() - (w.get(w.size() - 1).equals(";") ? 1 : 0);
        String name = plain(w.get(end - 1)) + SUFFIX;
        String schema = end > 2 && w.get(end - 2).equals(".") ? w.get(end - 3) + "." : "";
        boolean found =
                OracleModify.exists(
                        c,
                        "SELECT 1 FROM "
                                + schema
                                + "sqlite_master WHERE type = 'index' AND name = '"
                                + name.replace("'", "''")
                                + "' COLLATE NOCASE");
        return found ? schema + quote(name) : null;
    }

    private OracleUnique() {}
}
