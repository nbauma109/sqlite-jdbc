package org.sqlite.oracle;

import static org.sqlite.oracle.OracleModify.plain;
import static org.sqlite.oracle.OracleModify.quote;
import static org.sqlite.oracle.OracleModify.up;

import java.sql.Connection;
import java.sql.ResultSet;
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

    /** Marks the second index, so that no other index is ever taken for it. */
    private static final String MARK = "/*ora_null_key*/";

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
        }
        OracleModify.execute(c, "SAVEPOINT ora_unique");
        boolean done = false;
        try (Statement s = c.createStatement()) {
            // IF NOT EXISTS on an existing index changes nothing
            boolean create = up(w.get(0)).equals("CREATE");
            boolean skip = create && up(w.get(3)).equals("IF") && exists(c, w);
            for (String statement : statements) s.execute(statement);
            if (create && !skip) s.execute(companion(c, w));
            done = true;
        } finally {
            if (!done) OracleModify.execute(c, "ROLLBACK TO ora_unique");
            OracleModify.execute(c, "RELEASE ora_unique");
        }
    }

    private static boolean exists(Connection c, List<String> w) throws SQLException {
        int on = w.indexOf("(") - 2;
        String schema = w.get(on - 2).equals(".") ? w.get(on - 3) + "." : "";
        return OracleModify.exists(
                c,
                "SELECT 1 FROM "
                        + schema
                        + "sqlite_master WHERE type = 'index' AND name = '"
                        + plain(w.get(on - 1)).replace("'", "''")
                        + "' COLLATE NOCASE");
    }

    /**
     * The second index. Each key is a pair, whether the column is NULL and its value or 0, which no
     * stored value can imitate. It takes the collations of the first index.
     */
    private static String companion(Connection c, List<String> w) throws SQLException {
        int open = w.indexOf("(");
        int on = open - 2;
        String schema = w.get(on - 2).equals(".") ? w.get(on - 3) + "." : "";
        String name = plain(w.get(on - 1));
        List<String> collations = new ArrayList<>();
        String info = "PRAGMA " + schema + "index_xinfo(" + quote(name) + ")";
        try (Statement s = c.createStatement();
                ResultSet r = s.executeQuery(info)) {
            while (r.next()) {
                if (r.getInt("key") == 1) collations.add(r.getString("coll"));
            }
        }
        List<String> keys = new ArrayList<>();
        List<String> present = new ArrayList<>();
        for (String column : columns(w)) {
            String collation = collations.get(present.size());
            keys.add(column + " IS NULL");
            keys.add("ifnull(" + column + ", 0) COLLATE " + quote(collation));
            present.add(column + " IS NOT NULL");
        }
        return "CREATE UNIQUE INDEX "
                + schema
                + quote(name + SUFFIX)
                + " ON "
                + w.get(open - 1)
                + " ("
                + String.join(", ", keys)
                + ") WHERE "
                + MARK
                + " "
                + String.join(" OR ", present);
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
                                + "' COLLATE NOCASE AND instr(sql, '"
                                + MARK
                                + "') > 0");
        return found ? schema + quote(name) : null;
    }

    private OracleUnique() {}
}
