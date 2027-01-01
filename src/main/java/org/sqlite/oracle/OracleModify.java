package org.sqlite.oracle;

import java.sql.*;
import java.util.*;

/**
 * ALTER TABLE ... MODIFY. SQLite cannot change a column, so the table is rebuilt as described in
 * the SQLite documentation: create the new table, copy the rows, drop the old one and rename.
 */
final class OracleModify {

    private static final List<String> CLAUSES =
            Arrays.asList(
                    "CONSTRAINT",
                    "PRIMARY",
                    "NOT",
                    "NULL",
                    "UNIQUE",
                    "CHECK",
                    "DEFAULT",
                    "COLLATE",
                    "REFERENCES",
                    "GENERATED",
                    "AS",
                    "ENABLE",
                    "DISABLE");

    /** A column definition: its name, its type and its constraints. */
    private static final class Column {
        String name;
        List<String> type = new ArrayList<>();
        List<List<String>> clauses = new ArrayList<>();

        Column(List<String> words) throws SQLException {
            if (words.isEmpty()) throw fail();
            name = words.get(0);
            List<String> current = null;
            int depth = 0;
            for (int i = 1; i < words.size(); i++) {
                String w = words.get(i);
                if (depth == 0 && starts(words, i, current)) {
                    current = new ArrayList<>();
                    clauses.add(current);
                }
                if (w.equals("(")) depth++;
                if (w.equals(")")) depth--;
                (current == null ? type : current).add(w);
            }
        }

        private static boolean starts(List<String> words, int i, List<String> current) {
            String w = up(words.get(i));
            if (!CLAUSES.contains(w)) return false;
            String before = up(words.get(i - 1));
            String after = i + 1 < words.size() ? up(words.get(i + 1)) : "";
            if (before.equals("SET") || before.equals("DEFAULT")) return false;
            if (w.equals("NULL") && before.equals("NOT")) return false;
            if (w.equals("NOT") && after.equals("DEFERRABLE")) return false;
            // the clause which follows "CONSTRAINT name" belongs to it
            return current == null
                    || !(up(current.get(0)).equals("CONSTRAINT") && current.size() == 2);
        }

        /** The first word of a clause, after its constraint name. */
        static String kind(List<String> clause) {
            int i = up(clause.get(0)).equals("CONSTRAINT") && clause.size() > 2 ? 2 : 0;
            return up(clause.get(i));
        }
    }

    static boolean isModify(String sql) {
        List<String> c = words(sql);
        if (c.size() < 4 || !up(c.get(0)).equals("ALTER") || !up(c.get(1)).equals("TABLE")) {
            return false;
        }
        int i = c.get(3).equals(".") ? 5 : 3;
        if (i >= c.size()) return false;
        String verb = up(c.get(i));
        // ADD (...) and DROP (...) are lists of columns
        return verb.equals("MODIFY")
                || (verb.equals("ADD") || verb.equals("DROP"))
                        && i + 1 < c.size()
                        && c.get(i + 1).equals("(");
    }

    static void run(Connection c, String sql) throws SQLException {
        List<String> words = words(sql);
        if (up(words.get(words.size() - 1)).equals(";")) words.remove(words.size() - 1);
        String schema = null;
        int i = 2;
        if (words.get(3).equals(".")) {
            schema = plain(words.get(2)).toLowerCase(Locale.ROOT);
            i = 4;
        }
        String table = plain(words.get(i));
        List<String> spec = words.subList(i + 2, words.size());
        if (spec.isEmpty()) throw fail();
        if (up(words.get(i + 1)).equals("MODIFY") && up(spec.get(0)).equals("COLUMN")) {
            spec = spec.subList(1, spec.size());
            if (spec.isEmpty()) throw fail();
        }
        if (!up(words.get(i + 1)).equals("MODIFY")) {
            columnList(c, String.join("", words.subList(2, i + 1)), up(words.get(i + 1)), spec);
            return;
        }

        List<Column> changes = new ArrayList<>();
        if (spec.get(0).equals("(")) {
            if (!spec.get(spec.size() - 1).equals(")")) throw fail();
            for (List<String> part : split(spec.subList(1, spec.size() - 1))) {
                changes.add(new Column(part));
            }
        } else {
            changes.add(new Column(spec));
        }

        String create = null;
        String[] schemas = schema == null ? new String[] {"temp", "main"} : new String[] {schema};
        for (String s : schemas) {
            if (!s.equalsIgnoreCase("temp") && !s.equalsIgnoreCase("main")) {
                throw OracleMode.unsupported("ALTER TABLE MODIFY in an attached database");
            }
            try (PreparedStatement p =
                    c.prepareStatement(
                            "SELECT name, sql FROM "
                                    + s
                                    + ".sqlite_master WHERE type = 'table'"
                                    + " AND name = ? COLLATE NOCASE")) {
                p.setString(1, table);
                try (ResultSet r = p.executeQuery()) {
                    if (r.next()) {
                        schema = s;
                        table = r.getString(1);
                        create = r.getString(2);
                    }
                }
            }
            if (create != null) break;
        }
        if (create == null) throw new SQLException("ORA-00942: table or view does not exist");
        rebuild(c, schema, table, create, changes);
    }

    /** ADD (a INT, b INT) and DROP (a, b), one statement for each column. */
    private static void columnList(Connection c, String table, String verb, List<String> spec)
            throws SQLException {
        if (!spec.get(spec.size() - 1).equals(")")) throw fail();
        List<String> statements = new ArrayList<>();
        for (List<String> part : split(spec.subList(1, spec.size() - 1))) {
            if (part.isEmpty()
                    || up(part.get(0)).matches("CONSTRAINT|PRIMARY|UNIQUE|FOREIGN|CHECK")
                    || part.stream()
                            .anyMatch(w -> up(w).matches("CONSTRAINT|PRIMARY|UNIQUE|FOREIGN"))) {
                throw OracleMode.unsupported("adding constraints with ALTER TABLE");
            }
            statements.add(
                    OracleMode.translate(
                            "ALTER TABLE "
                                    + table
                                    + " "
                                    + verb
                                    + " COLUMN "
                                    + String.join(" ", part)));
        }
        execute(c, "SAVEPOINT ora_alter");
        boolean done = false;
        try {
            for (String statement : statements) execute(c, statement);
            done = true;
        } finally {
            if (!done) execute(c, "ROLLBACK TO ora_alter");
            execute(c, "RELEASE ora_alter");
        }
    }

    private static void rebuild(
            Connection c, String schema, String table, String create, List<Column> changes)
            throws SQLException {
        // the definitions between the outer parentheses, keeping their original text
        List<String> tokens = OracleMode.tokens(create);
        int open = tokens.indexOf("(");
        if (open < 0) throw fail();
        List<String> definitions = new ArrayList<>();
        StringBuilder definition = new StringBuilder();
        int depth = 0, close = -1;
        for (int i = open + 1; i < tokens.size() && close < 0; i++) {
            String t = tokens.get(i);
            if (t.equals("(")) depth++;
            if (t.equals(")") && depth-- == 0) close = i;
            else if (t.equals(",") && depth == 0) {
                definitions.add(definition.toString());
                definition.setLength(0);
            } else {
                definition.append(t);
            }
        }
        if (close < 0) throw fail();
        definitions.add(definition.toString());
        String options = String.join("", tokens.subList(close + 1, tokens.size()));

        List<String> retyped = new ArrayList<>(); // columns which need to be empty
        for (Column change : changes) {
            int found = -1;
            for (int i = 0; i < definitions.size() && found < 0; i++) {
                List<String> words = words(definitions.get(i));
                if (!words.isEmpty() && plain(words.get(0)).equalsIgnoreCase(plain(change.name))) {
                    found = i;
                }
            }
            if (found < 0) {
                throw new SQLException("ORA-00904: invalid column name " + change.name);
            }
            Column old = new Column(words(definitions.get(found)));
            if (!change.type.isEmpty() && !family(change.type).equals(family(old.type))) {
                retyped.add(old.name);
            }
            definitions.set(found, modified(old, change));
        }

        boolean foreignKeys = pragma(c, "foreign_keys");
        boolean disabled = false;
        if (foreignKeys && c.getAutoCommit()) {
            execute(c, "PRAGMA foreign_keys = OFF");
            disabled = !pragma(c, "foreign_keys"); // no effect inside a transaction
        }
        try {
            if (foreignKeys && !disabled && referenced(c, schema, table)) {
                throw OracleMode.unsupported(
                        "ALTER TABLE MODIFY of a referenced table inside a transaction");
            }
            boolean legacy = pragma(c, "legacy_alter_table");
            execute(c, "SAVEPOINT ora_modify");
            boolean done = false;
            try {
                // so that views are not checked while the table is missing
                execute(c, "PRAGMA legacy_alter_table = ON");
                for (String column : retyped) {
                    if (exists(
                            c,
                            "SELECT 1 FROM "
                                    + quote(schema)
                                    + "."
                                    + quote(table)
                                    + " WHERE "
                                    + quote(plain(column))
                                    + " IS NOT NULL LIMIT 1")) {
                        throw new SQLException(
                                "ORA-01439: column to be modified must be empty to change"
                                        + " datatype");
                    }
                }
                copy(c, schema, table, String.join(",", definitions) + ")" + options);
                done = true;
            } finally {
                if (!done) execute(c, "ROLLBACK TO ora_modify");
                execute(c, "RELEASE ora_modify");
                execute(c, "PRAGMA legacy_alter_table = " + (legacy ? "ON" : "OFF"));
            }
        } finally {
            if (disabled) execute(c, "PRAGMA foreign_keys = ON");
        }
    }

    private static void copy(Connection c, String schema, String table, String body)
            throws SQLException {
        String old = quote(schema) + "." + quote(table);
        List<String> dependent = new ArrayList<>(); // indexes and triggers
        // temporary triggers can be on a table of another schema
        Set<String> masters = new LinkedHashSet<>();
        masters.add(schema + ".sqlite_master");
        masters.add("temp.sqlite_master");
        for (String master : masters) {
            try (PreparedStatement p =
                    c.prepareStatement(
                            "SELECT sql FROM "
                                    + master
                                    + " WHERE type IN ('index', 'trigger') AND sql IS NOT NULL"
                                    + " AND tbl_name = ? COLLATE NOCASE")) {
                p.setString(1, table);
                try (ResultSet r = p.executeQuery()) {
                    while (r.next()) dependent.add(r.getString(1));
                }
            }
        }
        Long sequence = null; // of AUTOINCREMENT
        String sequences = quote(schema) + ".sqlite_sequence";
        if (exists(
                c,
                "SELECT 1 FROM " + quote(schema) + ".sqlite_master WHERE name='sqlite_sequence'")) {
            try (PreparedStatement p =
                    c.prepareStatement("SELECT seq FROM " + sequences + " WHERE name = ?")) {
                p.setString(1, table);
                try (ResultSet r = p.executeQuery()) {
                    if (r.next()) sequence = r.getLong(1);
                }
            }
        }

        String copy = "ora_modify_" + UUID.randomUUID().toString().replace("-", "");
        execute(c, "CREATE TABLE " + quote(schema) + "." + copy + " (" + body);
        List<String> columns = new ArrayList<>();
        try (Statement s = c.createStatement();
                ResultSet r =
                        s.executeQuery(
                                "PRAGMA " + quote(schema) + ".table_xinfo(" + quote(table) + ")")) {
            while (r.next()) {
                if (r.getInt("hidden") == 0) columns.add(quote(r.getString("name")));
            }
        }
        // a column of the table may hide some of the names of the rowid
        for (String rowid : new String[] {"rowid", "_rowid_", "oid"}) {
            if (columns.stream().anyMatch(quote(rowid)::equalsIgnoreCase)) continue;
            try (Statement s = c.createStatement()) {
                s.executeQuery("SELECT " + rowid + " FROM " + old + " LIMIT 0").close();
                columns.add(0, rowid);
            } catch (SQLException e) {
                // WITHOUT ROWID
            }
            break;
        }
        String list = String.join(", ", columns);
        execute(
                c,
                "INSERT INTO "
                        + quote(schema)
                        + "."
                        + copy
                        + " ("
                        + list
                        + ") SELECT "
                        + list
                        + " FROM "
                        + old);
        execute(c, "DROP TABLE " + old);
        execute(c, "ALTER TABLE " + quote(schema) + "." + copy + " RENAME TO " + quote(table));
        for (String statement : dependent) execute(c, statement);
        if (sequence != null) {
            try (PreparedStatement p =
                    c.prepareStatement("UPDATE " + sequences + " SET seq = ? WHERE name = ?")) {
                p.setLong(1, sequence);
                p.setString(2, table);
                p.executeUpdate();
            }
        }
    }

    /** The new text of a column definition. */
    private static String modified(Column old, Column change) throws SQLException {
        boolean newDefault = false, newNull = false;
        List<String> added = new ArrayList<>();
        for (List<String> clause : change.clauses) {
            String kind = Column.kind(clause);
            if (kind.equals("DEFAULT")) newDefault = true;
            else if (kind.equals("NOT") || kind.equals("NULL")) newNull = true;
            else if (kind.equals("DISABLE")) {
                // as in CREATE TABLE, only NOT NULL can be disabled
                int last = added.size() - 1;
                if (last < 1 || !up(added.get(last - 1) + added.get(last)).equals("NOTNULL")) {
                    throw OracleMode.unsupported("disabled constraints other than NOT NULL");
                }
                added.subList(last - 1, last + 1).clear();
                continue;
            } else if (!kind.equals("ENABLE")) {
                throw OracleMode.unsupported("adding this constraint with ALTER TABLE MODIFY");
            }
            if (!kind.equals("NULL")) added.addAll(clause);
        }
        if (change.type.isEmpty() && change.clauses.isEmpty()) throw fail();

        List<String> create =
                new ArrayList<>(Arrays.asList("CREATE", "TABLE", "ora_x", "(", old.name));
        create.addAll(change.type);
        create.addAll(added);
        create.add(")");
        String translated = OracleMode.translate(String.join(" ", create));
        String column =
                translated
                        .substring(translated.indexOf('(') + 1, translated.lastIndexOf(')'))
                        .trim();

        StringBuilder result = new StringBuilder(" ");
        if (change.type.isEmpty()) {
            result.append(old.name).append(' ').append(String.join(" ", old.type));
            result.append(column.substring(old.name.length()));
        } else {
            result.append(column);
        }
        for (List<String> clause : old.clauses) {
            String kind = Column.kind(clause);
            if (newDefault && kind.equals("DEFAULT")) continue;
            if (newNull && (kind.equals("NOT") || kind.equals("NULL"))) continue;
            if (!change.type.isEmpty() && lengthCheck(clause, old)) continue;
            result.append(' ').append(String.join(" ", clause));
        }
        return result.toString();
    }

    /** Whether the clause is the CHECK which was added for the length of the old type. */
    private static boolean lengthCheck(List<String> clause, Column old) {
        if (old.type.size() < 3 || !up(old.type.get(0)).matches("N?VARCHAR2|N?CHAR|VARCHAR"))
            return false;
        String text = up(String.join("", clause)).replace("\"", "");
        String name = plain(old.name).toUpperCase(Locale.ROOT);
        String limit = ")<=" + old.type.get(2) + ")";
        return text.equals("CHECK(LENGTH(" + name + limit)
                || text.equals("CHECK(LENGTH(CAST(" + name + "ASBLOB)" + limit);
    }

    /** Types of the same family can be changed while the column has values. */
    private static String family(List<String> type) {
        String t = type.isEmpty() ? "" : up(type.get(0));
        if (t.matches("N?CHAR|N?VARCHAR2?|N?CLOB|LONG|TEXT")) return "text";
        if (t.matches("NUMBER|INT|INTEGER|SMALLINT|DECIMAL|NUMERIC|FLOAT|REAL|BINARY_\\w+")) {
            return "number";
        }
        if (t.matches("RAW|BLOB")) return "binary";
        return t;
    }

    private static boolean referenced(Connection c, String schema, String table)
            throws SQLException {
        try (PreparedStatement p =
                c.prepareStatement(
                        "SELECT 1 FROM "
                                + quote(schema)
                                + ".sqlite_master m, pragma_foreign_key_list(m.name) f"
                                + " WHERE m.type = 'table' AND f.\"table\" = ? COLLATE NOCASE")) {
            p.setString(1, table);
            try (ResultSet r = p.executeQuery()) {
                return r.next();
            }
        }
    }

    private static void execute(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static boolean exists(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement();
                ResultSet r = s.executeQuery(sql)) {
            return r.next();
        }
    }

    private static boolean pragma(Connection c, String name) throws SQLException {
        try (Statement s = c.createStatement();
                ResultSet r = s.executeQuery("PRAGMA " + name)) {
            return r.next() && r.getInt(1) != 0;
        }
    }

    private static List<List<String>> split(List<String> words) {
        List<List<String>> parts = new ArrayList<>();
        int depth = 0, start = 0;
        for (int i = 0; i < words.size(); i++) {
            if (words.get(i).equals("(")) depth++;
            if (words.get(i).equals(")")) depth--;
            if (depth == 0 && words.get(i).equals(",")) {
                parts.add(words.subList(start, i));
                start = i + 1;
            }
        }
        parts.add(words.subList(start, words.size()));
        return parts;
    }

    private static List<String> words(String sql) {
        List<String> c = OracleMode.tokens(sql);
        c.removeIf(x -> x.trim().isEmpty() || x.startsWith("--") || x.startsWith("/*"));
        return c;
    }

    private static String up(String s) {
        return s.toUpperCase(Locale.ROOT);
    }

    private static String plain(String s) {
        return s.startsWith("\"") ? s.substring(1, s.length() - 1) : s;
    }

    private static String quote(String name) {
        return '"' + name.replace("\"", "\"\"") + '"';
    }

    private static SQLException fail() {
        return OracleMode.unsupported("this ALTER TABLE MODIFY statement");
    }
}
