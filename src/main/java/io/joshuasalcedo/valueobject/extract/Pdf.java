package io.joshuasalcedo.valueobject.extract;

import io.joshuasalcedo.valueobject.core.ValueObject;
import io.joshuasalcedo.valueobject.core.ValueObjectException;
import io.joshuasalcedo.valueobject.extract.Ocr;
import io.joshuasalcedo.valueobject.financial.ReconciledDocument;
import io.joshuasalcedo.valueobject.table.Layout;
import io.joshuasalcedo.valueobject.table.Table;
import io.joshuasalcedo.valueobject.table.TableDetector;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;
import org.jspecify.annotations.Nullable;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads PDFs into the laid-out text the rest of the library reads: every word at the column of its position on the
 * page (see {@link Layout}), so tables line up and labels stay beside their values. A page with a text layer is read
 * from it; a scanned page (no text) is rendered at 300 DPI and read with {@link Ocr} when one is given.
 *
 * <pre>{@code
 * String text = Pdf.text(Path.of("bill.pdf"));               // text-layer pages
 * try (Ocr ocr = Ocr.english()) {
 *     BillingDocument bill = BillingDocument.parse(Pdf.text(Path.of("scan.pdf"), ocr));   // scanned pages too
 * }
 * }</pre>
 *
 * <p>{@link #open} reads a long PDF one page at a time, keeping none of them:
 *
 * <pre>{@code
 * try (Pdf.Document pdf = Pdf.open(Path.of("report.pdf"))) {
 *     for (int n = 1; n <= pdf.pages(); n++) save(pdf.page(n, null).tables());
 * }
 * }</pre>
 *
 * <p>Needs {@code org.apache.pdfbox:pdfbox} (3.x), an optional dependency of this library: add it to read PDFs.
 * Pages are separated by a form feed ({@code \f}) between blank lines.
 *
 * @author JoshuaSalcedo
 */
public final class Pdf {

    /** The resolution scanned pages are rendered at for OCR. */
    public static final int OCR_DPI = 300;

    /** A page with fewer words than this in its text layer is taken for a scan. */
    private static final int SCAN_BELOW_WORDS = 3;

    /**
     * Where two values touch: a narrow column's text ends exactly where the next begins, so no gap says so. A year then a
     * time ({@code 2024|5:02}), an amount then a word ({@code $120.00|Payment}), an amount then an amount.
     */
    private static final Pattern SEAM = Pattern.compile("(?<=(?<!\\d)(?:19|20)\\d{2})(?=\\d{1,2}:\\d{2}(?!\\d))"
            + "|(?<=[$€£¥₱₹]\\d[\\d,]{0,14}\\.\\d{2})(?=\\p{Lu}\\p{Ll}{2})"
            + "|(?<=\\d\\.\\d{2})(?=[$€£¥₱₹]\\d)");

    private Pdf() {}

    /**
     * Opens a PDF to read it one page at a time.
     *
     * @param pdf the file
     * @return the open PDF, to close when done
     * @throws ValueObjectException if it cannot be read (not a PDF, or locked with a password)
     */
    public static Document open(Path pdf) {
        if (pdf == null || !Files.isRegularFile(pdf)) throw new ValueObjectException("No PDF at " + pdf);
        try {
            return new Document(pdf, Loader.loadPDF(pdf.toFile()));
        } catch (InvalidPasswordException e) {
            throw new ValueObjectException("The PDF is locked with a password: " + pdf.getFileName());
        } catch (IOException e) {
            throw unreadable(pdf, e);
        }
    }

    private static ValueObjectException unreadable(Path pdf, IOException e) {
        return new ValueObjectException("Not a readable PDF: " + pdf.getFileName() + " (" + e.getMessage() + ")", e);
    }

    /**
     * One page of a PDF.
     *
     * @param number  the page, from 1
     * @param text    its text, laid out as on the page
     * @param tables  its tables: from where its words are, or from its text when it is a scan
     * @param scanned whether it was read with OCR
     */
    public record Page(int number, String text, List<Table> tables, boolean scanned) {

        /** Copies the tables. */
        public Page {
            tables = List.copyOf(tables);
        }
    }

    /**
     * An open PDF, read one page at a time. It keeps no page and no image it has read. Not for concurrent use: to read
     * pages at the same time, open the file once per thread, each with an {@link Ocr} of its own.
     */
    public static final class Document implements AutoCloseable {

        private final Path file;
        private final PDDocument doc;

        private Document(Path file, PDDocument doc) {
            this.file = file;
            this.doc = doc;
            // PDFBox would keep every image it decoded
            doc.setResourceCache(null);
        }

        /** {@return how many pages it has} */
        public int pages() {
            return doc.getNumberOfPages();
        }

        /**
         * Reads one page.
         *
         * @param number the page, from 1
         * @param ocr    OCR for a scanned page, or null to leave it empty
         * @return the page
         * @throws ValueObjectException if there is no such page, or it cannot be read
         */
        public Page page(int number, @Nullable Ocr ocr) {
            if (number < 1 || number > pages()) throw new ValueObjectException("No page " + number + " in " + file.getFileName());
            try {
                List<TableDetector.Word> words = words(doc, number);
                if (words.size() >= SCAN_BELOW_WORDS || ocr == null) {
                    return new Page(number, Layout.text(words), TableDetector.detect(number, words), false);
                }
                String text = ocr.text(render(doc, number));
                List<Table> tables = ValueObject.tables(text).stream().map(t -> new Table(number, t.firstLine(), t.lastLine(),
                        t.hasHeader(), t.columns(), t.rows(), t.text())).toList();
                return new Page(number, text, tables, true);
            } catch (IOException e) {
                throw unreadable(file, e);
            }
        }

        @Override
        public void close() {
            try {
                doc.close();
            } catch (IOException e) {
                throw unreadable(file, e);
            }
        }
    }

    /**
     * Reads a PDF's text layer; scanned pages come back empty.
     *
     * @param pdf the file
     * @return its pages' text, laid out as on the page
     * @throws ValueObjectException if it cannot be read (not a PDF, or locked with a password)
     */
    public static String text(Path pdf) {
        return text(pdf, null);
    }

    /**
     * Reads a PDF: its text layer, and its scanned pages with OCR.
     *
     * @param pdf the file
     * @param ocr OCR for scanned pages, or null to leave them empty
     * @return its pages' text, laid out as on the page, pages separated by a form feed
     * @throws ValueObjectException if it cannot be read (not a PDF, or locked with a password)
     */
    public static String text(Path pdf, @Nullable Ocr ocr) {
        return String.join("\n\f\n", pages(pdf, ocr));
    }

    /**
     * Reads a PDF's bill, invoice, receipt or sales report, and checks that its amounts add up. Its tables are read from
     * where the words stand on the page, which tells narrow columns apart better than its text does.
     *
     * @param pdf the file
     * @param ocr OCR for scanned pages, or null to leave them empty
     * @return what was read, under the file's name, and whether it adds up
     * @throws ValueObjectException if it cannot be read (not a PDF, or locked with a password)
     * @since 2.0.1
     */
    public static ReconciledDocument reconcile(Path pdf, @Nullable Ocr ocr) {
        try (Document doc = open(pdf)) {
            List<String> texts = new ArrayList<>();
            List<Table> tables = new ArrayList<>();
            for (int page = 1; page <= doc.pages(); page++) {
                Page read = doc.page(page, ocr);
                texts.add(read.text());
                tables.addAll(read.tables());
            }
            return ReconciledDocument.read(String.valueOf(pdf.getFileName()), String.join("\n\f\n", texts), tables);
        }
    }

    /**
     * Reads a PDF page by page.
     *
     * @param pdf the file
     * @param ocr OCR for scanned pages, or null to leave them empty
     * @return one laid-out text per page, in order
     * @throws ValueObjectException if it cannot be read (not a PDF, or locked with a password)
     */
    public static List<String> pages(Path pdf, @Nullable Ocr ocr) {
        if (pdf == null || !Files.isRegularFile(pdf)) throw new ValueObjectException("No PDF at " + pdf);
        try (PDDocument doc = Loader.loadPDF(pdf.toFile())) {
            List<String> out = new ArrayList<>();
            for (int page = 1; page <= doc.getNumberOfPages(); page++) {
                List<TableDetector.Word> words = words(doc, page);
                if (words.size() < SCAN_BELOW_WORDS && ocr != null) {
                    out.add(ocr.text(render(doc, page)));
                } else {
                    out.add(Layout.text(words));
                }
            }
            return out;
        } catch (InvalidPasswordException e) {
            throw new ValueObjectException("The PDF is locked with a password: " + pdf.getFileName());
        } catch (IOException e) {
            throw new ValueObjectException("Not a readable PDF: " + pdf.getFileName() + " (" + e.getMessage() + ")", e);
        }
    }

    /**
     * Reads the words of one page's text layer, with their boxes, in points from the page's top left.
     *
     * @param pdf  the file
     * @param page the page, from 1
     * @return its words; empty for a scanned page
     * @throws ValueObjectException if it cannot be read
     */
    public static List<TableDetector.Word> words(Path pdf, int page) {
        try (PDDocument doc = Loader.loadPDF(pdf.toFile())) {
            if (page < 1 || page > doc.getNumberOfPages()) throw new ValueObjectException("No page " + page + " in " + pdf.getFileName());
            return words(doc, page);
        } catch (InvalidPasswordException e) {
            throw new ValueObjectException("The PDF is locked with a password: " + pdf.getFileName());
        } catch (IOException e) {
            throw new ValueObjectException("Not a readable PDF: " + pdf.getFileName() + " (" + e.getMessage() + ")", e);
        }
    }

    /** The page's words: the text stripper's runs of letters split at spaces, each with its box. */
    private static List<TableDetector.Word> words(PDDocument doc, int page) throws IOException {
        List<TableDetector.Word> words = new ArrayList<>();
        PDFTextStripper stripper = new PDFTextStripper() {
            @Override
            protected void writeString(String text, List<TextPosition> positions) {
                List<TextPosition> word = new ArrayList<>();
                for (TextPosition p : positions) {
                    if (p.getUnicode() == null || p.getUnicode().isBlank()) {
                        add(word, words);
                        word = new ArrayList<>();
                    } else {
                        word.add(p);
                    }
                }
                add(word, words);
            }
        };
        stripper.setSortByPosition(true);
        stripper.setStartPage(page);
        stripper.setEndPage(page);
        stripper.writeText(doc, new StringWriter());
        return words;
    }

    /** Adds a run of letters as a word, or as several when values touch in it. */
    private static void add(List<TextPosition> run, List<TableDetector.Word> words) {
        if (run.isEmpty()) return;
        StringBuilder text = new StringBuilder();
        for (TextPosition p : run) text.append(p.getUnicode());
        int from = 0;
        int at = 0;                                          // the character run.get(to) starts at
        int to = 0;
        Matcher seam = SEAM.matcher(text);
        while (seam.find()) {
            while (at < seam.start()) at += run.get(to++).getUnicode().length();
            if (at != seam.start() || to == from) continue;  // inside one glyph
            words.add(word(run.subList(from, to)));
            from = to;
        }
        words.add(word(run.subList(from, run.size())));
    }

    private static TableDetector.Word word(List<TextPosition> letters) {
        StringBuilder text = new StringBuilder();
        double height = 1;
        for (TextPosition p : letters) {
            text.append(p.getUnicode());
            height = Math.max(height, p.getHeightDir());
        }
        TextPosition first = letters.getFirst();
        TextPosition last = letters.getLast();
        double x = first.getXDirAdj();
        double right = last.getXDirAdj() + last.getWidthDirAdj();
        return new TableDetector.Word(text.toString(), x, first.getYDirAdj(), Math.max(1, right - x), height);
    }

    /** One page as a PNG, at {@link #OCR_DPI}. */
    private static byte[] render(PDDocument doc, int page) throws IOException {
        BufferedImage image = new PDFRenderer(doc).renderImageWithDPI(page - 1, OCR_DPI, ImageType.GRAY);
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        ImageIO.write(image, "png", png);
        return png.toByteArray();
    }
}
