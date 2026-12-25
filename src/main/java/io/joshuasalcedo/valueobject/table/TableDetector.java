package io.joshuasalcedo.valueobject.table;

import io.joshuasalcedo.valueobject.core.ValueObject;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Finds the tables in a long string. The string can be
 * <ul>
 *   <li><b>Tesseract TSV</b> ({@code tesseract page.png out tsv}, or {@code -c tessedit_create_tsv=1}): words with
 *       their boxes, page by page;</li>
 *   <li><b>positioned words</b>, one a line, {@code "x y width height<TAB>text"} (optionally after a {@code #v3}
 *       line);</li>
 *   <li><b>plain text</b>: columns set apart by two or more spaces, by tabs, or by {@code |} (Markdown or ASCII
 *       tables; their {@code ---} rule lines are skipped).</li>
 * </ul>
 *
 * <p>How a table is found:
 * <ol>
 *   <li>Words on the same line are grouped; a gap wider than about two characters (two spaces in plain text)
 *       starts a new cell.</li>
 *   <li>A run of lines with two or more cells is a candidate table. A single-cell line inside it is a wrapped cell
 *       of the row above; a blank line (or a wide vertical gap) ends it.</li>
 *   <li>Columns are where the cells line up: the cell ranges of the most common row shape, merged where they
 *       overlap, with other rows' cells joining the column they overlap most.</li>
 *   <li>A row whose first column is empty and that fills less than half the columns continues the row above.</li>
 *   <li>Each column is typed by the {@link ValueObject} most of its cells are ({@code EMAIL}, {@code MONEY}, ...),
 *       or marked numeric. Two neighbouring columns whose cells only make a value object together
 *       ({@code "149.99"} and {@code "USD"}) are one column.</li>
 *   <li>The first row is the header when none of its cells is a number or a value object; a second such row whose
 *       cells sit over the typed columns is the rest of the header ({@code "Unit"} over {@code "Price"}).</li>
 * </ol>
 * A page that repeats the same labels with one row of values under them each time is a list of cards: one table, a card
 * a row.
 *
 * <p>A candidate needs at least two columns and two rows that use them, so prose with a double space is not a table.
 *
 * @author JoshuaSalcedo
 */
public final class TableDetector {

    /**
     * A word and its box, as OCR gives it.
     *
     * @param text   the word
     * @param x      its left edge
     * @param y      its bottom edge (the baseline)
     * @param width  its width
     * @param height its height
     */
    public record Word(String text, double x, double y, double width, double height) {
        /** Makes a word; its text is required. */
        public Word {
            Objects.requireNonNull(text, "text");
        }
    }

    /** At least this share of a column's cells must agree for it to get a type. */
    private static final double MAJORITY = 0.6;

    private static final Pattern NUMBER = Pattern.compile(
            "^[(+-]?\\s*[$€£¥₱₹]?\\s*\\d[\\d,' ]*(?:[.]\\d+)?\\s*\\)?\\s*%?$");
    /** An amount as printed: with a currency symbol, or with cents. A bare count is not one. */
    private static final Pattern PRINTED_AMOUNT = Pattern.compile(
            "[(+-]?[$€£¥₱₹]-?\\d[\\d,]*(?:\\.\\d+)?\\)?|[(+-]?\\d[\\d,]*\\.\\d{2}\\)?");
    /** What the cells of the text being read are: a cell is asked about many times on the way to a table. */
    private static final ScopedValue<Map<String, Optional<ValueObject.Type>>> SEEN = ScopedValue.newInstance();
    private static final Pattern RULE_LINE = Pattern.compile("^[\\s\\-=_+|:~*]{3,}$");
    private static final Pattern PLAIN_CELL = Pattern.compile("\\S+(?: \\S+)*");
    private static final Pattern TSV_HEADER = Pattern.compile("^level\\tpage_num\\tblock_num", Pattern.MULTILINE);
    private static final Pattern POSITIONED = Pattern.compile("^(-?[\\d.]+) (-?[\\d.]+) ([\\d.]+) ([\\d.]+)\\t(.*)$");

    private TableDetector() {}

    // ── Entry points ──────────────────────────────────────────────────────

    /**
     * {@return the tables in it, in reading order; empty when there are none}
     *
     * @param text Tesseract TSV, positioned words, or plain text
     */
    public static List<Table> detect(@Nullable String text) {
        return SEEN.isBound() ? detectIn(text) : ScopedValue.where(SEEN, new HashMap<>()).call(() -> detectIn(text));
    }

    private static List<Table> detectIn(@Nullable String text) {
        if (text == null || text.isBlank()) return List.of();
        if (TSV_HEADER.matcher(text).find()) return fromTsv(text);
        List<Word> positioned = positioned(text);
        if (positioned != null) return detect(1, positioned);
        String[] raw = text.split("\\R", -1);
        return tables(1, plainLines(text), false).stream()
                .map(t -> t.withText(String.join("\n", java.util.Arrays.asList(raw)
                        .subList(t.firstLine(), Math.min(raw.length, t.lastLine() + 1)))))
                .toList();
    }

    /**
     * {@return the tables among them}
     *
     * @param page  the page number to report
     * @param words the page's words with their boxes, in any order
     */
    public static List<Table> detect(int page, List<Word> words) {
        return SEEN.isBound() ? detectIn(page, words) : ScopedValue.where(SEEN, new HashMap<>()).call(() -> detectIn(page, words));
    }

    /** As {@link ValueObject#identify}, asked once per text while a page is read. */
    static Optional<ValueObject.Type> identify(String text) {
        return SEEN.isBound() ? SEEN.get().computeIfAbsent(text, ValueObject::identify) : ValueObject.identify(text);
    }

    private static List<Table> detectIn(int page, List<Word> words) {
        List<Line> lines = wordLines(words);
        return tables(page, lines, true).stream().map(t -> t.withText(lines.stream()
                        .filter(l -> l.number() >= t.firstLine() && l.number() <= t.lastLine() && !l.cells().isEmpty())
                        .map(l -> String.join("  ", l.cells().stream().map(Cell::text).toList()))
                        .collect(java.util.stream.Collectors.joining("\n"))))
                .toList();
    }

    // ── Reading the input ─────────────────────────────────────────────────

    /** A cell: its text, its horizontal extent, and its words where they are known. */
    record Cell(String text, double x, double right, List<Word> words) {

        /** A cell taken as a whole. */
        Cell(String text, double x, double right) {
            this(text, x, right, List.of());
        }

        double overlap(double left, double r) {
            return Math.min(right, r) - Math.max(x, left);
        }
    }

    /** A line of cells; {@code gapBefore} when a blank line (or a wide gap) comes before it. */
    record Line(int number, List<Cell> cells, boolean gapBefore, boolean rule, double y) {

        /** A line of plain text: its y is its number. */
        Line(int number, List<Cell> cells, boolean gapBefore, boolean rule) {
            this(number, cells, gapBefore, rule, number);
        }
    }

    private static List<Table> fromTsv(String tsv) {
        List<Table> out = new ArrayList<>();
        Map<Integer, List<Word>> pages = tsvWords(tsv);
        pages.forEach((page, words) -> out.addAll(detect(page, words)));
        return out;
    }

    /**
     * The words of Tesseract TSV (by page) or of positioned words (page 1), or null when the text is neither.
     */
    static @Nullable Map<Integer, List<Word>> words(String text) {
        if (TSV_HEADER.matcher(text).find()) return tsvWords(text);
        List<Word> positioned = positioned(text);
        if (positioned == null) return null;
        Map<Integer, List<Word>> one = new TreeMap<>();
        one.put(1, positioned);
        return one;
    }

    private static Map<Integer, List<Word>> tsvWords(String tsv) {
        Map<Integer, List<Word>> pages = new TreeMap<>();
        for (String line : tsv.split("\\R")) {
            String[] f = line.split("\t", -1);
            if (f.length < 12 || !f[0].equals("5")) continue;
            String text = f[11].strip();
            if (text.isEmpty()) continue;
            try {
                int page = Integer.parseInt(f[1]);
                double left = Double.parseDouble(f[6]);
                double top = Double.parseDouble(f[7]);
                double width = Double.parseDouble(f[8]);
                double height = Double.parseDouble(f[9]);
                pages.computeIfAbsent(page, p -> new ArrayList<>()).add(new Word(text, left, top + height, width, height));
            } catch (NumberFormatException skip) {
                // a damaged line: the rest of the page still reads
            }
        }
        return pages;
    }

    /** The words of {@code "x y w h<TAB>text"} lines, or null when the text is not in that form. */
    private static @Nullable List<Word> positioned(String text) {
        List<Word> words = new ArrayList<>();
        int other = 0;
        for (String line : text.split("\\R")) {
            if (line.isBlank() || line.startsWith("#")) continue;
            Matcher m = POSITIONED.matcher(line);
            if (!m.matches()) {
                if (++other > 2) return null;
                continue;
            }
            try {
                words.add(new Word(m.group(5), Double.parseDouble(m.group(1)), Double.parseDouble(m.group(2)),
                        Double.parseDouble(m.group(3)), Double.parseDouble(m.group(4))));
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return words.size() >= 4 && words.size() > other * 10 ? words : null;
    }

    private static List<Line> plainLines(String text) {
        String[] raw = text.split("\\R", -1);
        List<Line> lines = new ArrayList<>(raw.length);
        boolean blank = false;
        for (int i = 0; i < raw.length; i++) {
            String s = raw[i];
            if (s.isBlank()) {
                blank = true;
                continue;
            }
            if (RULE_LINE.matcher(s).matches()) {
                lines.add(new Line(i, List.of(), blank, true));
                blank = false;
                continue;
            }
            List<Cell> cells = new ArrayList<>();
            if (s.indexOf('|') >= 0 && s.chars().filter(c -> c == '|').count() >= 2) {
                hardCells(s.strip().replaceAll("^\\|", "").replaceAll("\\|$", "").split("(?<!\\\\)\\|", -1), cells);
            } else if (s.indexOf('\t') >= 0) {
                hardCells(s.split("\t", -1), cells);
            } else {
                Matcher m = PLAIN_CELL.matcher(s);
                while (m.find()) plainCells(m.group(), m.start(), cells);
            }
            lines.add(new Line(i, cells, blank, false));
            blank = false;
        }
        return lines;
    }

    /** A run of words one space apart: one cell, but for amounts beside each other, which are a cell each. */
    private static void plainCells(String run, int x, List<Cell> cells) {
        if (run.indexOf(' ') < 0) {
            cells.add(new Cell(run, x, x + run.length()));
            return;
        }
        List<Word> cell = new ArrayList<>();
        for (int at = 0; at < run.length(); ) {
            int end = run.indexOf(' ', at);
            if (end < 0) end = run.length();
            Word w = new Word(run.substring(at, end), x + at, 0, end - at, 1);
            if (!cell.isEmpty() && isPrintedAmount(cell.getLast().text()) && isPrintedAmount(w.text())) {
                cells.add(cellOf(cell));
                cell = new ArrayList<>();
            }
            cell.add(w);
            at = end + 1;
        }
        cells.add(cellOf(cell));
    }

    /** Cells split by a delimiter: placed by position, so the n-th cells of all rows line up. */
    private static void hardCells(String[] parts, List<Cell> cells) {
        for (int i = 0; i < parts.length; i++) {
            String t = parts[i].strip().replace("\\|", "|");
            if (!t.isEmpty()) cells.add(new Cell(t, i * 1_000_000.0, i * 1_000_000.0 + 1));
        }
    }

    /** Words grouped into lines (baselines within a third of their height), then into cells at wide gaps. */
    private static List<Line> wordLines(List<Word> words) {
        List<Word> sorted = words.stream().filter(w -> !w.text().isBlank())
                .sorted(Comparator.comparingDouble(Word::y).thenComparingDouble(Word::x)).toList();
        List<List<Word>> grouped = new ArrayList<>();
        List<Word> current = new ArrayList<>();
        double y = Double.NaN;
        for (Word w : sorted) {
            if (!current.isEmpty() && Math.abs(w.y() - y) > Math.max(2, w.height() / 3)) {
                grouped.add(current);
                current = new ArrayList<>();
            }
            if (current.isEmpty()) y = w.y();
            current.add(w);
        }
        if (!current.isEmpty()) grouped.add(current);

        List<Line> lines = new ArrayList<>();
        double previousY = Double.NaN;
        for (int i = 0; i < grouped.size(); i++) {
            List<Word> line = grouped.get(i).stream().sorted(Comparator.comparingDouble(Word::x)).toList();
            double lineY = line.getFirst().y();
            double height = line.stream().mapToDouble(Word::height).max().orElse(10);
            boolean gap = !Double.isNaN(previousY) && lineY - previousY > 2.6 * height;
            previousY = lineY;
            String joined = line.stream().map(Word::text).collect(Collectors.joining(" "));
            if (RULE_LINE.matcher(joined).matches()) {
                lines.add(new Line(i, List.of(), gap, true, lineY));
                continue;
            }
            List<Cell> cells = new ArrayList<>();
            List<Word> cell = new ArrayList<>();
            for (Word w : line) {
                if (!cell.isEmpty()) {
                    Word last = cell.getLast();
                    double charWidth = Math.max(1, last.width() / Math.max(1, last.text().length()));
                    if (w.x() - (last.x() + last.width()) > 2.2 * charWidth
                            || (isPrintedAmount(last.text()) && isPrintedAmount(w.text()))) {
                        cells.add(cellOf(cell));
                        cell = new ArrayList<>();
                    }
                }
                cell.add(w);
            }
            if (!cell.isEmpty()) cells.add(cellOf(cell));
            cells.removeIf(TableDetector::isScanNoise);
            lines.add(new Line(i, cells, gap, false, lineY));
        }
        return lines;
    }

    /** A cell OCR made of a scanned border or speck: no letters or digits, or one lone letter or mark. */
    private static boolean isScanNoise(Cell c) {
        int letters = 0;
        for (int i = 0; i < c.text().length(); i++) {
            if (Character.isDigit(c.text().charAt(i))) return false;
            if (Character.isLetterOrDigit(c.text().charAt(i)) && ++letters > 1) return false;
        }
        return true;
    }

    private static Cell cellOf(List<Word> words) {
        Word last = words.getLast();
        if (words.size() == 1) return new Cell(last.text(), last.x(), last.x() + last.width());
        return new Cell(words.stream().map(Word::text).collect(Collectors.joining(" ")), words.getFirst().x(),
                last.x() + last.width(), List.copyOf(words));
    }

    // ── Finding tables ────────────────────────────────────────────────────

    /** A list of cards is one table; what is above and below it is read on its own. */
    private static List<Table> tables(int page, List<Line> lines, boolean positioned) {
        Optional<Cards.Found> cards = Cards.find(page, lines, unit(lines, positioned));
        if (cards.isEmpty()) return plainTables(page, lines, positioned);
        // the page's own header (a time and a title) can look like two rows: without an amount it is no table here
        List<Table> out = new ArrayList<>(plainTables(page, lines.subList(0, cards.get().from()), positioned).stream()
                .filter(t -> t.hasHeader() || t.height() > 2 || t.rows().stream().flatMap(List::stream).anyMatch(TableDetector::isAmount))
                .toList());
        out.add(cards.get().table());
        out.addAll(tables(page, lines.subList(cards.get().to(), lines.size()), positioned));
        return out;
    }

    /** One character's width in the lines' units: 1 in plain text; pixels or points for word boxes. */
    private static double unit(List<Line> lines, boolean positioned) {
        if (!positioned) return 1;
        double[] widths = lines.stream().flatMap(l -> l.cells().stream())
                .filter(c -> c.text().length() >= 2).mapToDouble(c -> (c.right() - c.x()) / c.text().length()).sorted().toArray();
        return widths.length > 0 ? Math.max(1, widths[widths.length / 2]) : 1;
    }

    private static List<Table> plainTables(int page, List<Line> lines, boolean positioned) {
        // 1. candidate blocks: runs of lines with two or more cells (a one-cell line inside may be a wrapped cell)
        List<List<Line>> blocks = new ArrayList<>();
        List<Line> block = new ArrayList<>();
        for (Line line : lines) {
            if (line.rule()) continue;                       // borders and --- separators never end a table
            if (line.gapBefore() && !block.isEmpty()) close(block, blocks);
            if (line.cells().size() >= 2) {
                block.add(line);
            } else if (!block.isEmpty() && line.cells().size() == 1 && block.getLast().cells().size() >= 2
                    && line.cells().getFirst().text().length() <= 60) {
                block.add(line);                             // maybe a wrapped cell; kept only if a row follows
            } else {
                close(block, blocks);
                if (line.cells().size() == 1) block.add(line); // a one-cell line can still open a block
            }
        }
        close(block, blocks);

        double unit = unit(lines, positioned);
        blocks.replaceAll(b -> narrowGutters(b, unit, false));
        // 2. rows are often apart (tall bordered rows on a page, blank lines in OCR text): blocks whose columns line
        //    up are one table, unless the next one has a header of its own; so is a block of wrapped one-cell lines
        //    between two such blocks
        List<List<Line>> merged = new ArrayList<>();
        for (int i = 0; i < blocks.size(); i++) {
            List<Line> b = blocks.get(i);
            boolean oneCells = b.stream().allMatch(l -> l.cells().size() < 2);
            if (!merged.isEmpty() && !oneCells && aligned(merged.getLast(), b, unit) && !startsATable(merged.getLast(), b)) {
                merged.getLast().addAll(b);
            } else if (!merged.isEmpty() && oneCells && i + 1 < blocks.size() && aligned(merged.getLast(), blocks.get(i + 1), unit)) {
                merged.getLast().addAll(b);
            } else {
                merged.add(new ArrayList<>(b));
            }
        }
        blocks = merged;

        // 3. a table needs two rows that use its columns; one-cell lines at its edges are not its rows
        List<Table> out = new ArrayList<>();
        for (List<Line> b : blocks) {
            while (!b.isEmpty() && b.getLast().cells().size() < 2) b.removeLast();
            while (!b.isEmpty() && b.getFirst().cells().size() < 2) b.removeFirst();
            if (b.stream().filter(l -> l.cells().size() >= 2).count() < 2) continue;
            // rows that stood apart are together now, so their gutters show
            List<Line> split = narrowGutters(b, unit, false);
            Table t = build(page, List.copyOf(narrowGutters(split.subList(headingLine(split), split.size()), unit, true)));
            if (t != null) out.add(t);
        }
        return out;
    }

    /**
     * The line the table starts on when a summary of labels and values stands right above it ({@code "Total  12.00"}): the
     * first row of three or more headings that is wider than every line above it and has a row of data as wide under it.
     */
    private static int headingLine(List<Line> block) {
        int widest = 0;
        for (int i = 0; i + 2 < block.size(); i++) {
            int width = block.get(i).cells().size();
            if (i > 0 && width >= 3 && width > widest && isHeaderRow(texts(block.get(i)))) {
                int next = i + 1;
                while (next < block.size() - 1 && block.get(next).cells().size() < 2) next++;
                if (block.get(next).cells().size() >= width - 1 && !isHeaderRow(texts(block.get(next)))) return i;
            }
            widest = Math.max(widest, width);
        }
        return 0;
    }

    /**
     * Splits the cells that run over a gutter too narrow to see on one line. The rows with amounts show where the columns
     * are: a word that follows an amount at the same place in most rows starts a column, an amount that lines up with
     * those of other rows is a cell of its own, and a heading over two columns is two headings.
     *
     * @param headed whether the lines above the first row are its headings
     */
    private static List<Line> narrowGutters(List<Line> block, double unit, boolean headed) {
        if (block.stream().filter(TableDetector::hasAmounts).count() < 3) return block;
        List<Line> out = new ArrayList<>(block);

        // words after an amount: "$12.00 Payment", "$2.40 Tip" (not "12.00 USD", which is one value)
        List<Double> after = new ArrayList<>();
        for (Line l : out) {
            for (Cell c : l.cells()) if (followsAmount(c)) after.add(c.words().get(1).x());
        }
        for (Double x : after) {
            if (after.stream().filter(o -> Math.abs(o - x) <= unit).count() >= Math.max(3, after.size() * MAJORITY)) {
                out.replaceAll(l -> split(l, c -> followsAmount(c) && Math.abs(c.words().get(1).x() - x) <= unit ? new int[] {1} : null));
                break;
            }
        }

        // an amount after words: "5:02 PM $120.00" where the other rows' amounts end (or start) at the same place
        List<Cell> amounts = new ArrayList<>();
        for (Line l : out) {
            for (Cell c : l.cells()) {
                if (c.words().isEmpty() && isPrintedAmount(c.text())) amounts.add(c);
                for (Word w : c.words()) if (isPrintedAmount(w.text())) amounts.add(cellOf(List.of(w)));
            }
        }
        out.replaceAll(l -> split(l, c -> {
            if (c.words().size() < 2 || !isPrintedAmount(c.words().getLast().text())) return null;
            return inColumn(c.words().getLast(), amounts, unit) ? new int[] {c.words().size() - 1} : null;
        }));
        // words after an amount that is in a column, wherever the words start: "$12.00   centred text"
        out.replaceAll(l -> split(l, c -> followsAmount(c) && !Character.isDigit(c.text().charAt(0))
                && inColumn(c.words().getFirst(), amounts, unit) ? new int[] {1} : null));

        if (!headed) return out;                             // what is above the rows may not be their headings yet
        // headings: the lines of words above the first row
        List<Line> rows = out.stream().filter(TableDetector::hasAmounts).toList();
        List<Span> spans = spans(rows);
        for (int i = 0; i < out.size() && !hasAmounts(out.get(i)); i++) {
            if (out.get(i).cells().size() >= spans.size()) continue;
            Line loose = split(out.get(i), c -> headings(c, spans, false));   // a heading a little beside its column
            out.set(i, loose.cells().size() == spans.size() ? loose : split(out.get(i), c -> headings(c, spans, true)));
        }
        return out;
    }

    /** Whether an amount lines up with those of other rows: by its left edge, its right edge or its middle. */
    private static boolean inColumn(Word w, List<Cell> amounts, double unit) {
        int left = 0;
        int right = 0;
        int middle = 0;
        for (Cell a : amounts) {
            if (Math.abs(a.x() - w.x()) <= unit) left++;
            if (Math.abs(a.right() - w.x() - w.width()) <= unit) right++;
            if (Math.abs((a.x() + a.right()) / 2 - w.x() - w.width() / 2) <= unit) middle++;
        }
        return Math.max(middle, Math.max(left, right)) >= 3;
    }

    /** Two or more amounts in cells of their own: a row of a table of amounts. */
    private static boolean hasAmounts(Line l) {
        int n = 0;
        for (Cell c : l.cells()) {
            if (isPrintedAmount(c.words().isEmpty() ? c.text() : c.words().getFirst().text())
                    || (!c.words().isEmpty() && isPrintedAmount(c.words().getLast().text()))) n++;
        }
        return n >= 2;
    }

    private static boolean followsAmount(Cell c) {
        return c.words().size() >= 2 && isPrintedAmount(c.words().getFirst().text())
                && identify(c.words().get(0).text() + " " + c.words().get(1).text()).isEmpty();
    }

    /** Where a heading goes from one column to the next; when {@code over}, every word must stand over its column. */
    private static int @Nullable [] headings(Cell c, List<Span> spans, boolean over) {
        if (c.words().size() < 2 || c.text().chars().anyMatch(Character::isDigit)) return null;
        List<Integer> cuts = new ArrayList<>();
        int previous = -1;
        for (int i = 0; i < c.words().size(); i++) {
            Word w = c.words().get(i);
            Cell alone = new Cell(w.text(), w.x(), w.x() + w.width());
            int best = bestSpan(spans, alone);
            if (over && alone.overlap(spans.get(best).left, spans.get(best).right) <= 0) return null;
            if (i > 0 && best != previous) cuts.add(i);
            previous = best;
        }
        return cuts.isEmpty() ? null : cuts.stream().mapToInt(Integer::intValue).toArray();
    }

    /** The line with its cells cut before the words {@code cuts} names, or as it is. */
    private static Line split(Line line, Function<Cell, int @Nullable []> cuts) {
        List<Cell> cells = null;
        for (int i = 0; i < line.cells().size(); i++) {
            Cell c = line.cells().get(i);
            int[] at = c.words().isEmpty() ? null : cuts.apply(c);
            if (at != null && cells == null) cells = new ArrayList<>(line.cells().subList(0, i));
            if (cells == null) continue;
            int from = 0;
            for (int cut : at == null ? new int[0] : at) {
                cells.add(cellOf(c.words().subList(from, cut)));
                from = cut;
            }
            cells.add(from == 0 ? c : cellOf(c.words().subList(from, c.words().size())));
        }
        return cells == null ? line : new Line(line.number(), cells, line.gapBefore(), line.rule(), line.y());
    }

    private static void close(List<Line> block, List<List<Line>> blocks) {
        if (!block.isEmpty()) blocks.add(new ArrayList<>(block));
        block.clear();
    }

    /**
     * Whether {@code next} is a table of its own although its columns line up: it starts with a row of plain words that
     * fills every column, over at least two more rows of which the first is data, and {@code previous} is complete
     * without it. A block of one or two lines never is: rows that stand far apart come as such blocks.
     */
    private static boolean startsATable(List<Line> previous, List<Line> next) {
        List<Line> before = previous.stream().filter(l -> l.cells().size() >= 2).toList();
        List<Line> rows = next.stream().filter(l -> l.cells().size() >= 2).toList();
        if (before.size() < 3 || rows.size() < 3) return false;
        return rows.getFirst().cells().size() >= spans(rows).size() && isHeaderRow(texts(rows.getFirst()))
                && !isHeaderRow(texts(rows.get(1))) && before.stream().anyMatch(l -> !isHeaderRow(texts(l)));
    }

    private static String[] texts(Line line) {
        return line.cells().stream().map(Cell::text).toArray(String[]::new);
    }

    /** Whether most columns of {@code next} sit under columns of {@code previous}, and the other way round. */
    private static boolean aligned(List<Line> previous, List<Line> next, double unit) {
        List<Line> pa = previous.stream().filter(l -> l.cells().size() >= 2).toList();
        List<Line> pb = next.stream().filter(l -> l.cells().size() >= 2).toList();
        if (pa.isEmpty() || pb.isEmpty()) return false;
        List<Span> a = spans(pa);
        List<Span> b = spans(pb);
        if (a.size() < 2 || b.size() < 2) return false;
        return share(a, b, unit) >= 0.6 && share(b, a, unit) >= 0.6;
    }

    /** The share of columns in {@code of} that line up with one in {@code in}: same left edge, or same right edge. */
    private static double share(List<Span> of, List<Span> in, double unit) {
        long hits = of.stream().filter(s -> in.stream().anyMatch(o -> edges(s, o, unit))).count();
        return (double) hits / of.size();
    }

    /** Two columns line up when they start or end together (left- or right-aligned), within a little. */
    private static boolean edges(Span a, Span b, double unit) {
        double tolerance = Math.max(4 * unit, Math.min(a.right - a.left, b.right - b.left) * 0.15);
        if (a.left >= 1_000_000 || b.left >= 1_000_000) return Math.abs(a.left - b.left) < 1;   // split by delimiters
        return Math.abs(a.left - b.left) <= tolerance || Math.abs(a.right - b.right) <= tolerance;
    }

    /** A column's horizontal extent. */
    private static final class Span {
        double left;
        double right;

        Span(double left, double right) {
            this.left = left;
            this.right = right;
        }
    }

    private static @Nullable Table build(int page, List<Line> lines) {
        List<Span> spans = spans(lines);
        if (spans.size() < 2) return null;

        // cells into the grid
        List<String[]> grid = new ArrayList<>();
        List<Integer> lineNumbers = new ArrayList<>();
        for (Line line : lines) {
            String[] row = new String[spans.size()];
            Arrays.fill(row, "");
            for (Cell c : line.cells()) {
                int best = bestSpan(spans, c);
                row[best] = row[best].isEmpty() ? c.text() : row[best] + " " + c.text();
            }
            grid.add(row);
            lineNumbers.add(line.number());
        }

        // narrow neighbouring columns never filled in the same row are one column a character off ("2" and "1" of Qty)
        for (int c = 0; c + 1 < spans.size(); c++) {
            int a = c;
            boolean apart = grid.stream().noneMatch(r -> !r[a].isEmpty() && !r[a + 1].isEmpty());
            double gap = spans.get(a + 1).left - spans.get(a).right;
            boolean narrow = spans.get(a).right - spans.get(a).left <= 6 && spans.get(a + 1).right - spans.get(a + 1).left <= 6;
            if (apart && narrow && gap <= 3 && spans.get(a).left < 1_000_000) {
                for (String[] r : grid) if (r[a].isEmpty()) r[a] = r[a + 1];
                for (int k = 0; k < grid.size(); k++) {
                    String[] r = grid.get(k);
                    String[] n = new String[r.length - 1];
                    System.arraycopy(r, 0, n, 0, a + 1);
                    System.arraycopy(r, a + 2, n, a + 1, r.length - a - 2);
                    grid.set(k, n);
                }
                spans.get(a).right = spans.get(a + 1).right;
                spans.remove(a + 1);
                c--;
            }
        }

        // a header row a line or two in (the lines above it are not the table's): start the table there
        int header = -1;
        for (int h = 0; h < Math.min(3, grid.size() - 2) && header < 0; h++) {
            if (isHeaderRow(grid.get(h)) && !isHeaderRow(grid.get(h + 1))) header = h;
        }
        if (header > 0) {
            // the lines above the header are not the table's: work out its columns again without them, as their
            // cells ("Cashier: Rio") may have joined two of its columns
            return build(page, lines.subList(header, lines.size()));
        }

        List<String[]> rows = new ArrayList<>();
        List<int[]> rowLines = new ArrayList<>();
        if (anchoredRows(grid, lineNumbers, lines.stream().map(Line::y).toList(), rows, rowLines)) {
            grid = List.of();   // rows made from their anchors; nothing left to join below
        }
        // a row that starts with an empty first column and fills less than half continues the row above
        for (int i = 0; i < grid.size(); i++) {
            String[] row = grid.get(i);
            long filled = Arrays.stream(row).filter(s -> !s.isEmpty()).count();
            // a wrapped cell: one cell alone in a wide table, or a line with its first column empty and few cells
            boolean continuation = !rows.isEmpty()
                    && ((filled == 1 && row.length > 2) || (row[0].isEmpty() && filled * 2 <= row.length));
            if (continuation) {
                String[] above = rows.getLast();
                for (int c = 0; c < row.length; c++) {
                    if (!row[c].isEmpty()) above[c] = above[c].isEmpty() ? row[c] : above[c] + " " + row[c];
                }
                rowLines.getLast()[1] = lineNumbers.get(i);
            } else {
                rows.add(row.clone());
                rowLines.add(new int[] {lineNumbers.get(i), lineNumbers.get(i)});
            }
        }

        rows = dropEmptyColumns(rows);
        if (rows.isEmpty() || rows.getFirst().length < 2) return null;

        // the columns must really be used: at least two columns filled in at least two rows
        int width = rows.getFirst().length;
        long usedColumns = 0;
        for (int c = 0; c < width; c++) {
            int col = c;
            if (rows.stream().filter(r -> !r[col].isEmpty()).count() >= 2) usedColumns++;
        }
        if (usedColumns < 2) return null;

        rows = mergeByValueObjects(rows);
        width = rows.getFirst().length;

        // header: first row(s) of plain words, over typed columns
        int headerRows = 0;
        if (rows.size() >= 2 && isHeaderLike(rows.getFirst()) && rows.getFirst().length >= 2) {
            headerRows = 1;
            List<String[]> body = rows.subList(1, rows.size());
            Profile[] profiles = profiles(body, width);
            while (headerRows < rows.size() - 1 && headerRows < 3 && isHeaderLike(rows.get(headerRows))
                    && overTypedColumns(rows.get(headerRows), profiles)) {
                headerRows++;
                profiles = profiles(rows.subList(headerRows, rows.size()), width);
            }
        }
        List<String[]> body = rows.subList(headerRows, rows.size());
        if (body.size() < 2) return null;                   // a header and one line is a label, not a table
        Profile[] profiles = profiles(body, width);

        List<Table.Column> columns = new ArrayList<>();
        Map<String, Integer> seen = new HashMap<>();
        for (int c = 0; c < width; c++) {
            StringBuilder name = new StringBuilder();
            for (int h = 0; h < headerRows; h++) {
                String part = rows.get(h)[c];
                if (!part.isEmpty()) name.append(name.isEmpty() ? "" : " ").append(part);
            }
            String n = name.isEmpty() ? "Column " + (c + 1) : name.toString();
            int count = seen.merge(n.toLowerCase(), 1, Integer::sum);
            if (count > 1) n = n + " " + count;
            columns.add(new Table.Column(c, n, Optional.ofNullable(profiles[c].type), profiles[c].numeric));
        }
        List<List<String>> cells = body.stream().map(List::of).toList();
        return new Table(page, rowLines.getFirst()[0], rowLines.getLast()[1], headerRows > 0, columns, cells);
    }

    /**
     * Rows anchored on their numbers. A line with a number, an amount or a quantity in it is a row's anchor; every
     * other short line (fewer than half the columns filled) is part of an anchor's row. When text comes before the
     * first anchor, the rows are printed centred on their anchors (a wrapped description above and below its numbers),
     * so a line belongs to the nearest anchor; otherwise it belongs to the anchor above it. A header row stays a row.
     *
     * @return false (and nothing added) when fewer than two lines are anchors: the plain joining applies
     */
    private static boolean anchoredRows(List<String[]> grid, List<Integer> lineNumbers, List<Double> ys, List<String[]> rows,
                                        List<int[]> rowLines) {
        int start = !grid.isEmpty() && isHeaderRow(grid.getFirst()) ? 1 : 0;
        int n = grid.size();
        boolean[] anchor = new boolean[n];
        boolean[] part = new boolean[n];
        int anchors = 0;
        // the key column: the first one holding a number in at least one line in six (an item number, a quantity;
        // a row can span several lines);
        // a row is an anchor when it has a number there (or, without such a column, anywhere)
        int width = grid.isEmpty() ? 0 : grid.getFirst().length;
        int key = -1;
        for (int c = 0; c < width && key < 0; c++) {
            int col = c;
            long numbers = grid.subList(start, n).stream().filter(r -> isAmount(r[col])).count();
            if (numbers >= 2 && numbers * 6 >= n - start) key = c;
        }
        for (int i = start; i < n; i++) {
            String[] row = grid.get(i);
            long filled = Arrays.stream(row).filter(s -> !s.isEmpty()).count();
            anchor[i] = key >= 0 ? isAmount(row[key]) : Arrays.stream(row).anyMatch(TableDetector::isAmount);
            part[i] = !anchor[i] && filled > 0 && (filled == 1 || filled * 2 <= row.length || key >= 0);
            if (anchor[i]) anchors++;
        }
        // after the last anchor, a line with amounts is a total ("Subtotal  390.00"), not part of the last row
        int lastAnchor = -1;
        for (int i = start; i < n; i++) if (anchor[i]) lastAnchor = i;
        for (int i = lastAnchor + 1; i < n; i++) {
            if (Arrays.stream(grid.get(i)).anyMatch(TableDetector::isAmount)) part[i] = false;
        }
        if (anchors < 2) return false;
        // only when there are lines to place: otherwise the table is already one line per row
        boolean anyPart = false;
        for (int i = start; i < n; i++) anyPart |= part[i];
        if (!anyPart) return false;

        int firstAnchor = start;
        while (!anchor[firstAnchor]) firstAnchor++;
        boolean centred = false;
        for (int i = start; i < firstAnchor; i++) centred |= part[i];

        int[] owner = new int[n];
        for (int i = 0; i < n; i++) {
            owner[i] = i;
            if (!part[i]) continue;
            int best = -1;
            if (centred) {
                double bestDistance = Double.MAX_VALUE;
                for (int a = start; a < n; a++) {
                    if (!anchor[a]) continue;
                    double d = Math.abs(ys.get(a) - ys.get(i));
                    if (d <= bestDistance) {   // a tie goes to the anchor below: centred text starts above its numbers
                        bestDistance = d;
                        best = a;
                    }
                }
            } else {
                for (int a = start; a < i; a++) if (anchor[a]) best = a;
            }
            if (best >= 0) owner[i] = best;
        }

        // one row per header, anchor, or line that belongs to none; parts joined in line order
        Map<Integer, String[]> made = new LinkedHashMap<>();
        Map<Integer, int[]> lines = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) {
            if (owner[i] == i) {
                made.put(i, grid.get(i).clone());
                lines.put(i, new int[] {lineNumbers.get(i), lineNumbers.get(i)});
            }
        }
        for (int i = 0; i < n; i++) {
            if (owner[i] == i) continue;
            String[] into = made.get(owner[i]);
            String[] from = grid.get(i);
            int[] span = lines.get(owner[i]);
            for (int c = 0; c < from.length; c++) {
                if (from[c].isEmpty()) continue;
                // a line above its anchor reads before it, a line below after it
                boolean above = lineNumbers.get(i) < span[0] || i < owner[i];
                into[c] = into[c].isEmpty() ? from[c] : above ? from[c] + " " + into[c] : into[c] + " " + from[c];
            }
            span[0] = Math.min(span[0], lineNumbers.get(i));
            span[1] = Math.max(span[1], lineNumbers.get(i));
        }
        rows.addAll(made.values());
        rowLines.addAll(lines.values());
        return true;
    }

    /** A number, an amount of money, or a quantity: what a table row's anchor holds. */
    private static boolean isAmount(String cell) {
        if (cell.isEmpty()) return false;
        if (isNumber(cell)) return true;
        Optional<ValueObject.Type> t = identify(cell);
        return t.filter(x -> x == ValueObject.Type.MONEY || x == ValueObject.Type.QUANTITY || x == ValueObject.Type.PERCENTAGE)
                .isPresent();
    }

    /** Column extents: the cells of the most common row shape, merged where they overlap; other cells join or add. */
    /**
     * The lines whose cells each keep to their own column, clear of the middle of the columns beside it; empty when too
     * few do, as when rows of as many cells leave out different columns.
     */
    private static List<Line> regular(List<Line> lines, int width) {
        if (lines.size() < 5) return List.of();
        double[] middle = new double[width];
        for (int c = 0; c < width; c++) {
            int col = c;
            middle[c] = lines.stream().map(l -> l.cells().get(col)).mapToDouble(x -> (x.x() + x.right()) / 2).sorted().toArray()[lines.size() / 2];
        }
        List<Line> regular = lines.stream().filter(l -> {
            for (int c = 0; c < width; c++) {
                Cell cell = l.cells().get(c);
                if ((c > 0 && cell.x() <= middle[c - 1]) || (c + 1 < width && cell.right() >= middle[c + 1])) return false;
            }
            return true;
        }).toList();
        return regular.size() >= lines.size() * 0.8 ? regular : List.of();
    }

    private static List<Span> spans(List<Line> lines) {
        Map<Integer, Long> shapes = lines.stream().filter(l -> l.cells().size() >= 2)
                .collect(Collectors.groupingBy(l -> l.cells().size(), Collectors.counting()));
        int mode = shapes.entrySet().stream()
                .max(Map.Entry.<Integer, Long>comparingByValue().thenComparing(Map.Entry.comparingByKey()))
                .map(Map.Entry::getKey).orElse(2);

        List<Line> usual = lines.stream().filter(l -> l.cells().size() == mode).toList();
        List<Line> regular = regular(usual, mode);
        List<Span> spans = new ArrayList<>();
        if (!regular.isEmpty()) {
            // every nth cell is the nth column's, though a heading may reach a little over the column beside it
            for (int c = 0; c < mode; c++) {
                int col = c;
                double left = regular.stream().mapToDouble(l -> l.cells().get(col).x()).min().orElseThrow();
                double right = regular.stream().mapToDouble(l -> l.cells().get(col).right()).max().orElseThrow();
                spans.add(new Span(left, right));
            }
        } else {
            for (Cell c : usual.stream().flatMap(l -> l.cells().stream()).sorted(Comparator.comparingDouble(Cell::x)).toList()) {
                if (!spans.isEmpty() && c.x() < spans.getLast().right) {
                    spans.getLast().right = Math.max(spans.getLast().right, c.right());
                } else {
                    spans.add(new Span(c.x(), c.right()));
                }
            }
        }
        for (Line l : lines) {
            if (l.cells().size() == mode) continue;
            for (Cell c : l.cells()) {
                boolean overlaps = spans.stream().anyMatch(s -> c.overlap(s.left, s.right) > 0);
                if (!overlaps) {
                    spans.add(new Span(c.x(), c.right()));
                    spans.sort(Comparator.comparingDouble(s -> s.left));
                }
            }
        }
        return spans;
    }

    private static int bestSpan(List<Span> spans, Cell c) {
        int best = 0;
        double bestScore = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < spans.size(); i++) {
            Span s = spans.get(i);
            double overlap = c.overlap(s.left, s.right);
            double score = overlap > 0 ? overlap : -Math.abs((c.x() + c.right()) / 2 - (s.left + s.right) / 2);
            if (score > bestScore) {
                bestScore = score;
                best = i;
            }
        }
        return best;
    }

    private static List<String[]> dropEmptyColumns(List<String[]> rows) {
        int width = rows.getFirst().length;
        List<Integer> keep = new ArrayList<>();
        for (int c = 0; c < width; c++) {
            int col = c;
            if (rows.stream().anyMatch(r -> !r[col].isEmpty())) keep.add(c);
        }
        return rows.stream().map(r -> keep.stream().map(c -> r[c]).toArray(String[]::new)).collect(Collectors.toList());
    }

    /**
     * Joins neighbouring columns whose cells, read together, are one value object that neither is alone
     * ({@code "149.99" | "USD"} is MONEY; {@code "3:30" | "PM"} is TIME).
     */
    private static List<String[]> mergeByValueObjects(List<String[]> rows) {
        boolean merged = true;
        while (merged && rows.getFirst().length > 2) {
            merged = false;
            int width = rows.getFirst().length;
            for (int c = 0; c + 1 < width; c++) {
                int a = c;
                List<String[]> both = rows.stream().filter(r -> !r[a].isEmpty() && !r[a + 1].isEmpty()).toList();
                if (both.size() < 2) continue;
                Map<ValueObject.Type, Long> joined = both.stream()
                        .map(r -> identify(r[a] + " " + r[a + 1])).flatMap(Optional::stream)
                        .collect(Collectors.groupingBy(Function.identity(), Collectors.counting()));
                Optional<ValueObject.Type> together = majority(joined, both.size());
                if (together.isEmpty()) continue;
                ValueObject.Type t = together.get();
                long aloneA = both.stream().filter(r -> identify(r[a]).filter(t::equals).isPresent()).count();
                long aloneB = both.stream().filter(r -> identify(r[a + 1]).filter(t::equals).isPresent()).count();
                if (aloneA >= both.size() * MAJORITY || aloneB >= both.size() * MAJORITY) continue;
                rows = rows.stream().map(r -> {
                    String[] n = new String[r.length - 1];
                    System.arraycopy(r, 0, n, 0, a);
                    n[a] = (r[a] + " " + r[a + 1]).strip();
                    System.arraycopy(r, a + 2, n, a + 1, r.length - a - 2);
                    return n;
                }).collect(Collectors.toList());
                merged = true;
                break;
            }
        }
        return rows;
    }

    // ── Column profiles ───────────────────────────────────────────────────

    /** What a column's cells mostly are. */
    private record Profile(ValueObject.@Nullable Type type, boolean numeric) {}

    /** What most of these cells are, if they agree. */
    static Optional<ValueObject.Type> type(List<String> cells) {
        return Optional.ofNullable(profile(cells).type());
    }

    /** Whether most of these cells are numbers. */
    static boolean isNumeric(List<String> cells) {
        return profile(cells).numeric();
    }

    private static Profile[] profiles(List<String[]> body, int width) {
        Profile[] out = new Profile[width];
        for (int c = 0; c < width; c++) {
            int col = c;
            out[c] = profile(body.stream().map(r -> r[col]).filter(s -> !s.isEmpty()).toList());
        }
        return out;
    }

    private static Profile profile(List<String> cells) {
        if (cells.isEmpty()) return new Profile(null, false);
        Map<ValueObject.Type, Long> types = new LinkedHashMap<>();
        for (String s : cells) identify(s).ifPresent(t -> types.merge(t, 1L, Long::sum));
        long numbers = cells.stream().filter(TableDetector::isNumber).count();
        return new Profile(majority(types, cells.size()).orElse(null), numbers >= cells.size() * MAJORITY);
    }

    private static Optional<ValueObject.Type> majority(Map<ValueObject.Type, Long> votes, int total) {
        return votes.entrySet().stream().max(Map.Entry.comparingByValue())
                .filter(e -> e.getValue() >= total * MAJORITY).map(Map.Entry::getKey);
    }

    /** A row that names two or more columns. */
    private static boolean isHeaderRow(String[] row) {
        return isHeaderLike(row) && Arrays.stream(row).filter(x -> !x.isEmpty()).count() >= 2
                && Arrays.stream(row).noneMatch(x -> x.contains(":"));
    }

    /** No numbers, no value objects: words that name columns. */
    private static boolean isHeaderLike(String[] row) {
        long filled = Arrays.stream(row).filter(s -> !s.isEmpty()).count();
        if (filled == 0) return false;
        for (String s : row) {
            if (s.isEmpty()) continue;
            if (isNumber(s) || identify(s).isPresent() || s.chars().noneMatch(Character::isLetter)) return false;
        }
        return true;
    }

    /** A second header row sits over typed or numeric columns, where a body row would hold a value. */
    private static boolean overTypedColumns(String[] row, Profile[] profiles) {
        for (int c = 0; c < row.length; c++) {
            if ((profiles[c].type() != null || profiles[c].numeric()) && !row[c].isEmpty()) return true;
        }
        return false;
    }

    /** An amount as printed ({@code $3.60}, {@code 1,250.00}): two of them side by side are two columns. */
    static boolean isPrintedAmount(String s) {
        return PRINTED_AMOUNT.matcher(s).matches();
    }

    private static boolean isNumber(String s) {
        return NUMBER.matcher(s.strip()).matches();
    }
}
