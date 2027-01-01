package org.sqlite.oracle;

import org.sqlite.Function;

import java.math.BigDecimal;
import java.math.MathContext;
import java.sql.Connection;
import java.sql.SQLException;

/** STDDEV, VARIANCE and their sample and population forms. */
final class OracleStatistics extends Function.Aggregate {

    private final boolean population, root, singleIsZero;
    // immutable values, so that the copy made for each group starts empty
    private long count;
    private BigDecimal sum = BigDecimal.ZERO, squares = BigDecimal.ZERO; // exact
    private boolean infinite;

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
        int type = value_type(0);
        if (type == 5) return; // NULL
        BigDecimal x;
        if (type == 1) {
            x = BigDecimal.valueOf(value_long(0));
        } else if (type == 2) {
            double d = value_double(0);
            if (Double.isInfinite(d)) {
                infinite = true;
                count++;
                return;
            }
            x = new BigDecimal(d);
        } else {
            try {
                if (type != 3) throw new NumberFormatException();
                x = new BigDecimal(value_text(0).trim());
                if (Math.abs(x.scale()) > 400) throw new NumberFormatException();
            } catch (NumberFormatException e) {
                throw new SQLException("ORA-01722: invalid number");
            }
        }
        count++;
        sum = sum.add(x);
        squares = squares.add(x.multiply(x));
    }

    @Override
    protected void xFinal() throws SQLException {
        if (count == 0 || count == 1 && !population && !singleIsZero || count > 1 && infinite) {
            result();
        } else if (count == 1) {
            result(0.0);
        } else {
            BigDecimal n = BigDecimal.valueOf(count);
            BigDecimal divisor = n.multiply(population ? n : BigDecimal.valueOf(count - 1));
            BigDecimal variance =
                    n.multiply(squares)
                            .subtract(sum.multiply(sum))
                            .divide(divisor, MathContext.DECIMAL128);
            if (!root) {
                result(variance.doubleValue());
                return;
            }
            // scaled, as the variance may not fit in a double when its root does
            int half = (variance.precision() - variance.scale()) / 2;
            double scaled = Math.sqrt(variance.movePointLeft(2 * half).doubleValue());
            result(scaled * Math.pow(10, half));
        }
    }
}
