package io.joshuasalcedo.valueobject.format;

import io.joshuasalcedo.valueobject.core.ValueObject;
import io.joshuasalcedo.valueobject.financial.BillingDocument;
import io.joshuasalcedo.valueobject.financial.Currency;
import io.joshuasalcedo.valueobject.financial.Invoice;
import io.joshuasalcedo.valueobject.financial.LineItem;
import io.joshuasalcedo.valueobject.financial.Money;
import io.joshuasalcedo.valueobject.financial.Receipt;
import io.joshuasalcedo.valueobject.financial.ReconciledDocument;
import io.joshuasalcedo.valueobject.financial.Reconciliation;
import io.joshuasalcedo.valueobject.financial.SalesReport;
import io.joshuasalcedo.valueobject.table.Table;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.lang.reflect.RecordComponent;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Writes tables and lists of records as CSV (RFC 4180: comma-separated, quoted when needed, CRLF line ends).
 *
 * <pre>{@code
 * Csv.of(table);                       // its header row, then its rows
 * Csv.of(receipt.lineItems());         // description,quantity,unitPrice,amount,other
 * Csv.of(ValueObject.scan(text));      // type,value,text,start,end,shape
 * }</pre>
 *
 * <p>A cell is the value as text: {@link Money} as {@code "42.50 USD"}, a {@link Currency} as its code, a value object
 * with one part as that part, {@code Optional} as its value or empty, a list as its items joined by {@code "; "}.
 *
 * @author JoshuaSalcedo
 */
public final class Csv {

    private static final String EOL = "\r\n";

    private Csv() {}

    /**
     * {@return its column names, then its rows}
     *
     * @param table a table
     */
    public static String of(Table table) {
        StringBuilder out = new StringBuilder();
        row(table.columns().stream().map(Table.Column::name).toList(), out);
        for (List<String> r : table.rows()) row(r, out);
        return out.toString();
    }

    /**
     * {@return each as CSV, separated by a blank line}
     *
     * @param tables tables
     */
    public static String ofTables(List<Table> tables) {
        return tables.stream().map(Csv::of).collect(Collectors.joining(EOL));
    }

    /**
     * {@return a header of their parts' names, then one row each}
     *
     * @param rows records (line items, found values, ...) or maps (a table's records)
     */
    public static String of(Collection<?> rows) {
        StringBuilder out = new StringBuilder();
        if (rows.isEmpty()) return "";
        Object first = rows.iterator().next();
        List<String> header = new ArrayList<>();
        if (first instanceof Map<?, ?> m) m.keySet().forEach(k -> header.add(String.valueOf(k)));
        else if (first instanceof Record r) for (RecordComponent p : r.getClass().getRecordComponents()) header.add(p.getName());
        else header.add("value");
        row(header, out);
        for (Object o : rows) {
            List<String> cells = new ArrayList<>();
            if (o instanceof Map<?, ?> m) {
                for (String h : header) cells.add(cell(m.get(h)));
            } else if (o instanceof Record r) {
                for (RecordComponent p : r.getClass().getRecordComponents()) cells.add(cell(part(r, p)));
            } else {
                cells.add(cell(o));
            }
            row(cells, out);
        }
        return out.toString();
    }

    /**
     * {@return it as one CSV cell's text (not yet quoted)}
     *
     * @param value anything
     */
    public static String cell(@Nullable Object value) {
        if (value == null) return "";
        if (value instanceof Optional<?> o) return cell(o.orElse(null));
        if (value instanceof Money m) return m.amount().toPlainString() + " " + m.currency().code();
        if (value instanceof Currency c) return c.code();
        if (value instanceof io.joshuasalcedo.valueobject.measurement.UnitOfMeasure u) return u.code();
        if (value instanceof io.joshuasalcedo.valueobject.financial.CardNumber c) return c.masked();
        if (value instanceof BigDecimal d) return d.toPlainString();
        if (value instanceof Enum<?> e) return e.name();
        if (value instanceof Map<?, ?> map) {
            return map.entrySet().stream().map(e -> e.getKey() + "=" + cell(e.getValue())).collect(Collectors.joining("; "));
        }
        if (value instanceof Collection<?> c) return c.stream().map(Csv::cell).collect(Collectors.joining("; "));
        if (value instanceof ValueObject && value instanceof Record r && r.getClass().getRecordComponents().length == 1) {
            return cell(part(r, r.getClass().getRecordComponents()[0]));
        }
        return value.toString();
    }

    // ── reconciled batches ────────────────────────────────────────────────

    /**
     * Writes a batch as one line per document: what it is, its amounts, and whether they add up.
     *
     * @param batch the documents
     * @return the CSV, with a header
     */
    public static String summary(List<ReconciledDocument> batch) {
        return summary(batch, ReconciledDocument.duplicates(batch), false);
    }

    /**
     * Writes the documents of a batch that a person should look at, as {@link #summary} does, with the reason: they do
     * not add up, could not be checked or read, or cover what another one covers.
     *
     * @param batch the documents
     * @return the CSV, with a header
     */
    public static String needsReview(List<ReconciledDocument> batch) {
        return summary(batch, ReconciledDocument.duplicates(batch), true);
    }

    /**
     * Writes every row of a batch: a report's transactions, and the line items of the others.
     *
     * @param batch the documents
     * @return the CSV, with a header
     */
    public static String rows(List<ReconciledDocument> batch) {
        StringBuilder out = new StringBuilder();
        row(List.of("source", "period_start", "page", "row", "description", "quantity", "unit_price", "gross", "fee", "net",
                "currency", "check"), out);
        for (ReconciledDocument d : batch) {
            String day = d.period().map(p -> p.startDate().toString()).orElse("");
            for (Reconciliation.Row r : d.reconciliation().rows()) {
                List<String> words = r.cells().stream().filter(s -> !s.isBlank() && !AMOUNT.matcher(s.strip()).matches()).toList();
                boolean right = r.derived() || r.gross().orElseThrow().subtract(r.fee().orElseThrow()).equals(r.net().orElseThrow());
                row(List.of(text(d.source()), day, String.valueOf(r.page()), String.valueOf(r.number()), text(String.join(" | ", words)),
                        "", "", amount(r.gross()), amount(r.fee()), amount(r.net()), code(r.net()),
                        r.derived() ? "DERIVED" : right ? "OK" : "MISMATCH"), out);
            }
            if (!d.reconciliation().rows().isEmpty() || d.document().isEmpty()) continue;
            int n = 0;
            for (LineItem i : d.document().get().lineItems()) {
                String where = "line " + ++n;
                String check = d.reconciliation().checks().stream().filter(c -> c.where().equals(where)).findFirst()
                        .map(c -> c.passed() ? "OK" : "MISMATCH").orElse("");
                row(List.of(text(d.source()), day, "", String.valueOf(n), text(i.description()),
                        i.quantity().map(q -> q.amount().toPlainString()).orElse(""), amount(i.unitPrice()), "", "",
                        amount(i.amount()), code(i.amount()), check), out);
            }
        }
        return out.toString();
    }

    /**
     * Writes a batch as {@code summary.csv}, {@code rows.csv} and {@code needs_review.csv}, in UTF-8.
     *
     * @param batch  the documents
     * @param folder where to; made when it is not there. Files of those names in it are replaced
     * @throws io.joshuasalcedo.valueobject.core.ValueObjectException if they cannot be written
     */
    public static void export(List<ReconciledDocument> batch, Path folder) {
        try {
            Files.createDirectories(folder);
            Files.writeString(folder.resolve("summary.csv"), summary(batch));
            Files.writeString(folder.resolve("rows.csv"), rows(batch));
            Files.writeString(folder.resolve("needs_review.csv"), needsReview(batch));
        } catch (IOException e) {
            throw new io.joshuasalcedo.valueobject.core.ValueObjectException("Cannot write the CSV files to " + folder, e);
        }
    }

    private static final Pattern AMOUNT = Pattern.compile("[(-]?\\s?[$€£¥₱₹]?\\s?-?\\d[\\d,]*\\.\\d+\\)?");

    private static String summary(List<ReconciledDocument> batch, Map<String, List<String>> duplicates, boolean review) {
        StringBuilder out = new StringBuilder();
        List<String> header = new ArrayList<>(List.of("source", "kind", "status", "issuer", "number", "date", "period_start",
                "period_end", "currency", "subtotal", "tax", "total", "rows", "diff", "duplicate_of"));
        if (review) header.add("reason");
        row(header, out);
        for (ReconciledDocument d : batch) {
            List<String> others = duplicates.getOrDefault(d.source(), List.of());
            Reconciliation r = d.reconciliation();
            if (review && r.verified() && others.isEmpty()) continue;
            Optional<BillingDocument> doc = d.document();
            List<String> cells = new ArrayList<>(List.of(text(d.source()), doc.map(Csv::kind).orElse(""), r.status().name(),
                    text(doc.flatMap(BillingDocument::issuer).map(p -> p.name()).orElse("")),
                    text(doc.flatMap(BillingDocument::number).orElse("")),
                    doc.flatMap(BillingDocument::date).map(Object::toString).orElse(""),
                    d.period().map(p -> p.startDate().toString()).orElse(""), d.period().map(p -> p.endDate().toString()).orElse(""),
                    doc.flatMap(BillingDocument::currency).map(Currency::code).orElse(""),
                    amount(doc.flatMap(BillingDocument::subtotal)), amount(doc.flatMap(BillingDocument::tax)),
                    amount(doc.flatMap(BillingDocument::total)),
                    String.valueOf(r.rows().isEmpty() ? doc.map(x -> x.lineItems().size()).orElse(0) : r.rows().size()),
                    amount(r.diff()), text(String.join("; ", others))));
            if (review) cells.add(text(reason(r, others)));
            row(cells, out);
        }
        return out.toString();
    }

    private static String reason(Reconciliation r, List<String> others) {
        List<String> why = new ArrayList<>();
        switch (r.status()) {
            case MISMATCH -> r.failed().stream().limit(3).forEach(c -> why.add(c.name() + " (" + c.where() + "): expected "
                    + c.expected().amount().toPlainString() + ", got " + c.actual().amount().toPlainString()));
            case PARTIAL -> why.add("nothing printed to check the total against");
            case UNPARSED -> why.add("no total and no rows read");
            case VERIFIED -> { }
        }
        if (r.failed().size() > 3) why.add((r.failed().size() - 3) + " more checks failed");
        if (!others.isEmpty()) why.add("covers the same as " + String.join(", ", others));
        return String.join("; ", why);
    }

    private static String kind(BillingDocument d) {
        return switch (d) {
            case SalesReport r -> "SALES_REPORT";
            case Invoice i -> "INVOICE";
            case Receipt r -> "RECEIPT";
            default -> "BILL";
        };
    }

    private static String amount(Optional<Money> m) {
        return m.map(x -> x.amount().toPlainString()).orElse("");
    }

    private static String code(Optional<Money> m) {
        return m.map(x -> x.currency().code()).orElse("");
    }

    /** Text from a document, which a spreadsheet must not run as a formula. */
    private static String text(String s) {
        return !s.isEmpty() && "=+-@\t\r".indexOf(s.charAt(0)) >= 0 ? "'" + s : s;
    }

    // ── reading ───────────────────────────────────────────────────────────

    /**
     * Reads CSV (RFC 4180: commas, quotes doubled inside quoted cells, CRLF or LF line ends) into rows.
     *
     * @param csv the CSV, its first row the column names
     * @return one map per row, column name to cell text, in column order; an empty cell is {@code ""}
     * @throws io.joshuasalcedo.valueobject.core.ValueObjectException if a quoted cell is not closed
     */
    public static List<Map<String, String>> read(String csv) {
        List<List<String>> lines = cells(csv);
        if (lines.isEmpty()) return List.of();
        List<String> header = lines.getFirst();
        List<Map<String, String>> out = new ArrayList<>();
        for (List<String> line : lines.subList(1, lines.size())) {
            Map<String, String> row = new java.util.LinkedHashMap<>();
            for (int i = 0; i < header.size(); i++) row.put(header.get(i), i < line.size() ? line.get(i) : "");
            out.add(row);
        }
        return out;
    }

    /**
     * Reads CSV into records, a row each, matching column names to the record's parts. Cells are read as
     * {@link #cell(Object)} writes them ({@code "42.50 USD"} for {@code Money}, {@code "2.5 kg"} for a quantity, a
     * value object's text); an empty cell is an empty {@code Optional} or null.
     *
     * @param csv        the CSV, its first row the column names
     * @param recordType the record each row is, e.g. {@code LineItem.class}
     * @param <R>        that record
     * @return the records, in order
     * @throws io.joshuasalcedo.valueobject.core.ValueObjectException if a cell is not what its part holds
     */
    public static <R extends Record> List<R> read(String csv, Class<R> recordType) {
        List<R> out = new ArrayList<>();
        for (Map<String, String> row : read(csv)) {
            Map<String, Object> plain = new java.util.LinkedHashMap<>();
            row.forEach((k, v) -> plain.put(k, v.isEmpty() ? null : v));
            out.add(recordType.cast(Values.convert(plain, recordType)));
        }
        return out;
    }

    /**
     * Reads CSV into a {@link Table}: its first row names the columns, and each column is typed by the value objects
     * most of its cells are, as tables found in text are.
     *
     * @param csv the CSV
     * @return the table
     * @throws io.joshuasalcedo.valueobject.core.ValueObjectException if it has no header row
     */
    public static Table readTable(String csv) {
        List<List<String>> lines = cells(csv);
        if (lines.isEmpty()) throw new io.joshuasalcedo.valueobject.core.ValueObjectException("CSV with no rows");
        List<String> header = lines.getFirst();
        List<List<String>> rows = new ArrayList<>();
        for (List<String> line : lines.subList(1, lines.size())) {
            List<String> row = new ArrayList<>(line);
            while (row.size() < header.size()) row.add("");
            rows.add(row.subList(0, header.size()));
        }
        List<Table.Column> columns = new ArrayList<>();
        for (int c = 0; c < header.size(); c++) {
            int col = c;
            List<String> cells = rows.stream().map(r -> r.get(col)).filter(s -> !s.isBlank()).toList();
            Map<ValueObject.Type, Long> votes = cells.stream().map(ValueObject::identify).flatMap(Optional::stream)
                    .collect(Collectors.groupingBy(t -> t, Collectors.counting()));
            Optional<ValueObject.Type> type = votes.entrySet().stream().max(Map.Entry.comparingByValue())
                    .filter(e -> e.getValue() >= cells.size() * 0.6).map(Map.Entry::getKey);
            boolean numeric = !cells.isEmpty() && cells.stream().filter(s -> s.strip().matches("[-+(]?[$€£¥₱]?\\d[\\d,]*(\\.\\d+)?\\)?%?")).count()
                    >= cells.size() * 0.6;
            columns.add(new Table.Column(c, header.get(c), type, numeric));
        }
        return new Table(1, 0, lines.size() - 1, true, columns, rows, csv);
    }

    /** The cells of every line, quotes resolved. */
    private static List<List<String>> cells(String csv) {
        if (csv == null) throw new io.joshuasalcedo.valueobject.core.ValueObjectException("CSV is required");
        List<List<String>> lines = new ArrayList<>();
        List<String> line = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean quoted = false;
        boolean any = false;
        for (int i = 0; i < csv.length(); i++) {
            char c = csv.charAt(i);
            if (quoted) {
                if (c == '"' && i + 1 < csv.length() && csv.charAt(i + 1) == '"') {
                    cell.append('"');
                    i++;
                } else if (c == '"') {
                    quoted = false;
                } else {
                    cell.append(c);
                }
            } else if (c == '"') {
                quoted = true;
                any = true;
            } else if (c == ',') {
                line.add(cell.toString());
                cell.setLength(0);
                any = true;
            } else if (c == '\n' || c == '\r') {
                if (c == '\r' && i + 1 < csv.length() && csv.charAt(i + 1) == '\n') i++;
                if (any || !cell.isEmpty()) {
                    line.add(cell.toString());
                    lines.add(line);
                }
                line = new ArrayList<>();
                cell.setLength(0);
                any = false;
            } else {
                cell.append(c);
                any = true;
            }
        }
        if (quoted) throw new io.joshuasalcedo.valueobject.core.ValueObjectException("A quoted CSV cell is not closed");
        if (any || !cell.isEmpty()) {
            line.add(cell.toString());
            lines.add(line);
        }
        return lines;
    }

    private static void row(List<String> cells, StringBuilder out) {
        out.append(cells.stream().map(Csv::quote).collect(Collectors.joining(","))).append(EOL);
    }

    private static String quote(@Nullable String s) {
        if (s == null) return "";
        if (s.contains(",") || s.contains("\"") || s.contains("\n") || s.contains("\r")) {
            return '"' + s.replace("\"", "\"\"") + '"';
        }
        return s;
    }

    private static @Nullable Object part(Record r, RecordComponent p) {
        try {
            return p.getAccessor().invoke(r);
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }
}
