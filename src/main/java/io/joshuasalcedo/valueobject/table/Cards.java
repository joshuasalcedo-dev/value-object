package io.joshuasalcedo.valueobject.table;

import io.joshuasalcedo.valueobject.core.ValueObject;
import io.joshuasalcedo.valueobject.table.TableDetector.Cell;
import io.joshuasalcedo.valueobject.table.TableDetector.Line;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * Finds a list of cards, as a web page prints one: every record repeats the labels, with its values under them and its
 * own lines around them. Each card becomes a row, and the labels become columns.
 *
 * <pre>
 * APR 19, 2024      AMOUNT     FEE      NET
 *                   $15.00   $3.00   $12.00
 * 4:09 am
 * Tip from Alice
 *
 * APR 19, 2024      AMOUNT     FEE      NET
 * ...
 * </pre>
 *
 * <p>A page can start inside a card. Its lines above the first labels become a row with the rest empty, which
 * {@link Table#continuedBy} puts back together with the page before. A value that is not there stays empty.
 */
final class Cards {

    /** Fewer cards than this are no list. */
    private static final int MIN_CARDS = 3;

    /** The table, and the lines it takes up ({@code from} inclusive, {@code to} exclusive). */
    record Found(Table table, int from, int to) {}

    private final List<Line> lines;
    private final List<String> labels;
    private final double unit;

    /** One line of a card that is not under the labels: its left edge from the first label, and its text. */
    private record Free(int line, double offset, String text) {}

    /** A card: the line of its labels, what stands beside them, its values, and its other lines. */
    private record Card(int line, @Nullable String key, String @Nullable [] values, int valuesLine, List<Free> free) {}

    private Cards(List<Line> lines, List<String> labels, double unit) {
        this.lines = lines;
        this.labels = labels;
        this.unit = unit;
    }

    /** {@return the list of cards among these lines, if there is one} */
    static Optional<Found> find(int page, List<Line> lines, double unit) {
        List<String> labels = labels(lines);
        return labels.isEmpty() ? Optional.empty() : new Cards(lines, labels, unit).read(page);
    }

    // ── The labels ────────────────────────────────────────────────────────

    /** The words that end the most lines, in the same order: the longest such run of two or more. */
    private static List<String> labels(List<Line> lines) {
        Map<List<String>, Integer> runs = new HashMap<>();
        for (Line line : lines) {
            List<Cell> cells = line.cells();
            int from = cells.size();
            while (from > 0 && isLabel(cells.get(from - 1).text())) from--;
            for (int i = from; i <= cells.size() - 2; i++) {
                runs.merge(cells.subList(i, cells.size()).stream().map(Cell::text).toList(), 1, Integer::sum);
            }
        }
        int most = runs.values().stream().mapToInt(Integer::intValue).max().orElse(0);
        if (most < MIN_CARDS) return List.of();
        return runs.entrySet().stream().filter(e -> e.getValue() >= MIN_CARDS && e.getValue() * 5 >= most * 3)
                .max(Map.Entry.<List<String>, Integer>comparingByKey((a, b) -> a.size() - b.size()).thenComparing(Map.Entry.comparingByValue()))
                .map(Map.Entry::getKey).orElse(List.of());
    }

    private static boolean isLabel(String text) {
        return text.length() >= 2 && text.length() <= 30 && text.chars().noneMatch(Character::isDigit)
                && Character.isLetter(text.charAt(0)) && TableDetector.identify(text).isEmpty();
    }

    /** The cells of the labels, when this line has them; OCR may have misread some, but not most. */
    private @Nullable List<Cell> labelCells(Line line) {
        int n = labels.size();
        if (line.cells().size() < n) return null;
        List<Cell> last = line.cells().subList(line.cells().size() - n, line.cells().size());
        int same = 0;
        for (int i = 0; i < n; i++) {
            if (last.get(i).text().equals(labels.get(i))) same++;
            else if (last.get(i).text().chars().anyMatch(Character::isDigit)) return null;
        }
        // one of two is enough when the other looks like it; of three or more, half need not be read right
        return same == n || (same >= 1 && alike(last)) ? last : null;
    }

    private boolean alike(List<Cell> cells) {
        for (int i = 0; i < cells.size(); i++) {
            String a = cells.get(i).text();
            String b = labels.get(i);
            int common = 0;
            for (int k = 0; k < Math.min(a.length(), b.length()); k++) if (a.charAt(k) == b.charAt(k)) common++;
            if (Math.abs(a.length() - b.length()) > 1 || common * 3 < b.length()) return false;
        }
        return true;
    }

    // ── The cards ─────────────────────────────────────────────────────────

    private Optional<Found> read(int page) {
        List<Integer> starts = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) if (labelCells(lines.get(i)) != null) starts.add(i);
        if (starts.size() < MIN_CARDS) return Optional.empty();

        List<Card> cards = new ArrayList<>();
        int withValues = 0;
        for (int s = 0; s < starts.size(); s++) {
            int end = s + 1 < starts.size() ? starts.get(s + 1) : lines.size();
            Card card = card(starts.get(s), end);
            if (card == null) return Optional.empty();       // more rows under one set of labels: ordinary tables
            if (card.values() != null) withValues++;
            cards.add(card);
        }
        if (withValues < 2 || withValues * 2 < cards.size()) return Optional.empty();

        // the lines every card has beside its values: as many as most cards have, each with its type
        List<Card> whole = cards.subList(0, cards.size() - 1);
        int free = whole.stream().collect(Collectors.groupingBy(c -> c.free().size(), Collectors.counting())).entrySet().stream()
                .max(Map.Entry.<Integer, Long>comparingByValue().thenComparing(Map.Entry.comparingByKey())).map(Map.Entry::getKey).orElse(0);
        List<Card> usual = whole.stream().filter(c -> c.free().size() == free).toList();
        List<Optional<ValueObject.Type>> types = new ArrayList<>();
        double[] offsets = new double[free];
        for (int f = 0; f < free; f++) {
            int slot = f;
            types.add(TableDetector.type(usual.stream().map(c -> c.free().get(slot).text()).toList()));
            double[] all = usual.stream().mapToDouble(c -> c.free().get(slot).offset()).sorted().toArray();
            offsets[f] = all[all.length / 2];
        }

        List<String[]> rows = new ArrayList<>();
        int from = starts.getFirst();
        int to = starts.getLast() + 1;
        Head head = head(starts.getFirst(), types, offsets);
        if (head != null) {
            rows.add(head.row());
            from = head.from();
        }
        for (Card card : cards) {
            String[] row = row(card.key(), card.values(), free);
            List<Free> mine = card.free();
            if (card == cards.getLast()) {                   // what follows the last card is not all its own
                mine = mine.stream().filter(f -> Arrays.stream(offsets).anyMatch(o -> near(o, f.offset())))
                        .filter(f -> !f.text().contains("://"))   // the page's address
                        .limit(free).toList();
                to = Math.max(to, card.valuesLine() + 1);
                for (Free f : mine) to = Math.max(to, f.line() + 1);
            }
            place(mine, types, row);
            rows.add(row);
        }
        return Optional.of(new Found(table(page, rows, types, from, to), from, to));
    }

    /** The card from its labels to the next ones; null when there is more than one row of values under the labels. */
    private @Nullable Card card(int start, int end) {
        List<Cell> at = labelCells(lines.get(start));
        List<Cell> beside = lines.get(start).cells().subList(0, lines.get(start).cells().size() - labels.size());
        // a speck beside the key is a cell of its own: the key is the longest
        String key = beside.stream().map(Cell::text).max(java.util.Comparator.comparingInt(String::length)).orElse(null);
        String[] values = null;
        int valuesLine = -1;
        List<Free> free = new ArrayList<>();
        for (int i = start + 1; i < end; i++) {
            List<Cell> cells = lines.get(i).cells();
            String[] under = under(cells, at);
            if (under != null) {
                if (values != null) return null;
                values = under;
                valuesLine = i;
                cells = cells.stream().filter(c -> zone(c, at) < 0).toList();
            }
            Free f = free(i, cells, at.getFirst().x());
            if (f != null) free.add(f);
        }
        return new Card(start, key, values, valuesLine, free);
    }

    /** The cells under the labels, when the line has a value (a number in it) under at least half of them, and two. */
    private String @Nullable [] under(List<Cell> cells, List<Cell> at) {
        String[] out = new String[at.size()];
        Arrays.fill(out, "");
        int filled = 0;
        for (Cell c : cells) {
            int z = zone(c, at);
            if (z < 0 || !out[z].isEmpty()) continue;
            if (c.text().chars().noneMatch(Character::isDigit)) continue;
            out[z] = c.text();
            filled++;
        }
        return filled >= 2 && filled * 2 >= at.size() ? out : null;
    }

    /** Which label a cell is under: the nearest, when the cell does not start left of all of them; else -1. */
    private int zone(Cell c, List<Cell> at) {
        Cell first = at.getFirst();
        double step = at.get(1).x() - first.right();
        if (c.x() < first.x() - Math.max(4 * unit, step / 2)) return -1;
        double middle = (c.x() + c.right()) / 2;
        int best = 0;
        for (int i = 1; i < at.size(); i++) {
            if (Math.abs(middle - middle(at.get(i))) < Math.abs(middle - middle(at.get(best)))) best = i;
        }
        return best;
    }

    private static double middle(Cell c) {
        return (c.x() + c.right()) / 2;
    }

    /** A line's text, without the marks OCR makes of icons at its end. */
    private static @Nullable Free free(int line, List<Cell> cells, double labelsAt) {
        if (cells.isEmpty()) return null;
        String text = cells.getFirst().text() + cells.stream().skip(1).map(Cell::text)
                .filter(t -> t.replaceAll("[^\\p{L}\\p{N}]", "").length() > 2).map(t -> " " + t).collect(Collectors.joining());
        return new Free(line, cells.getFirst().x() - labelsAt, text);
    }

    private boolean near(double a, double b) {
        return Math.abs(a - b) <= 5 * unit;
    }

    // ── A page that starts inside a card ──────────────────────────────────

    private record Head(String[] row, int from) {}

    /**
     * The end of a card above the first labels: the lines where a card has its own, read upwards. Only when it is sure:
     * a line of a known type (a time) is among them, or the values are.
     */
    private @Nullable Head head(int first, List<Optional<ValueObject.Type>> types, double[] offsets) {
        List<Cell> at = labelCells(lines.get(first));
        String[] row = row(null, null, types.size());
        int slot = types.size() - 1;
        int from = first;
        boolean sure = false;
        for (int i = first - 1; i >= 0 && i >= first - types.size() - 1; i--) {
            List<Cell> cells = lines.get(i).cells();
            boolean any = false;
            String[] values = under(cells, at);
            if (values != null) {
                System.arraycopy(values, 0, row, 1, values.length);
                cells = cells.stream().filter(c -> zone(c, at) < 0).toList();
                any = true;
                sure = true;
            }
            double labelsAt = at.getFirst().x();
            int s = slot;
            // the page's own header can share the line, further left
            List<Cell> aligned = s < 0 ? List.of() : cells.stream().dropWhile(c -> !near(c.x() - labelsAt, offsets[s])).toList();
            Free f = free(i, aligned, labelsAt);
            if (f != null && (types.get(s).isEmpty() || types.get(s).equals(TableDetector.identify(f.text())))) {
                row[1 + labels.size() + s] = f.text();
                sure |= types.get(s).isPresent();
                slot--;
                any = true;
            }
            if (!any) break;
            from = i;
            if (values != null) break;
        }
        return sure ? new Head(row, from) : null;
    }

    // ── The table ─────────────────────────────────────────────────────────

    private String[] row(@Nullable String key, String @Nullable [] values, int free) {
        String[] row = new String[1 + labels.size() + free];
        Arrays.fill(row, "");
        if (key != null) row[0] = key;
        if (values != null) System.arraycopy(values, 0, row, 1, values.length);
        return row;
    }

    /** Puts a card's lines in their columns: in order, a line of a known type under that type; none is left out. */
    private void place(List<Free> free, List<Optional<ValueObject.Type>> types, String[] row) {
        int base = 1 + labels.size();
        if (types.isEmpty()) return;
        boolean usual = free.size() == types.size();
        for (int i = 0; i < free.size(); i++) {
            String text = free.get(i).text();
            int slot = usual ? i : -1;
            if (slot < 0) {
                Optional<ValueObject.Type> type = TableDetector.identify(text);
                for (int s = 0; s < types.size() && slot < 0; s++) {
                    if (types.get(s).isPresent() && types.get(s).equals(type) && row[base + s].isEmpty()) slot = s;
                }
                for (int s = 0; s < types.size() && slot < 0; s++) if (types.get(s).isEmpty() && row[base + s].isEmpty()) slot = s;
                if (slot < 0) slot = lastUntyped(types);
            }
            row[base + slot] = row[base + slot].isEmpty() ? text : row[base + slot] + " " + text;
        }
    }

    private static int lastUntyped(List<Optional<ValueObject.Type>> types) {
        for (int s = types.size() - 1; s >= 0; s--) if (types.get(s).isEmpty()) return s;
        return types.size() - 1;
    }

    private Table table(int page, List<String[]> rows, List<Optional<ValueObject.Type>> types, int from, int to) {
        int width = rows.getFirst().length;
        boolean keyed = rows.stream().anyMatch(r -> !r[0].isEmpty());
        List<Table.Column> columns = new ArrayList<>();
        Map<String, Integer> seen = new HashMap<>();
        for (int c = keyed ? 0 : 1; c < width; c++) {
            int col = c;
            List<String> cells = rows.stream().map(r -> r[col]).filter(s -> !s.isEmpty()).toList();
            Optional<ValueObject.Type> type = TableDetector.type(cells);
            boolean label = c >= 1 && c <= labels.size();
            String name = label ? labels.get(c - 1) : name(c == 0 ? type : types.get(c - 1 - labels.size()));
            int count = seen.merge(name.toLowerCase(), 1, Integer::sum);
            columns.add(new Table.Column(columns.size(), count > 1 ? name + " " + count : name, type, TableDetector.isNumeric(cells)));
        }
        List<List<String>> body = rows.stream().map(r -> List.of(r).subList(keyed ? 0 : 1, width)).map(List::copyOf).toList();
        return new Table(page, lines.get(from).number(), lines.get(to - 1).number(), true, columns, body);
    }

    /** What an unlabelled column is called: what it holds, or "Description". */
    private static String name(Optional<ValueObject.Type> type) {
        return type.map(t -> {
            if (t == ValueObject.Type.CALENDAR_DATE) return "Date";
            String n = t.name().replace('_', ' ').toLowerCase();
            return Character.toUpperCase(n.charAt(0)) + n.substring(1);
        }).orElse("Description");
    }
}
