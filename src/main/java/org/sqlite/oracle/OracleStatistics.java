package org.sqlite.oracle;

import org.sqlite.Function;

import java.sql.Connection;
import java.sql.SQLException;

/** STDDEV, VARIANCE and their sample and population forms. */
final class OracleStatistics extends Function.Aggregate {

    private final boolean population, root, singleIsZero;
    // plain fields, so that the copy made for each group starts empty
    private long count;
    private double mean, squares;

    private OracleStatistics(boolean population, boolean root, boolean singleIsZero) {
        this.population = population;
        this.root = root;
        this.singleIsZero = singleIsZero;
    }

    static void register(Connection c) throws SQLException {
        // Oracle: STDDEV and VARIANCE of one value are 0, the _SAMP forms are NULL
        Function.create(c, "STDDEV", new OracleStatistics(false, true, true), 1, 0);
        Function.create(c, "STDDEV_SAMP", new OracleStatistics(false, true, false), 1, 0);
        Function.create(c, "STDDEV_POP", new OracleStatistics(true, true, false), 1, 0);
        Function.create(c, "VARIANCE", new OracleStatistics(false, false, true), 1, 0);
        Function.create(c, "VAR_SAMP", new OracleStatistics(false, false, false), 1, 0);
        Function.create(c, "VAR_POP", new OracleStatistics(true, false, false), 1, 0);
    }

    @Override
    protected void xStep() throws SQLException {
        if (value_type(0) == 5) return; // NULL
        double x = value_double(0);
        double delta = x - mean;
        mean += delta / ++count;
        squares += delta * (x - mean);
    }

    @Override
    protected void xFinal() throws SQLException {
        if (count == 0 || count == 1 && !population && !singleIsZero) {
            result();
        } else if (count == 1) {
            result(0.0);
        } else {
            double variance = squares / (population ? count : count - 1);
            result(root ? Math.sqrt(variance) : variance);
        }
    }
}
