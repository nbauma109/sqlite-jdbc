package org.sqlite;

import java.sql.*;
import org.junit.jupiter.api.Test;

public class OracleModeTest {
    static void eq(Connection c, String sql, String expected) {
        try (Statement s = c.createStatement();
                ResultSet r = s.executeQuery(sql)) {
            StringBuilder b = new StringBuilder();
            while (r.next()) b.append(b.length() > 0 ? "," : "").append(r.getString(1));
            check(b.toString().equals(expected), sql + " -> " + b);
        } catch (SQLException e) {
            check(false, sql + " -> " + e.getMessage());
        }
    }

    static void row(Connection c, String sql, String expected) throws SQLException {
        try (Statement s = c.createStatement();
                ResultSet r = s.executeQuery(sql)) {
            check(r.next(), "no row: " + sql);
            StringBuilder b = new StringBuilder(String.valueOf(r.getString(1)));
            for (int i = 2; i <= r.getMetaData().getColumnCount(); i++) {
                b.append('|').append(r.getString(i));
            }
            check(b.toString().equals(expected), sql + " -> " + b);
            check(!r.next(), "extra rows: " + sql);
        }
    }

    static void refused(Connection c, String sql) {
        try (Statement s = c.createStatement()) {
            s.execute(sql);
            check(false, "accepted: " + sql);
        } catch (SQLException e) {
            check(e instanceof SQLFeatureNotSupportedException, sql + " -> " + e.getMessage());
        }
    }

    static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }

    @Test
    public void oracleMode() throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite::memory:?oracle_mode=true")) {
            try (Statement s = c.createStatement()) {
                s.execute(
                        "CREATE TABLE emp(id NUMBER, name VARCHAR2(20), boss NUMBER, hired DATE"
                                + " DEFAULT SYSDATE)");
                s.execute("INSERT INTO emp(id,name,boss) VALUES (1,'Ann',NULL)");
                s.execute("INSERT INTO emp(id,name,boss) VALUES (2,'Bob',1)");
                s.execute("INSERT INTO emp(id,name,boss) VALUES (3,'Cid',1)");
            }
            eq(c, "SELECT NVL(boss,0) FROM emp ORDER BY id", "0,1,1");
            eq(c, "SELECT NVL2(boss,'y','n') FROM emp ORDER BY id", "n,y,y");
            eq(c, "SELECT DECODE(boss,NULL,'top',1,'sub','?') FROM emp ORDER BY id", "top,sub,sub");
            eq(c, "SELECT TO_NUMBER('42')+1 FROM dual", "43");
            eq(c, "SELECT TO_DATE('31/01/2027','DD/MM/YYYY') FROM DUAL", "2027-01-31 00:00:00");
            eq(
                    c,
                    "SELECT TO_CHAR(ADD_MONTHS('2027-01-31',1),'YYYY-MM-DD') FROM dual",
                    "2027-02-28");
            eq(c, "SELECT COUNT(*) FROM emp WHERE hired <= SYSDATE", "3");
            eq(c, "SELECT 'SYSDATE MINUS' FROM dual -- ROWNUM", "SYSDATE MINUS");
            eq(c, "SELECT id FROM emp MINUS SELECT boss FROM emp", "2,3");
            eq(c, "SELECT id FROM emp WHERE ROWNUM <= 2", "1,2");
            eq(c, "SELECT id FROM emp WHERE id > 1 AND ROWNUM < 2;", "2");
            try (PreparedStatement p = c.prepareStatement("SELECT NVL(?, 'none') FROM dual")) {
                p.setString(1, null);
                ResultSet r = p.executeQuery();
                check(r.next() && r.getString(1).equals("none"), "prepared statement");
                check(p.getConnection() == c, "getConnection returns wrapper");
            }
            eq(c, "SELECT 1.5 + .5 + 1e1 FROM dual", "12.0");
            eq(c, "SELECT COUNT(*) FROM emp WHERE id >= 2 AND id <> 3 AND id != 4", "1");
            eq(c, "SELECT x'41' || 'b' FROM dual", "41b");
            try (PreparedStatement p = c.prepareStatement("SELECT name FROM emp WHERE id = ?1")) {
                p.setInt(1, 2);
                ResultSet r = p.executeQuery();
                check(r.next() && r.getString(1).equals("Bob"), "numbered parameter");
            }
            refused(c, "SELECT id FROM emp WHERE ROWNUM <= 2 ORDER BY name");
            refused(c, "SELECT COUNT(*) FROM emp WHERE ROWNUM <= 2");
            eq(c, "SELECT ADD_MONTHS('2027-01-15', '2') FROM dual", "2027-03-15 00:00:00");
            refused(c, "DROP SEQUENCE \"a' OR '1'='1\"");
            refused(c, "CREATE SEQUENCE bad START WITH abc");
            refused(c, "CREATE SEQUENCE bad INCREMENT BY");
            try (Statement s = c.createStatement()) {
                s.execute("CREATE VIEW v AS SELECT CAST(name AS VARCHAR2(20)) AS n FROM emp");
            }
            eq(c, "SELECT SUBSTR('abc', 2, 9223372036854775807) FROM dual", "bc");
            eq(c, "SELECT TRUNC(9007199254740993) FROM dual", "9007199254740993");
            eq(c, "SELECT GREATEST(2, '10') FROM dual", "10");
            refused(c, "SELECT id FROM emp WHERE ROWNUM <= 99999999999999999999");
            check(c.getMetaData().getConnection() == c, "metadata connection");
            try (Statement s = c.createStatement();
                    ResultSet r = s.executeQuery("SELECT 1 FROM dual")) {
                check(r.getStatement() == s, "result set statement");
            }
            try (PreparedStatement p = c.prepareStatement("SELECT NVL(?, 'none') FROM dual")) {
                p.setCharacterStream(1, new java.io.StringReader(""));
                ResultSet r = p.executeQuery();
                check(r.next() && r.getString(1).equals("none"), "empty stream");
            }
            eq(c, "SELECT 'x' || -1 FROM dual", "x-1");
            eq(c, "SELECT -1 || 'a' FROM dual", "-1a");
            eq(c, "SELECT 1 + 2 || 'x' FROM dual", "3x");
            eq(c, "SELECT 'a' || 2 * 3 FROM dual", "a6");
            eq(c, "SELECT EXTRACT(YEAR FROM '2027-01-01') || '!' FROM dual", "2027!");
            refused(c, "SELECT \"a'b\".NEXTVAL FROM dual");
            try (Statement s = c.createStatement()) {
                s.execute("CREATE TABLE len(b VARCHAR2(2), ch VARCHAR2(2 CHAR))");
                s.execute("INSERT INTO len(ch) VALUES ('\u00e9\u00e9')");
                try {
                    s.execute("INSERT INTO len(b) VALUES ('\u00e9\u00e9')");
                    check(false, "byte length limit");
                } catch (SQLException e) {
                    check(e.getMessage().contains("CHECK constraint"), e.getMessage());
                }
            }
            try (Statement s = c.createStatement()) {
                s.execute("CREATE TABLE kw(cast VARCHAR2(5), \"my col\" VARCHAR2(5))");
                s.execute("INSERT INTO kw VALUES ('a', 'b')");
            }
            refused(c, "SELECT * FROM emp CONNECT BY PRIOR id = boss");
            try (Statement s = c.createStatement()) {
                s.execute("CREATE SEQUENCE seq START WITH 10 INCREMENT BY 5 NOCACHE");
                s.execute("INSERT INTO emp(id,name) VALUES (seq.NEXTVAL, '')");
                try {
                    s.execute(
                            "INSERT INTO emp(id,name) VALUES (99,'"
                                    + "xxxxxxxxxxxxxxxxxxxxx"
                                    + "')");
                    check(false, "length limit");
                } catch (SQLException e) {
                    check(e.getMessage().contains("CHECK constraint"), e.getMessage());
                }
            }
            eq(c, "SELECT seq.CURRVAL FROM dual", "10");
            eq(c, "SELECT seq.NEXTVAL FROM dual", "15");
            eq(c, "SELECT COUNT(*) FROM emp WHERE name IS NULL", "1");
            eq(c, "SELECT 'a' || NULL || 'b' FROM dual", "ab");
            eq(
                    c,
                    "SELECT e.name || '-' || UPPER(e.name) || CASE WHEN 1=1 THEN '!' END FROM emp e"
                            + " WHERE e.id = 1",
                    "Ann-ANN!");
            eq(c, "SELECT LPAD('7',3,'0') || RPAD('a',3,'.') FROM dual", "007a..");
            eq(
                    c,
                    "SELECT SUBSTR('oracle',0,3) || SUBSTR('oracle',-3) FROM dual",
                    "oracle".substring(0, 3) + "cle");
            eq(c, "SELECT INSTR('banana','a',1,2) FROM dual", "4");
            eq(c, "SELECT INITCAP('hELLO wORLD') FROM dual", "Hello World");
            eq(c, "SELECT TRANSLATE('abc','ab','x') FROM dual", "xc");
            eq(c, "SELECT GREATEST(2,10,3) + LEAST(2,10,3) FROM dual", "12");
            eq(c, "SELECT REGEXP_REPLACE('ab12','([a-z]+)([0-9]+)','\\2\\1') FROM dual", "12ab");
            eq(c, "SELECT REGEXP_COUNT('a1b2','[0-9]') FROM dual", "2");
            eq(c, "SELECT EXTRACT(YEAR FROM TO_DATE('2027-03-05','YYYY-MM-DD')) FROM dual", "2027");
            eq(c, "SELECT LAST_DAY('2027-02-10') FROM dual", "2027-02-28 00:00:00");
            eq(c, "SELECT NEXT_DAY('2027-01-01','MONDAY') FROM dual", "2027-01-04 00:00:00");
            eq(c, "SELECT MONTHS_BETWEEN('2027-03-31','2027-01-31') FROM dual", "2.0");
            eq(c, "SELECT TRUNC('2027-03-05 10:00:00','MM') FROM dual", "2027-03-01 00:00:00");
            eq(c, "SELECT TRUNC(-2.7) FROM dual", "-2");
            eq(
                    c,
                    "SELECT COUNT(*) FROM dual WHERE SYSDATE - 1 < SYSDATE AND SYSDATE + 1/24 >"
                            + " SYSDATE",
                    "1");
            eq(
                    c,
                    "SELECT LISTAGG(name, ',') WITHIN GROUP (ORDER BY name DESC) FROM emp",
                    "Cid,Bob,Ann");
            eq(c, "SELECT id FROM emp ORDER BY id OFFSET 1 ROWS FETCH NEXT 2 ROWS ONLY", "2,3");
            eq(
                    c,
                    "SELECT * FROM (SELECT name FROM emp WHERE name IS NOT NULL ORDER BY name DESC)"
                            + " WHERE ROWNUM <= 2",
                    "Cid,Bob");
        }
    }

    @Test
    public void h2AndHsqldbFeatures(@org.junit.jupiter.api.io.TempDir java.io.File dir)
            throws Exception {
        String url = "jdbc:sqlite:" + new java.io.File(dir, "f.db").getAbsolutePath();
        try (Connection c = DriverManager.getConnection(url + "?oracle_mode=true");
                Statement s = c.createStatement()) {
            s.execute("CREATE SEQUENCE ids");
            s.execute(
                    "CREATE TABLE t(id NUMBER DEFAULT ids.NEXTVAL PRIMARY KEY, n NUMBER,"
                            + " a# VARCHAR2(10) NOT NULL DISABLE, note LONG, g RAW(16) DEFAULT"
                            + " SYS_GUID(), d DATE DEFAULT SYSDATE NOT NULL ENABLE)");
            s.execute("INSERT INTO t(n, a#, note) VALUES (3, 'c', '007')");
            s.execute("INSERT INTO t(n, a#) VALUES (NULL, NULL)");
            s.execute("INSERT INTO t(n, a#) VALUES (1, 'a')");
            eq(c, "SELECT note FROM t WHERE id = 1", "007");
            eq(c, "SELECT a# FROM t WHERE id = 1", "c");
            eq(c, "SELECT length(g) FROM t WHERE id = 1", "16");

            // NULL is the largest value
            eq(c, "SELECT id FROM t ORDER BY n", "3,1,2");
            eq(c, "SELECT id FROM t ORDER BY n DESC", "2,1,3");
            eq(c, "SELECT id FROM t ORDER BY n NULLS FIRST, id", "2,3,1");
            eq(c, "SELECT id FROM (SELECT id FROM t ORDER BY n DESC, id)", "2,1,3");

            // ROWNUM
            eq(c, "SELECT id FROM t WHERE ROWNUM = 1", "1");
            eq(c, "SELECT ROWNUM FROM t", "1,2,3");
            eq(c, "SELECT id FROM t WHERE ROWNUM <= 2 AND id > 1", "2,3");
            String page =
                    "SELECT id FROM (SELECT x.*, ROWNUM rn FROM (SELECT id FROM t ORDER BY id DESC)"
                            + " x WHERE ROWNUM <= ?) WHERE rn > ?";
            try (PreparedStatement p = c.prepareStatement(page)) {
                p.setInt(1, 3);
                p.setInt(2, 1);
                ResultSet r = p.executeQuery();
                check(r.next() && r.getInt(1) == 2, "page start");
                check(r.next() && r.getInt(1) == 1, "page end");
                check(!r.next(), "page size");
            }
            refused(c, "DELETE FROM t WHERE ROWNUM <= 1");
            refused(c, "SELECT id FROM t WHERE id = 1 OR ROWNUM <= 1");

            // MERGE
            s.execute("CREATE TABLE target(k NUMBER PRIMARY KEY, v VARCHAR2(20))");
            s.execute("INSERT INTO target VALUES (1, 'old')");
            String merge =
                    "MERGE INTO target t USING (SELECT ? AS k, ? AS v FROM dual) s ON (t.k = s.k)"
                            + " WHEN MATCHED THEN UPDATE SET t.v = s.v || '!'"
                            + " WHEN NOT MATCHED THEN INSERT (k, v) VALUES (s.k, s.v)";
            try (PreparedStatement p = c.prepareStatement(merge)) {
                p.setInt(1, 1);
                p.setString(2, "new");
                check(p.executeUpdate() == 1, "merge update count");
                p.setInt(1, 2);
                p.addBatch();
                p.setInt(1, 3);
                p.setString(2, "");
                p.addBatch();
                int[] counts = p.executeBatch();
                check(counts.length == 2 && counts[0] == 1 && counts[1] == 1, "merge batch");
            }
            eq(c, "SELECT k || ':' || v FROM target ORDER BY k", "1:new!,2:new,3:");
            int merged =
                    s.executeUpdate(
                            "MERGE INTO target USING t ON (target.k = t.id)"
                                    + " WHEN MATCHED THEN UPDATE SET v = t.a# WHERE t.n > 0"
                                    + " WHEN NOT MATCHED THEN INSERT VALUES (t.id, t.a#)");
            check(merged == 2, "merge count " + merged);
            eq(c, "SELECT v FROM target WHERE k = 1", "c");
            check(
                    !s.execute(
                            "MERGE INTO target USING dual ON (k = 9) WHEN NOT MATCHED THEN"
                                    + " INSERT (k) VALUES (9)"),
                    "execute");
            check(s.getUpdateCount() == 1, "update count after execute");
            c.setAutoCommit(false);
            try {
                s.execute(
                        "MERGE INTO target USING (SELECT 1 AS k FROM dual UNION ALL SELECT 1 FROM"
                                + " dual) s ON (target.k = s.k)"
                                + " WHEN MATCHED THEN UPDATE SET v = 'x'");
                check(false, "ambiguous merge");
            } catch (SQLException e) {
                check(e.getMessage().contains("ORA-30926"), e.getMessage());
            }
            s.executeUpdate(
                    "MERGE INTO target USING dual ON (k = 10)"
                            + " WHEN NOT MATCHED THEN INSERT (k) VALUES (10)");
            c.rollback();
            c.setAutoCommit(true);
            eq(c, "SELECT COUNT(*) FROM target WHERE k = 10", "0");

            // functions
            eq(c, "SELECT RAWTOHEX(HEXTORAW('0aFF')) FROM dual", "0AFF");
            eq(c, "SELECT RAWTOHEX('AB') FROM dual", "4142");
            eq(c, "SELECT ASCIISTR('a\u00e9') FROM dual", "a\\00E9");
            eq(c, "SELECT UNISTR('a\\00E9') FROM dual", "a\u00e9");
            eq(c, "SELECT NANVL(2, 0) FROM dual", "2");
            eq(c, "SELECT WIDTH_BUCKET(5, 0, 10, 5) FROM dual", "3");
            eq(c, "SELECT MEDIAN(n) FROM t", "2");
            eq(c, "SELECT REGEXP_LIKE('ABC', 'abc', 'i') FROM dual", "1");
            eq(c, "SELECT REGEXP_SUBSTR('a1b22', '[0-9]+', 1, 2) FROM dual", "22");
            eq(c, "SELECT REGEXP_INSTR('a1b22', '[0-9]+', 1, 2) FROM dual", "4");
            eq(c, "SELECT REGEXP_REPLACE('a1b2', '[0-9]', 'x', 1, 2) FROM dual", "a1bx");
            String date = "TO_DATE('05-Mar-2027 14:07:09', 'DD-MON-YYYY HH24:MI:SS')";
            eq(c, "SELECT " + date + " FROM dual", "2027-03-05 14:07:09");
            eq(
                    c,
                    "SELECT TO_CHAR(" + date + ", 'Dy DD Month YY HH12:MI AM') FROM dual",
                    "Fri 05 March     27 02:07 PM");
            eq(c, "SELECT TO_CHAR(" + date + ", 'FMDD/MM \"at\" HH24') FROM dual", "5/3 at 14");
            eq(
                    c,
                    "SELECT TO_TIMESTAMP('2027-01-01 10:00:00.25', 'YYYY-MM-DD HH24:MI:SS.FF') FROM"
                            + " dual",
                    "2027-01-01 10:00:00.25");
            eq(
                    c,
                    "SELECT TO_TIMESTAMP_TZ('2027-01-01 10:00 +02:00', 'YYYY-MM-DD HH24:MI"
                            + " TZH:TZM') FROM dual",
                    "2027-01-01 10:00:00 +02:00");
            eq(c, "SELECT TO_CHAR(1234.5, '9,999.99') FROM dual", " 1,234.50");
            eq(c, "SELECT TO_CHAR(-7, 'FM000') FROM dual", "-007");
            eq(c, "SELECT TO_CHAR(0.5, 'FM990.99') FROM dual", "0.5");
            eq(c, "SELECT length(SESSIONTIMEZONE) FROM dual", "6");
        }
    }

    @Test
    public void reviewFindings() throws Exception {
        String url = "jdbc:sqlite::memory:?oracle_mode=true&oracle_mode=true";
        try (Connection c = DriverManager.getConnection(url)) {
            eq(c, "SELECT file FROM pragma_database_list WHERE name = 'main'", "");
            eq(c, "SELECT COUNT(*) FROM dual WHERE GREATEST(2, '10') = 10", "1");
            eq(c, "SELECT COUNT(*) FROM dual WHERE LEAST(20, '1.5') = 1.5", "1");
            try (ResultSet r = c.getMetaData().getTableTypes()) {
                Statement s = r.getStatement();
                check(s == null || s.getConnection() == c, "metadata statement connection");
            }
            try (PreparedStatement p = c.prepareStatement("SELECT ? FROM dual")) {
                java.io.Reader broken =
                        new java.io.Reader() {
                            @Override
                            public int read(char[] b, int off, int len) throws java.io.IOException {
                                throw new java.io.IOException("broken");
                            }

                            @Override
                            public void close() {}
                        };
                try {
                    p.setCharacterStream(1, broken);
                    check(false, "broken reader accepted");
                } catch (SQLException e) {
                    check(e.getCause() instanceof java.io.IOException, e.toString());
                }
            }
            try (Statement s = c.createStatement();
                    ResultSet r = s.executeQuery("SELECT 1 FROM dual")) {
                try {
                    r.updateCharacterStream(1, new java.io.StringReader(""));
                    check(false, "read-only result set updated");
                } catch (SQLException expected) {
                    // the driver's own refusal, not a ClassCastException
                }
            }
        }
    }

    @Test
    public void thirdReview() throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite::memory:?oracle_mode=true")) {
            fails(c, "SELECT WIDTH_BUCKET(5, 0, 1, 9223372036854775807) FROM dual");
            eq(
                    c,
                    "SELECT MEDIAN(x) FROM (SELECT 1 AS x UNION ALL SELECT 9e999 UNION ALL SELECT"
                            + " 2)",
                    "2");
            eq(c, "SELECT MEDIAN(x) FROM (SELECT -9e999 AS x UNION ALL SELECT -9e999)", "-Inf");
            fails(c, "SELECT TO_DATE('2027 000', 'YYYY DDD') FROM dual");
            fails(c, "SELECT TO_DATE('Monday 2027-03-05', 'DAY YYYY-MM-DD') FROM dual");
            eq(
                    c,
                    "SELECT TO_DATE('Fri 2027-03-05', 'DY YYYY-MM-DD') FROM dual",
                    "2027-03-05 00:00:00");
            fails(c, "SELECT TO_TIMESTAMP('2027-01-01 .25', 'YYYY-MM-DD .FF1') FROM dual");
            refused(c, "ALTER TABLE t ENABLE NOVALIDATE CONSTRAINT x");
        }
    }

    @Test
    public void outerJoinOperator() throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite::memory:?oracle_mode=true");
                Statement s = c.createStatement()) {
            s.execute("CREATE TABLE dept(id INT PRIMARY KEY, name VARCHAR(20))");
            s.execute("CREATE TABLE emp(id INT, name VARCHAR(20), dept_id INT)");
            s.execute("CREATE TABLE phone(emp_id INT, num VARCHAR(20))");
            s.execute("INSERT INTO dept VALUES (1, 'IT'), (2, 'HR')");
            s.execute("INSERT INTO emp VALUES (10, 'Ann', 1), (11, 'Bob', NULL)");
            s.execute("INSERT INTO phone VALUES (10, '123')");
            String from = "SELECT d.name || ':' || e.name FROM dept d, emp e WHERE ";
            eq(c, from + "d.id = e.dept_id(+) ORDER BY d.id", "IT:Ann,HR:");
            eq(c, from + "d.id = dept_id (+) ORDER BY d.id", "IT:Ann,HR:");
            eq(c, from + "(d.id = e.dept_id(+) AND e.name(+) = 'Zed') ORDER BY d.id", "IT:,HR:");
            eq(c, from + "d.id = e.dept_id(+) AND e.id IS NULL", "HR:");
            row(
                    c,
                    "SELECT * FROM emp e, dept d WHERE d.id(+) = e.dept_id AND e.id = 11",
                    "11|Bob|null|null|null");
            // the optional table listed first keeps its column position
            row(
                    c,
                    "SELECT * FROM emp e, dept d WHERE e.dept_id(+) = d.id AND d.id = 2",
                    "null|null|null|2|HR");
            eq(c, "SELECT name FROM emp e WHERE e.id(+) = 10", "Ann");
            eq(
                    c,
                    "SELECT d.name || ':' || p.num FROM phone p, emp e, dept d"
                            + " WHERE p.emp_id(+) = e.id AND e.dept_id(+) = d.id ORDER BY d.id",
                    "IT:123,HR:");
            eq(
                    c,
                    "SELECT (SELECT COUNT(*) FROM emp e, phone p WHERE e.id = p.emp_id(+)"
                            + " AND e.dept_id = d.id) FROM dept d ORDER BY d.id",
                    "1,0");
            eq(
                    c,
                    "SELECT p.num FROM dept d INNER JOIN emp e ON e.dept_id = d.id, phone p"
                            + " WHERE p.emp_id(+) = e.id",
                    "123");
            eq(
                    c,
                    "SELECT d.name || COUNT(e.id) FROM (SELECT id, name FROM dept) d, emp e"
                            + " WHERE d.id = e.dept_id(+) AND d.id BETWEEN 1 AND 2"
                            + " GROUP BY d.name ORDER BY 1",
                    "HR0,IT1");
            s.execute(
                    "CREATE VIEW v AS SELECT d.name dname, e.name ename FROM dept d, emp e"
                            + " WHERE d.id = e.dept_id(+)");
            eq(c, "SELECT dname || ename FROM v ORDER BY dname", "HR,ITAnn");
            // parameters keep their positions when predicates move
            try (PreparedStatement p =
                    c.prepareStatement(from + "d.id > ? AND d.id = e.dept_id(+) AND e.id(+) = ?")) {
                p.setInt(1, 0);
                p.setInt(2, 10);
                try (ResultSet r = p.executeQuery()) {
                    int rows = 0;
                    while (r.next()) rows++;
                    check(rows == 2, "rows with parameters: " + rows);
                }
            }
            eq(
                    c,
                    from + "d.id = e.dept_id(+) AND e.name(+) || 'x' = 'Annx' AND ROWNUM <= 5",
                    "IT:Ann,HR:");
            // numbered, named and plain parameters keep their SQLite numbers
            for (String first : new String[] {"?1", ":low"}) {
                try (PreparedStatement p =
                        c.prepareStatement(
                                from
                                        + "d.id > "
                                        + first
                                        + " AND d.id = e.dept_id(+)"
                                        + " AND e.id(+) = ? ORDER BY d.id")) {
                    p.setInt(1, 0);
                    p.setInt(2, 10);
                    try (ResultSet r = p.executeQuery()) {
                        StringBuilder b = new StringBuilder();
                        while (r.next()) b.append(r.getString(1)).append(',');
                        // "Ann" shows that the second parameter got the value 10
                        check(b.toString().equals("IT:Ann,HR:,"), first + ": " + b);
                    }
                }
            }
            refused(c, from + "d.id = e.dept_id(+) OR e.id = 1");
            refused(c, from + "d.id(+) = e.dept_id(+)");
            refused(c, from + "d.id = e.dept_id(+) AND e.id = d.id(+)");
            refused(c, from + "d.id = e.dept_id(+) AND e.id(+) IN (SELECT 1 FROM dual)");
            fails(c, "SELECT * FROM dept d, emp e WHERE id = e.dept_id(+)");
            refused(c, "SELECT e.name(+) FROM emp e");
            refused(
                    c,
                    "SELECT * FROM dept d, emp e LEFT JOIN phone p ON p.emp_id = e.id"
                            + " WHERE d.id = e.dept_id(+)");
            refused(c, "SELECT (SELECT COUNT(*) FROM emp e WHERE e.dept_id(+) = d.id) FROM dept d");
        }
    }

    @Test
    public void modifyAndMergeDelete(@org.junit.jupiter.api.io.TempDir java.io.File dir)
            throws Exception {
        String url = "jdbc:sqlite:" + new java.io.File(dir, "m.db") + "?oracle_mode=true";
        try (Connection c = DriverManager.getConnection(url);
                Statement s = c.createStatement()) {
            s.execute("PRAGMA foreign_keys = ON");
            s.execute("CREATE SEQUENCE seq");
            s.execute(
                    "CREATE TABLE p(id INTEGER PRIMARY KEY AUTOINCREMENT, name VARCHAR2(3) NOT"
                            + " NULL, note VARCHAR2(10) DEFAULT 'x', n NUMBER)");
            s.execute("CREATE TABLE child(p_id INT REFERENCES p(id) ON DELETE CASCADE)");
            s.execute("CREATE INDEX p_name ON p(name)");
            s.execute("CREATE TABLE log(id INT)");
            s.execute(
                    "CREATE TRIGGER p_log AFTER INSERT ON p BEGIN INSERT INTO log VALUES (new.id);"
                            + " END");
            s.execute("CREATE VIEW pv AS SELECT name FROM p");
            s.execute("INSERT INTO p(name) VALUES ('abc')");
            s.execute("INSERT INTO child VALUES (1)");
            fails(c, "INSERT INTO p(name) VALUES ('abcd')");

            s.execute("ALTER TABLE p MODIFY name VARCHAR2(5)");
            s.execute("INSERT INTO p(name) VALUES ('abcde')");
            fails(c, "INSERT INTO p(name) VALUES ('abcdef')");
            fails(c, "INSERT INTO p(name) VALUES (NULL)");
            fails(c, "ALTER TABLE p MODIFY name VARCHAR2(4)"); // a value is too long
            fails(c, "ALTER TABLE p MODIFY name NUMBER"); // the column is not empty
            s.execute("ALTER TABLE p MODIFY (name NULL, note DEFAULT 'y', n VARCHAR2(2))");
            s.execute("INSERT INTO p(name) VALUES (NULL)");
            eq(c, "SELECT note FROM p ORDER BY id", "x,x,y");
            eq(c, "SELECT COUNT(*) FROM child", "1");
            eq(c, "SELECT COUNT(*) FROM log", "3");
            eq(c, "SELECT COUNT(*) FROM pv", "3");
            eq(c, "SELECT name FROM sqlite_master WHERE type='index' AND tbl_name='p'", "p_name");
            eq(c, "SELECT seq FROM sqlite_sequence WHERE name='p'", "3");
            eq(c, "PRAGMA foreign_keys", "1");

            s.execute("CREATE TABLE t(id INT, v INT)");
            s.execute("CREATE TABLE src(id INT, v INT)");
            s.execute("INSERT INTO t VALUES (1, 10), (2, 20), (3, 30)");
            s.execute("INSERT INTO src VALUES (1, 100), (2, 200), (4, 400)");
            // DELETE WHERE sees the updated values and only the updated rows
            int n =
                    s.executeUpdate(
                            "MERGE INTO t d USING src s ON (d.id = s.id) WHEN MATCHED THEN UPDATE"
                                    + " SET d.v = s.v DELETE WHERE d.v > 150 OR d.id = 3 WHEN NOT"
                                    + " MATCHED THEN INSERT (id, v) VALUES (s.id, s.v)");
            check(n == 3, "merge count " + n);
            eq(c, "SELECT id || ':' || v FROM t ORDER BY id", "1:100,3:30,4:400");
            // a DELETE branch, with the parameter in its condition
            try (PreparedStatement p =
                    c.prepareStatement(
                            "MERGE INTO t d USING src s ON (d.id = s.id) WHEN MATCHED THEN DELETE"
                                    + " WHERE s.v > ? WHEN NOT MATCHED THEN INSERT (id, v) VALUES"
                                    + " (s.id, s.v)")) {
                p.setInt(1, 150);
                int count = p.executeUpdate();
                check(count == 2, "delete count " + count);
            }
            eq(c, "SELECT id || ':' || v FROM t ORDER BY id", "1:100,2:200,3:30");
            fails(
                    c,
                    "MERGE INTO t d USING src s ON (d.id = s.id) WHEN MATCHED THEN UPDATE SET d.id"
                            + " = 9 DELETE WHERE 1 = 1");
            // temporary tables keep their indexes and triggers, a rowid column hides nothing
            s.execute("CREATE TEMP TABLE tt(rowid TEXT, v VARCHAR2(3) NOT NULL)");
            s.execute("CREATE INDEX tt_v ON tt(v)");
            s.execute("CREATE TRIGGER tt_t AFTER DELETE ON tt BEGIN SELECT 1; END");
            s.execute("INSERT INTO tt(_rowid_, rowid, v) VALUES (42, 'a', 'b')");
            s.execute("CREATE TABLE ora_modify_copy(x INT)");
            try (ResultSet open = s.executeQuery("SELECT * FROM tt")) {
                s.executeUpdate("ALTER TABLE tt MODIFY v NOT NULL DISABLE");
                check(open.isClosed(), "previous result still open");
                check(s.getUpdateCount() == 0, "update count");
            }
            s.execute("INSERT INTO tt(rowid) VALUES ('n')");
            eq(c, "SELECT _rowid_ FROM tt WHERE v = 'b'", "42");
            eq(
                    c,
                    "SELECT name FROM sqlite_temp_master WHERE tbl_name='tt' AND type<>'table'"
                            + " ORDER BY name",
                    "tt_t,tt_v");
            s.execute("CREATE TABLE k(id INTEGER PRIMARY KEY, n INT)");
            s.execute("CREATE TEMP TABLE ora_merge_rows(r INT)");
            s.execute("INSERT INTO ora_merge_rows VALUES (7)");
            fails(
                    c,
                    "MERGE INTO k USING src s ON (k.n = s.id) WHEN MATCHED THEN UPDATE SET id = 9"
                            + " DELETE WHERE 1 = 1");
            s.execute(
                    "MERGE INTO k USING src s ON (k.n = s.id) WHEN MATCHED THEN DELETE WHEN NOT"
                            + " MATCHED THEN INSERT (n) VALUES (s.id)");
            eq(c, "SELECT r FROM ora_merge_rows", "7");
            // a MERGE which fails to prepare leaves no temporary table
            fails(c, "MERGE INTO k USING missing s ON (k.n = s.id) WHEN MATCHED THEN DELETE");
            eq(c, "SELECT COUNT(*) FROM sqlite_temp_master WHERE name LIKE 'ora_merge_%'", "1");
        }
    }

    @Test
    public void datesAndOtherOracleSyntax() throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite::memory:?oracle_mode=true");
                Statement s = c.createStatement()) {
            s.execute("CREATE TABLE f(d DATE, n INT)");
            s.execute("INSERT INTO f VALUES (DATE '2027-01-15', 5)");
            row(
                    c,
                    "SELECT d, d + 1, d - 1, 1 + d, d + n - 2, d - DATE '2027-01-01', d + 0.5 FROM"
                            + " f",
                    "2027-01-15 00:00:00|2027-01-16 00:00:00|2027-01-14 00:00:00|"
                            + "2027-01-16 00:00:00|2027-01-18 00:00:00|14|2027-01-15 12:00:00");
            row(
                    c,
                    "SELECT d + INTERVAL '1' MONTH, d - INTERVAL '1' YEAR, d + INTERVAL '2' HOUR"
                            + " FROM f",
                    "2027-02-15 00:00:00|2026-01-15 00:00:00|2027-01-15 02:00:00");
            row(c, "SELECT TIMESTAMP '2027-01-01 10:00:00' FROM dual", "2027-01-01 10:00:00");
            // ordinary arithmetic keeps its meaning
            row(
                    c,
                    "SELECT 2 + 3 * 4 - 1, -2 - -3, 10 - 2 - 3, 1 + 2.5, n + NULL, 'a' || n + 1,"
                            + " (n + 1) * 2, CASE WHEN n - 5 = 0 THEN -1 ELSE n + 1 END FROM f",
                    "13|1|5|3.5|null|a6|12|-1");
            eq(c, "SELECT n FROM f WHERE n BETWEEN -1 AND n + 1 AND d > DATE '2027-01-01'", "5");

            s.execute("CREATE TABLE ix(id INTEGER PRIMARY KEY)");
            try (ResultSet plan =
                    s.executeQuery("EXPLAIN QUERY PLAN SELECT * FROM ix WHERE id = 5 - 1")) {
                check(plan.next(), "plan");
                check(plan.getString("detail").startsWith("SEARCH"), plan.getString("detail"));
            }

            s.execute("CREATE TABLE u(a INT)");
            s.execute("ALTER TABLE u ADD (b VARCHAR2(2), x INT DEFAULT 1)");
            s.execute("INSERT INTO u(a, b) VALUES (1, 'ab')");
            fails(c, "INSERT INTO u(a, b) VALUES (1, 'abc')");
            s.execute("ALTER TABLE u DROP (b, x)");
            s.execute("INSERT INTO u VALUES (3)");
            row(
                    c,
                    "SELECT ROUND(STDDEV(a), 6), VARIANCE(a), VAR_POP(a), LENGTHB('é') FROM u",
                    "1.414214|2.0|1.0|2");
            eq(
                    c,
                    "SELECT ROUND(STDDEV_POP(x) / 1e308, 6) FROM (SELECT 1e308 x UNION ALL SELECT"
                            + " -1e308)",
                    "1.0");
            fails(c, "SELECT STDDEV('abc') FROM dual");
            fails(c, "SELECT DATE '2027-01-01' + DATE '2027-01-01' FROM dual");
            fails(c, "CREATE TABLE bad(d DATE DEFAULT (DATE '2027-01-01' + 1))");
            eq(
                    c,
                    "SELECT TIMESTAMP '2027-01-01 10:00:00 +02:00' + 1 FROM dual",
                    "2027-01-02 10:00:00 +02:00");
            eq(
                    c,
                    "SELECT TIMESTAMP '2027-01-01 10:00:00 +02:00' - TIMESTAMP '2027-01-01 08:00:00"
                            + " +00:00' FROM dual",
                    "0");
            s.execute("CREATE TABLE h#1(x INT)");
            s.execute("TRUNCATE TABLE h#1");
            s.execute("CREATE TABLE tg(x INT)");
            s.execute("CREATE TRIGGER tg_d AFTER DELETE ON tg BEGIN SELECT 1; END");
            refused(c, "TRUNCATE TABLE tg");
            row(c, "SELECT replace('a b', ' ', ''), replace('a b', ' ', NULL) FROM dual", "ab|ab");
            s.execute("CREATE SEQUENCE main.sq ORDER");
            eq(c, "SELECT main.sq.nextval FROM dual", "1");
            s.execute("ALTER SEQUENCE sq RESTART WITH 10 INCREMENT BY 5");
            eq(c, "SELECT sq.nextval FROM dual", "10");
            eq(c, "SELECT sq.nextval FROM dual", "15");
            s.execute("ALTER SEQUENCE IF EXISTS nope RESTART WITH 1");
            fails(c, "ALTER SEQUENCE nope RESTART WITH 1");
            s.execute("CREATE TABLE t2(c1 INT, c2 INT)");
            s.execute("CREATE UNIQUE INDEX i2 ON t2(c1, c2)");
            s.execute("INSERT INTO t2 VALUES (NULL, 1)");
            fails(c, "INSERT INTO t2 VALUES (NULL, 1)");
            s.execute("INSERT INTO t2 VALUES (NULL, NULL)");
            s.execute("INSERT INTO t2 VALUES (NULL, NULL)");
            s.execute("INSERT INTO t2 VALUES (1, NULL)");
            fails(c, "INSERT INTO t2 VALUES (1, NULL)");
            s.execute("CREATE UNIQUE INDEX IF NOT EXISTS i2 ON t2(c1, c2)");
            s.execute("DROP INDEX i2");
            s.execute("INSERT INTO t2 VALUES (NULL, 1)");
            fails(c, "CREATE UNIQUE INDEX i2 ON t2(c1, c2)");
            eq(c, "SELECT count(*) FROM sqlite_master WHERE name LIKE 'i2%'", "0");
            s.execute("CREATE TABLE t3(c1 VARCHAR2(5) COLLATE NOCASE, c2 INT)");
            s.execute("CREATE INDEX i3$ora_null ON t3(c2)");
            s.execute("CREATE UNIQUE INDEX i4 ON t3(c1, c2)");
            s.execute("INSERT INTO t3 VALUES ('a', NULL)");
            fails(c, "INSERT INTO t3 VALUES ('A', NULL)");
            s.execute("INSERT INTO t3 VALUES (NULL, 0)");
            s.execute("INSERT INTO t3 VALUES ('0', NULL)");
            row(c, "SELECT replace('abc', 'b'), replace('abc', NULL) FROM dual", "ac|abc");
            s.execute("CREATE SEQUENCE si");
            s.execute("ALTER SEQUENCE si INCREMENT BY 5");
            eq(c, "SELECT si.nextval FROM dual", "1");
            s.execute("ALTER SEQUENCE si INCREMENT BY 3");
            eq(c, "SELECT si.nextval FROM dual", "4");
            s.execute("CREATE UNIQUE INDEX \"i\"\"5\" ON t3(c2, c1)");
            s.execute("DROP INDEX \"i\"\"5\"");
            eq(c, "SELECT count(*) FROM sqlite_master WHERE name LIKE 'i\"5%'", "0");
            s.execute("CREATE TABLE vc(a VARCHAR(1 CHAR), b VARCHAR(2 BYTE))");
            s.execute("INSERT INTO vc VALUES ('é', 'é')");
            fails(c, "INSERT INTO vc VALUES ('ab', 'a')");
            s.execute("ALTER TABLE vc MODIFY COLUMN a VARCHAR(3)");
            s.execute("INSERT INTO vc VALUES ('abc', 'a')");
            eq(c, "SELECT RATIO_TO_REPORT(a) OVER () FROM u ORDER BY a", "0.25,0.75");
            s.execute("COMMENT ON TABLE u IS 'x'");
            s.execute("CREATE SYNONYM s2 FOR u");
            eq(c, "SELECT COUNT(*) FROM s2", "2");
            s.execute("DROP SYNONYM s2");
            s.execute("TRUNCATE TABLE u");
            eq(c, "SELECT COUNT(*) FROM u", "0");
        }
    }

    static void fails(Connection c, String sql) {
        try (Statement s = c.createStatement()) {
            s.execute(sql);
            check(false, "accepted: " + sql);
        } catch (SQLException expected) {
            // an ordinary SQL error
        }
    }

    @Test
    public void secondReview() throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite::memory:?oracle_mode=true");
                Statement s = c.createStatement()) {
            eq(c, "SELECT TO_DATE('2027/03/05', 'YYYY-MM-DD') FROM dual", "2027-03-05 00:00:00");
            eq(
                    c,
                    "SELECT TO_DATE(TO_CHAR(TO_DATE('2027-03-05','YYYY-MM-DD'), 'DD MONTH-YYYY'),"
                            + " 'DD MONTH-YYYY') FROM dual",
                    "2027-03-05 00:00:00");
            eq(c, "SELECT TO_DATE('20270305', 'YYYYMMDD') FROM dual", "2027-03-05 00:00:00");
            eq(c, "SELECT TO_DATE('2027 064', 'YYYY DDD') FROM dual", "2027-03-05 00:00:00");
            fails(c, "SELECT TO_DATE('2027-02-30', 'YYYY-MM-DD') FROM dual");
            eq(
                    c,
                    "SELECT LAST_DAY(TO_TIMESTAMP('2027-02-10 10:00:00.25',"
                            + " 'YYYY-MM-DD HH24:MI:SS.FF')) FROM dual",
                    "2027-02-28 10:00:00");
            String face = "\uD83D\uDE00";
            eq(c, "SELECT REGEXP_INSTR('" + face + "a', 'a') FROM dual", "2");
            eq(c, "SELECT REGEXP_SUBSTR('" + face + "ab', '.', 2) FROM dual", "a");
            eq(c, "SELECT SUBSTR('" + face + "ab', 2, 1) FROM dual", "a");
            eq(c, "SELECT INSTR('" + face + "a', 'a') FROM dual", "2");
            eq(c, "SELECT NANVL(1, NULL) FROM dual", "1");
            fails(c, "SELECT WIDTH_BUCKET(5, 0, 10, 2.5) FROM dual");
            fails(c, "MERGE INTO");
            fails(c, "MERGE INTO t USING dual ON");

            s.execute("CREATE TABLE m(id NUMBER, n NUMBER NOT NULL ENABLE NOVALIDATE)");
            fails(c, "INSERT INTO m VALUES (1, NULL)");
            s.execute("INSERT INTO m VALUES (1, 9007199254740993)");
            eq(c, "SELECT MEDIAN(n) FROM m", "9007199254740993");
            fails(c, "SELECT id FROM m WHERE ROWNUM <= ?1 AND id > ?");

            s.execute("CREATE TABLE w(k TEXT PRIMARY KEY, v TEXT NOT NULL) WITHOUT ROWID");
            String merge =
                    "MERGE INTO w USING (SELECT ? AS k FROM dual) s ON (w.k = s.k)"
                            + " WHEN MATCHED THEN UPDATE SET v = ? || '?99'"
                            + " WHEN NOT MATCHED THEN INSERT (k, v) VALUES (s.k, 'new')";
            try (PreparedStatement p = c.prepareStatement(merge)) {
                check(p.getParameterMetaData().getParameterCount() == 2, "parameter count");
                p.setString(1, "a");
                p.setString(2, "b");
                p.addBatch();
                p.setString(1, "c");
                p.executeBatch();
                p.executeUpdate(); // uses the values set after addBatch
                eq(c, "SELECT k FROM w ORDER BY k", "a,c");
                p.setString(1, "a");
                p.executeUpdate();
                eq(c, "SELECT v FROM w WHERE k = 'a'", "b?99");
            }
            String insert =
                    "MERGE INTO w USING (SELECT ? AS k, ? AS v FROM dual) s ON (w.k = s.k)"
                            + " WHEN NOT MATCHED THEN INSERT (k, v) VALUES (s.k, s.v)";
            try (PreparedStatement p = c.prepareStatement(insert)) {
                p.setString(1, "d");
                p.setString(2, "ok");
                p.addBatch();
                p.setString(1, "e");
                p.setString(2, null);
                p.addBatch();
                try {
                    p.executeBatch();
                    check(false, "NULL accepted");
                } catch (BatchUpdateException e) {
                    int[] counts = e.getUpdateCounts();
                    check(counts.length == 1 && counts[0] == 1, "completed entries");
                }
                eq(c, "SELECT k FROM w WHERE k IN ('d', 'e')", "d");
            }
        }
    }

    @Test
    public void oracleModeNeedsAnExactParameter(@org.junit.jupiter.api.io.TempDir java.io.File dir)
            throws Exception {
        String path = new java.io.File(dir, "plain.db").getAbsolutePath();
        try (Connection c =
                DriverManager.getConnection(
                        "jdbc:sqlite:file:" + path.replace('\\', '/') + "?x_oracle_mode=true")) {
            check(c instanceof SQLiteConnection, "not a plain connection");
        }
    }

    @Test
    public void readOnlyDatabase(@org.junit.jupiter.api.io.TempDir java.io.File dir)
            throws Exception {
        String url = "jdbc:sqlite:" + new java.io.File(dir, "ro.db").getAbsolutePath();
        try (Connection c = DriverManager.getConnection(url);
                Statement s = c.createStatement()) {
            s.execute("CREATE TABLE t(a)");
        }
        SQLiteConfig config = new SQLiteConfig();
        config.setReadOnly(true);
        try (Connection c =
                DriverManager.getConnection(url + "?oracle_mode=true", config.toProperties())) {
            eq(c, "SELECT NVL(NULL, 1) FROM dual", "1");
        }
    }
}
