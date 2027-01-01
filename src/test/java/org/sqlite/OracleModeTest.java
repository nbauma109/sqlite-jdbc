package org.sqlite;

import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import java.sql.*;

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

    static void refused(Connection c, String sql) {
        try (Statement s = c.createStatement()) {
            s.execute(sql);
            check(false, "accepted: " + sql);
        } catch (SQLException e) {
            check(e instanceof SQLFeatureNotSupportedException, sql + " -> " + e.getMessage());
        }
    }

    static void check(boolean ok, String msg) {
        assertTrue(ok, msg);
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
            refused(c, "SELECT * FROM emp e, emp b WHERE e.boss = b.id(+)");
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
    public void oracleModeNeedsAnExactParameter(@org.junit.jupiter.api.io.TempDir java.io.File dir)
            throws Exception {
        String path = new java.io.File(dir, "plain.db").getAbsolutePath();
        try (Connection c =
                DriverManager.getConnection("jdbc:sqlite:" + path + "?x_oracle_mode=true")) {
            assertTrue(c instanceof SQLiteConnection);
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
