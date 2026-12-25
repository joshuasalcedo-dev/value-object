package io.joshuasalcedo.valueobject.financial;

import io.joshuasalcedo.valueobject.core.ValueObjectException;
import io.joshuasalcedo.valueobject.temporal.DateRange;
import org.jspecify.annotations.Nullable;

import java.util.Optional;

/**
 * What was sold over a day or a longer period, as a till, a marketplace or a payment service reports it: a
 * {@link BillingDocument} whose {@link #total() total} is the net sales, with the transactions in its
 * {@link #tables() tables}.
 *
 * <pre>{@code
 * SalesReport report = SalesReport.parse(text);
 * report.date();        // Optional[2026-03-04]
 * report.netSales();    // Optional[USD 1,204.80]
 * report.grossSales();  // empty when it prints none
 * report.tables();      // the transactions: Date, Amount, Fee, Net, Description
 * }</pre>
 *
 * <p>The amounts are those printed. Whether the transactions add up to them is another question.
 *
 * @author JoshuaSalcedo
 * @since 2.0.1
 */
public interface SalesReport extends BillingDocument {

    /**
     * {@return it read as a sales report}
     *
     * @param text the report's text
     */
    static SalesReport parse(String text) {
        return BillingDocumentReader.salesReport(text);
    }

    /** {@return the sales after fees, as printed} */
    default Optional<Money> netSales() {
        return total();
    }

    /** {@return the sales before fees, as printed} */
    Optional<Money> grossSales();

    /** {@return the fees taken from them, as printed} */
    Optional<Money> fees();

    /** {@return the period it covers; for a report of one day, that day} */
    Optional<DateRange> period();

    /**
     * A sales report's data.
     *
     * @param fields     what it shares with bills, invoices and receipts
     * @param grossSales the sales before fees
     * @param fees       the fees
     * @param period     the period it covers
     */
    record Data(Fields fields, Optional<Money> grossSales, Optional<Money> fees, Optional<DateRange> period)
            implements SalesReport {
        /** Makes a sales report's data; a null part is empty. */
        public Data {
            grossSales = grossSales == null ? Optional.empty() : grossSales;
            fees = fees == null ? Optional.empty() : fees;
            period = period == null ? Optional.empty() : period;
        }
    }

    /**
     * {@return it as a {@link SalesReport}, or empty when it is not one; never throws}
     *
     * @param text any text
     */
    public static Optional<SalesReport> tryParse(@Nullable String text) {
        if (text == null) return Optional.empty();
        try {
            return Optional.of(parse(text));
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    /**
     * {@return whether it is a {@link SalesReport}}
     *
     * @param text any text
     */
    public static boolean isValid(@Nullable String text) {
        return tryParse(text).isPresent();
    }

}
