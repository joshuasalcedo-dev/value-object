package io.joshuasalcedo.valueobject.table;

import org.jspecify.annotations.Nullable;
import io.joshuasalcedo.valueobject.core.ValueObject;
import io.joshuasalcedo.valueobject.core.ValueObjectException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * A table, a value object like any other: equal by its cells. Usually found in text by {@link TableDetector}
 * ({@code ValueObject.tables(text)}, or {@code Table.parse(text)} for text that holds one); its columns (named by the header row when it has one, and typed by
 * the value objects most of their cells are) and its rows of cell text.
 *
 * <pre>{@code
 * for (Table t : ValueObject.tables(ocrText)) {
 *     t.columns();                          // [Item, Qty (numeric), Unit Price (MONEY), Email (EMAIL)]
 *     t.records();                          // [{Item=Bolt M8, Qty=10, Unit Price=1.50 USD, ...}, ...]
 *     t.value(0, "Unit Price");             // Optional[Money 1.50 USD]
 * }
 * }</pre>
 *
 * @param page      the page it is on (1 for plain text)
 * @param firstLine the line (0-based, within the page) its first row or header starts on
 * @param lastLine  the line its last row ends on
 * @param hasHeader whether its first line(s) named the columns (else they are "Column 1", "Column 2", ...)
 * @param columns   its columns, left to right
 * @param rows      its body rows, top to bottom; each has one cell per column, "" when empty
 * @param text      the lines it was read from, as they were (header included): what to read again, by hand or with
 *                  another tool, when its columns came out wrong; "" when it was not read from text
 * @author JoshuaSalcedo
 */
public record Table(int page, int firstLine, int lastLine, boolean hasHeader, List<Column> columns, List<List<String>> rows,
                    String text) implements ValueObject {

    /**
     * A column.
     *
     * @param index   its position, from 0
     * @param name    the header text, or "Column N"
     * @param type    the value object most of its cells are, if any
     * @param numeric whether most of its cells are numbers (amounts, quantities)
     */
    public record Column(int index, String name, Optional<ValueObject.Type> type, boolean numeric) {

        @Override
        public String toString() {
            return name + type.map(t -> " (" + t + ")").orElse(numeric ? " (numeric)" : "");
        }
    }

    /**
     * Makes a table; the columns and rows are copied.
     *
     * @throws ValueObjectException if it has no columns, or a row has not one cell per column
     */
    public Table {
        text = text == null ? "" : text;
        if (columns == null || columns.isEmpty()) throw new ValueObjectException("A table needs at least one column");
        if (rows == null) throw new ValueObjectException("A table's rows are required");
        columns = List.copyOf(columns);
        rows = rows.stream().map(List::copyOf).toList();
        for (int i = 0; i < rows.size(); i++) {
            if (rows.get(i).size() != columns.size())
                throw new ValueObjectException("Table row " + i + " has " + rows.get(i).size() + " cells for "
                        + columns.size() + " columns");
        }
    }

    /**
     * Makes a table that was not read from text.
     *
     * @param page      the page it is on
     * @param firstLine the line its first row starts on
     * @param lastLine  the line its last row ends on
     * @param hasHeader whether its first line(s) named the columns
     * @param columns   its columns, left to right
     * @param rows      its body rows, one cell per column
     * @throws ValueObjectException if it has no columns, or a row has not one cell per column
     */
    public Table(int page, int firstLine, int lastLine, boolean hasHeader, List<Column> columns, List<List<String>> rows) {
        this(page, firstLine, lastLine, hasHeader, columns, rows, "");
    }

    /**
     * {@return this table, with the text it was read from}
     *
     * @param text the lines it was read from
     */
    public Table withText(String text) {
        return new Table(page, firstLine, lastLine, hasHeader, columns, rows, text);
    }

    /**
     * Puts a table that goes on after a page break back together: both have a header, and the same column names. When the
     * break cut a row in two (its last row and the next one's first have no column in common), those become one row.
     *
     * @param next the first table of the next page
     * @return both as one table on this table's page, or empty when {@code next} is another table
     */
    public Optional<Table> continuedBy(Table next) {
        if (!hasHeader || !next.hasHeader || width() != next.width()) return Optional.empty();
        for (int c = 0; c < width(); c++) {
            if (!columns.get(c).name().equalsIgnoreCase(next.columns.get(c).name())) return Optional.empty();
        }
        List<List<String>> all = new java.util.ArrayList<>(rows);
        List<List<String>> more = next.rows;
        if (!all.isEmpty() && !more.isEmpty() && more.getFirst().getFirst().isEmpty()) {
            List<String> above = all.getLast();
            List<String> below = more.getFirst();
            List<String> whole = new java.util.ArrayList<>();
            for (int c = 0; c < width(); c++) {
                if (!above.get(c).isEmpty() && !below.get(c).isEmpty()) break;
                whole.add(above.get(c) + below.get(c));
            }
            if (whole.size() == width()) {
                all.set(all.size() - 1, whole);
                more = more.subList(1, more.size());
            }
        }
        all.addAll(more);
        return Optional.of(new Table(page, firstLine, lastLine, true, columns, all, text.isEmpty() ? next.text : text + "\n" + next.text));
    }

    /**
     * {@return its first table}
     *
     * @param text text that holds a table (Tesseract TSV, positioned words, or plain text)
     * @throws ValueObjectException if it holds none
     */
    public static Table parse(String text) {
        List<Table> found = TableDetector.detect(text);
        if (found.isEmpty()) throw new ValueObjectException("No table found in the text");
        return found.getFirst();
    }

    /** {@return how many body rows it has} */
    public int height() {
        return rows.size();
    }

    /** {@return how many columns it has} */
    public int width() {
        return columns.size();
    }

    /**
     * {@return that column, or empty}
     *
     * @param name a column name, any case
     */
    public Optional<Column> column(String name) {
        return columns.stream().filter(c -> c.name().equalsIgnoreCase(name.trim())).findFirst();
    }

    /**
     * {@return the cell's text, "" when empty}
     *
     * @param row    a body row, from 0
     * @param column a column, from 0
     */
    public String cell(int row, int column) {
        return rows.get(row).get(column);
    }

    /**
     * {@return the cell's text, or empty when there is no such column}
     *
     * @param row    a body row, from 0
     * @param column a column name
     */
    public Optional<String> cell(int row, String column) {
        return column(column).map(c -> cell(row, c.index()));
    }

    /**
     * {@return the cell as its column's value object, or empty when the column has no type or the cell is not one}
     *
     * @param row    a body row, from 0
     * @param column a column, from 0
     */
    public Optional<ValueObject> value(int row, int column) {
        return columns.get(column).type().flatMap(t -> t.tryParse(cell(row, column)));
    }

    /**
     * {@return the cell as its column's value object, or empty}
     *
     * @param row    a body row, from 0
     * @param column a column name
     */
    public Optional<ValueObject> value(int row, String column) {
        return column(column).flatMap(c -> value(row, c.index()));
    }

    /** {@return every row as column name to cell text, in column order} */
    public List<Map<String, String>> records() {
        List<Map<String, String>> out = new ArrayList<>(rows.size());
        for (List<String> row : rows) {
            Map<String, String> record = new LinkedHashMap<>();
            for (Column c : columns) record.put(c.name(), row.get(c.index()));
            out.add(record);
        }
        return out;
    }

    /** {@return it as a Markdown table} */
    public String toMarkdown() {
        StringBuilder out = new StringBuilder();
        out.append("| ").append(columns.stream().map(Column::name).map(Table::escape).collect(Collectors.joining(" | "))).append(" |\n");
        out.append("|").append(columns.stream().map(c -> c.numeric() ? " ---: " : " --- ").collect(Collectors.joining("|"))).append("|\n");
        for (List<String> row : rows) {
            out.append("| ").append(row.stream().map(Table::escape).collect(Collectors.joining(" | "))).append(" |\n");
        }
        return out.toString();
    }

    /** {@return it as CSV: the column names, then the rows} */
    public String toCsv() {
        return io.joshuasalcedo.valueobject.format.Csv.of(this);
    }

    /** {@return it as JSON: its columns (name, type, numeric) and rows} */
    public String toJson() {
        return io.joshuasalcedo.valueobject.format.Json.of(this);
    }

    private static String escape(String s) {
        return s.replace("|", "\\|");
    }

    @Override
    public String toString() {
        return String.format(Locale.ROOT, "Table[page %d, lines %d-%d, %d x %d, columns=%s]",
                page, firstLine, lastLine, height(), width(), columns);
    }

    /**
     * {@return it as a {@link Table}, or empty when it is not one; never throws}
     *
     * @param text any text
     */
    public static Optional<Table> tryParse(@Nullable String text) {
        if (text == null) return Optional.empty();
        try {
            return Optional.of(parse(text));
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    /**
     * {@return whether it is a {@link Table}}
     *
     * @param text any text
     */
    public static boolean isValid(@Nullable String text) {
        return tryParse(text).isPresent();
    }

}
