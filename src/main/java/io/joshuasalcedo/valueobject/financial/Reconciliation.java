package io.joshuasalcedo.valueobject.financial;

import io.joshuasalcedo.valueobject.core.ValueObjectException;
import io.joshuasalcedo.valueobject.table.Table;
import org.jspecify.annotations.Nullable;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Whether a document's amounts add up: what was read, checked against the document's own arithmetic.
 *
 * <pre>{@code
 * Reconciliation r = Reconciliation.of(SalesReport.parse(text));
 * r.status();        // VERIFIED, MISMATCH, PARTIAL or UNPARSED
 * r.diff();          // Optional[USD -20.00]: the rows come to 20.00 less than the total printed
 * r.failed();        // [Check[name=sum of net = total, where=3 tables, expected=120.00, actual=100.00, ...]]
 * r.rows();          // the transactions, each with its gross, fee and net
 * }</pre>
 *
 * <p>The checks, each made only where the document prints its parts:
 * <ul>
 *   <li>a transaction: gross less fee is net;</li>
 *   <li>a line item: quantity times unit price is its amount;</li>
 *   <li>all transactions: their net (gross, fee) comes to the net (gross, fee) printed;</li>
 *   <li>all line items: they come to the subtotal, or to the total;</li>
 *   <li>subtotal and tax come to the total, or the total includes the tax;</li>
 *   <li>the cash given less the change is the total.</li>
 * </ul>
 *
 * <p>A total that was not printed legibly, and was worked out from the other amounts, is never verified: there is nothing
 * to check it against.
 *
 * @param status what the checks say
 * @param checks every check made, in the order above
 * @param rows   the transactions of a table with gross, fee and net columns
 * @author JoshuaSalcedo
 * @since 2.0.1
 */
public record Reconciliation(Status status, List<Check> checks, List<Row> rows) {

    /** How far apart two amounts can be and still be taken as equal, unless said otherwise: one cent. */
    public static final BigDecimal CENT = new BigDecimal("0.01");

    /** What the checks say. */
    public enum Status {
        /** The total is what the document's own amounts come to, and no check failed. */
        VERIFIED,
        /** A check failed: something was misread, or the document itself is wrong. */
        MISMATCH,
        /** Something was read, but the document prints nothing to check the total against. */
        PARTIAL,
        /** Neither a total nor a row was read. */
        UNPARSED
    }

    /**
     * One check.
     *
     * @param name     what was compared, e.g. {@code "sum of net = total"}
     * @param where    where, e.g. {@code "page 2, row 14"}; "document" for the whole
     * @param expected what the document prints
     * @param actual   what its parts come to
     * @param passed   whether they are equal, within the tolerance
     */
    public record Check(String name, String where, Money expected, Money actual, boolean passed) {

        /** {@return the parts less the amount printed: negative when something is missing} */
        public Money diff() {
            return actual.subtract(expected);
        }
    }

    /**
     * One transaction.
     *
     * @param page    the page it is on
     * @param number  which of the page's transactions it is, from 1
     * @param cells   its cells as printed
     * @param gross   the amount before the fee
     * @param fee     the fee
     * @param net     the amount after the fee
     * @param derived whether one of the three was not printed legibly, and is worked out from the other two
     */
    public record Row(int page, int number, List<String> cells, Optional<Money> gross, Optional<Money> fee,
                      Optional<Money> net, boolean derived) {

        /** Copies the cells. */
        public Row {
            cells = List.copyOf(cells);
        }

        /** {@return whether all three amounts are known} */
        public boolean complete() {
            return gross.isPresent() && fee.isPresent() && net.isPresent();
        }
    }

    /** Copies the lists. */
    public Reconciliation {
        if (status == null) throw new ValueObjectException("A reconciliation needs a status");
        checks = checks == null ? List.of() : List.copyOf(checks);
        rows = rows == null ? List.of() : List.copyOf(rows);
    }

    /** {@return the result for something no document was read from} */
    public static Reconciliation unparsed() {
        return new Reconciliation(Status.UNPARSED, List.of(), List.of());
    }

    /**
     * Checks a document, to the cent.
     *
     * @param document the document
     * @return whether it adds up
     */
    public static Reconciliation of(BillingDocument document) {
        return of(document, document.tables(), CENT);
    }

    /**
     * Checks a document against tables read apart from its text, as a PDF's are from where its words stand.
     *
     * @param document  the document
     * @param tables    its tables, in order
     * @param tolerance how far apart two amounts can be and still be equal; zero for none
     * @return whether it adds up
     * @throws ValueObjectException if the tolerance is negative
     */
    public static Reconciliation of(BillingDocument document, List<Table> tables, BigDecimal tolerance) {
        if (tolerance == null || tolerance.signum() < 0) throw new ValueObjectException("A tolerance cannot be negative");
        return new Reconciler(document, tolerance).reconcile(tables);
    }

    /** {@return whether the document adds up} */
    public boolean verified() {
        return status == Status.VERIFIED;
    }

    /** {@return the checks that failed} */
    public List<Check> failed() {
        return checks.stream().filter(c -> !c.passed()).toList();
    }

    /** {@return how far off it is: of the whole document where that failed, else of the first row that did} */
    public Optional<Money> diff() {
        List<Check> failed = failed();
        return failed.stream().filter(c -> c.where().equals(Reconciler.DOCUMENT)).findFirst()
                .or(() -> failed.stream().findFirst()).map(Check::diff);
    }

    /** One reading of a document's arithmetic. */
    private static final class Reconciler {

        static final String DOCUMENT = "document";
        private static final Pattern GROSS = Pattern.compile("(?:(?:total|sales?) )?(?:gross|amount?)(?: (?:amount|sales?|total))?|price|charged");
        private static final Pattern FEE = Pattern.compile(".*\\b(?:fees?|commissions?|deductions?)\\b.*");
        private static final Pattern NET = Pattern.compile(".*\\bnett?\\b.*|payout|earnings?");
        private static final Pattern AMOUNT = Pattern.compile("[(-]?\\s?[$€£¥₱₹]?\\s?-?\\d[\\d,]*(?:\\.\\d+)?\\)?");

        private final BillingDocument document;
        private final BigDecimal tolerance;
        private final Currency currency;
        private final List<Check> checks = new ArrayList<>();
        private final List<Row> rows = new ArrayList<>();
        private boolean proven;

        Reconciler(BillingDocument document, BigDecimal tolerance) {
            this.document = document;
            this.tolerance = tolerance;
            this.currency = document.currency().orElse(FiatCurrency.UNKNOWN);
        }

        Reconciliation reconcile(List<Table> tables) {
            readRows(tables);
            AmountLines lines = AmountLines.of(document.text().lines().toList());
            // a total worked out from the amounts would only be checked against itself
            BillingDocument.Source source = document.sources().get("total");
            boolean printed = source == null || source.form() != BillingDocument.Form.INFERRED;
            Optional<BigDecimal> total = printed ? document.total().map(Money::amount) : Optional.empty();
            for (Row r : rows) {
                if (r.complete() && !r.derived()) check("gross - fee = net", "page " + r.page() + ", row " + r.number(),
                        amount(r.net()), amount(r.gross()).subtract(amount(r.fee())));
            }
            if (!rows.isEmpty()) {
                if (total.isPresent()) proven = check("sum of net = total", DOCUMENT, total.get(), sum(Row::net));
                if (document instanceof SalesReport report) {
                    report.grossSales().ifPresent(g -> check("sum of gross = gross sales", DOCUMENT, g.amount(), sum(Row::gross)));
                    report.fees().ifPresent(f -> check("sum of fees = fees", DOCUMENT, f.amount(), sum(Row::fee)));
                }
            } else {
                lineItems(total);
                taxes(total);
                Optional<BigDecimal> paid = lines.paidLessChange();
                if (total.isPresent() && paid.isPresent()) proven |= check("cash - change = total", DOCUMENT, total.get(), paid.get());
            }
            Status status;
            if (checks.stream().anyMatch(c -> !c.passed())) status = Status.MISMATCH;
            else if (proven) status = Status.VERIFIED;
            else status = document.total().isPresent() || !rows.isEmpty() || !document.lineItems().isEmpty() ? Status.PARTIAL : Status.UNPARSED;
            return new Reconciliation(status, checks, rows);
        }

        private void lineItems(Optional<BigDecimal> total) {
            List<LineItem> items = document.lineItems();
            BigDecimal sum = BigDecimal.ZERO;
            boolean all = !items.isEmpty();
            for (int i = 0; i < items.size(); i++) {
                LineItem item = items.get(i);
                if (item.amount().isEmpty()) {
                    all = false;
                    continue;
                }
                sum = sum.add(item.amount().get().amount());
                if (item.quantity().isPresent() && item.unitPrice().isPresent()) {
                    check("quantity x price = amount", "line " + (i + 1), item.amount().get().amount(),
                            item.quantity().get().amount().multiply(item.unitPrice().get().amount()));
                }
            }
            if (!all) return;
            Optional<BigDecimal> subtotal = document.subtotal().map(Money::amount);
            if (total.isPresent() && equal(sum, total.get())) proven = check("sum of lines = total", DOCUMENT, total.get(), sum);
            else if (subtotal.isPresent()) check("sum of lines = subtotal", DOCUMENT, subtotal.get(), sum);
            else if (total.isPresent()) {
                BigDecimal tax = document.tax().map(Money::amount).orElse(BigDecimal.ZERO);
                proven = check(tax.signum() == 0 ? "sum of lines = total" : "sum of lines + tax = total", DOCUMENT, total.get(), sum.add(tax));
            }
        }

        private void taxes(Optional<BigDecimal> total) {
            if (total.isEmpty() || document.subtotal().isEmpty() || document.tax().isEmpty()) return;
            BigDecimal subtotal = document.subtotal().get().amount();
            boolean included = equal(subtotal, total.get());
            proven |= check(included ? "subtotal, tax included = total" : "subtotal + tax = total", DOCUMENT, total.get(),
                    included ? subtotal : subtotal.add(document.tax().get().amount()));
        }

        // transactions

        private void readRows(List<Table> tables) {
            int[] columns = null;
            int width = 0;
            for (Table t : tables) {
                int[] own = named(t);
                if (own == null) own = columns != null && width == t.width() && !t.hasHeader() ? columns : byArithmetic(t);
                if (own == null) continue;
                columns = own;
                width = t.width();
                int number = 0;
                for (List<String> cells : t.rows()) if (row(t.page(), number + 1, cells, own)) number++;
            }
        }

        private boolean row(int page, int number, List<String> cells, int[] columns) {
            BigDecimal gross = amount(cells.get(columns[0]));
            BigDecimal fee = amount(cells.get(columns[1]));
            BigDecimal net = amount(cells.get(columns[2]));
            int known = (gross == null ? 0 : 1) + (fee == null ? 0 : 1) + (net == null ? 0 : 1);
            if (known < 2) return false;
            for (int i = 0; i < cells.size(); i++) {
                BillingDocumentReader.Field f = cells.get(i).isBlank() ? null : BillingDocumentReader.field(cells.get(i));
                if (f == BillingDocumentReader.Field.TOTAL || f == BillingDocumentReader.Field.SUBTOTAL) return false;
            }
            // the amounts alone, and what the rows above come to: the table's own total
            boolean bare = true;
            for (int i = 0; i < cells.size(); i++) bare &= cells.get(i).isBlank() || i == columns[0] || i == columns[1] || i == columns[2];
            if (bare && rows.size() > 1 && net != null && equal(net, sum(Row::net))) return false;
            boolean derived = known == 2;
            if (gross == null) gross = net.add(fee);
            if (fee == null) fee = gross.subtract(net);
            if (net == null) net = gross.subtract(fee);
            rows.add(new Row(page, number, cells, Optional.of(money(gross)), Optional.of(money(fee)), Optional.of(money(net)), derived));
            return true;
        }

        /** The gross, fee and net columns by their names, or null. */
        private static int @Nullable [] named(Table t) {
            int[] at = {-1, -1, -1};
            for (Table.Column c : t.columns()) {
                String name = BillingDocumentReader.normalize(c.name());
                if (at[2] < 0 && NET.matcher(name).matches()) at[2] = c.index();
                else if (at[1] < 0 && FEE.matcher(name).matches()) at[1] = c.index();
                else if (at[0] < 0 && GROSS.matcher(name).matches()) at[0] = c.index();
            }
            return at[0] < 0 || at[1] < 0 || at[2] < 0 ? null : at;
        }

        /** Three columns side by side of which, in nearly every row, the first less the second is the third; or null. */
        private int @Nullable [] byArithmetic(Table t) {
            for (int c = 0; c + 2 < t.width(); c++) {
                int full = 0;
                int right = 0;
                for (List<String> r : t.rows()) {
                    BigDecimal a = amount(r.get(c));
                    BigDecimal b = amount(r.get(c + 1));
                    BigDecimal d = amount(r.get(c + 2));
                    if (a == null || b == null || d == null || b.signum() == 0) continue;
                    full++;
                    if (equal(a.subtract(b), d)) right++;
                }
                if (full >= 3 && right >= full * 0.9) return new int[] {c, c + 1, c + 2};
            }
            return null;
        }

        // amounts

        private boolean check(String name, String where, BigDecimal expected, BigDecimal actual) {
            boolean passed = equal(expected, actual);
            checks.add(new Check(name, where, money(expected), money(actual), passed));
            return passed;
        }

        private boolean equal(BigDecimal a, BigDecimal b) {
            return a.subtract(b).abs().compareTo(tolerance) <= 0;
        }

        private BigDecimal sum(java.util.function.Function<Row, Optional<Money>> part) {
            return rows.stream().map(part).map(Reconciler::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
        }

        private Money money(BigDecimal amount) {
            return Money.of(amount, currency);
        }

        private static BigDecimal amount(Optional<Money> money) {
            return money.map(Money::amount).orElse(BigDecimal.ZERO);
        }

        private static @Nullable BigDecimal amount(String cell) {
            String s = cell.strip().toUpperCase(Locale.ROOT);
            if (!AMOUNT.matcher(s).matches()) return null;
            boolean negative = s.contains("-") || s.startsWith("(");
            BigDecimal v = new BigDecimal(s.replaceAll("[^\\d.]", ""));
            return negative ? v.negate() : v;
        }
    }
}
