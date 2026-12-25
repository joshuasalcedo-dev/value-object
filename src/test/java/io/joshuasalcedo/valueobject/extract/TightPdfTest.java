package io.joshuasalcedo.valueobject.extract;

import io.joshuasalcedo.valueobject.financial.ReconciledDocument;
import io.joshuasalcedo.valueobject.financial.Reconciliation;
import io.joshuasalcedo.valueobject.financial.SalesReport;
import io.joshuasalcedo.valueobject.table.Table;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** PDFs whose columns touch, made here: runs drawn one after the other with no space and no gap between them. */
class TightPdfTest {

    private static final PDFont FONT = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
    private static final float SIZE = 9;

    @TempDir
    Path folder;

    /** Text at a place: its left edge, or its right edge when {@code right}. */
    private record Run(String text, float x, float y, boolean right) {}

    private static float width(String text) throws IOException {
        return FONT.getStringWidth(text) / 1000 * SIZE;
    }

    private Path pdf(String name, List<List<Run>> pages) throws IOException {
        Path file = folder.resolve(name);
        try (PDDocument doc = new PDDocument()) {
            for (List<Run> runs : pages) {
                PDPage page = new PDPage();
                doc.addPage(page);
                try (PDPageContentStream out = new PDPageContentStream(doc, page)) {
                    for (Run r : runs) {
                        out.beginText();
                        out.setFont(FONT, SIZE);
                        out.newLineAtOffset(r.right() ? r.x() - width(r.text()) : r.x(), 750 - r.y());
                        out.showText(r.text());
                        out.endText();
                    }
                }
            }
            doc.save(file.toFile());
        }
        return file;
    }

    @Test
    void valuesThatTouchKeepASpace() throws IOException {
        float x = 60;
        Path file = pdf("touch.pdf", List.of(List.of(
                new Run("Jan 5, 2024", x, 0, false), new Run("5:02 pm", x + width("Jan 5, 2024"), 0, false),
                new Run("$120.00", x, 20, false), new Run("Payment received", x + width("$120.00"), 20, false),
                new Run("$20.00", x, 40, false), new Run("$4.00", x + width("$20.00"), 40, false))));
        String text = Pdf.text(file);
        assertTrue(text.contains("2024 5:02 pm"), text);
        assertTrue(text.matches("(?s).*\\$120\\.00 +Payment.*"), text);
        assertTrue(text.matches("(?s).*\\$20\\.00 +\\$4\\.00.*"), text);
    }

    @Test
    void aValueIsNotCutApart() throws IOException {
        Path file = pdf("whole.pdf", List.of(List.of(new Run("INV20245:1 SKU2024512 v1.25Beta 1,234.56USD 2024", 60, 0, false))));
        assertEquals("INV20245:1 SKU2024512 v1.25Beta 1,234.56USD 2024", Pdf.text(file).strip());
    }

    /** A report as a payment service prints it: a title, a summary of its totals, then narrow columns over two pages. */
    private Path report(String name, String net, int rows, int perPage) throws IOException {
        List<List<Run>> pages = new ArrayList<>();
        List<Run> page = new ArrayList<>(List.of(new Run("Daily Sales Report", 240, 0, false), new Run("March 9, 2026", 250, 18, false),
                new Run("Services", 300, 36, true), new Run("$" + net, 305, 36, false),
                new Run("NET SALES", 300, 54, true), new Run("$" + net, 305, 54, false)));
        float y = 80;
        page.addAll(headings(y));
        for (int i = 0; i < rows; i++) {
            if (i > 0 && i % perPage == 0) {
                pages.add(page);
                page = new ArrayList<>(headings(10));
                y = 10;
            }
            y += 18;
            boolean big = i % 2 == 0;
            page.add(new Run("Mar 9, 2026", 60, y, false));
            page.add(new Run("1" + i % 3 + ":4" + i % 10 + " PM", 60 + width("Mar 9, 2026") + 2, y, false));
            page.add(new Run(big ? "$120.00" : "$5.00", 186, y, true));
            page.add(new Run(big ? "$24.00" : "$1.00", 218, y, true));
            page.add(new Run(big ? "$96.00" : "$4.00", 250, y, true));
            page.add(new Run("Payment for order " + (100 + i), 252, y, false));
        }
        pages.add(page);
        return pdf(name, pages);
    }

    private static List<Run> headings(float y) throws IOException {
        return List.of(new Run("Date and Time", 80, y, false), new Run("Amount", 152, y, false), new Run("Fee", 200, y, false),
                new Run("Net", 230, y, false), new Run("Description", 290, y, false));
    }

    @Test
    void narrowColumnsAreColumnsAndTheSummaryIsNoHeading() throws IOException {
        try (Pdf.Document doc = Pdf.open(report("report.pdf", "1000.00", 20, 12))) {
            List<Table> tables = new ArrayList<>();
            for (int p = 1; p <= doc.pages(); p++) tables.addAll(doc.page(p, null).tables());
            assertEquals(2, tables.size(), tables::toString);
            for (Table t : tables) {
                assertEquals(List.of("Date and Time", "Amount", "Fee", "Net", "Description"),
                        t.columns().stream().map(Table.Column::name).toList());
            }
            assertEquals("$120.00", tables.getFirst().cell(0, 1), "the first row is a row, not a heading");
            assertEquals(20, tables.get(0).continuedBy(tables.get(1)).orElseThrow().height());
        }
    }

    @Test
    void aReportIsReconciledOverItsPages() throws IOException {
        ReconciledDocument read = Pdf.reconcile(report("report.pdf", "1000.00", 20, 12), null);
        SalesReport report = assertInstanceOf(SalesReport.class, read.document().orElseThrow());
        assertEquals(LocalDate.of(2026, 3, 9), report.date().orElseThrow());
        assertEquals("1000.00", report.netSales().orElseThrow().amount().toPlainString());
        assertEquals(20, read.reconciliation().rows().size());
        assertEquals(Reconciliation.Status.VERIFIED, read.reconciliation().status(), () -> read.reconciliation().failed().toString());
        assertEquals("report.pdf", read.source());
    }

    @Test
    void aReportThatDoesNotAddUpSaysByHowMuch() throws IOException {
        Reconciliation r = Pdf.reconcile(report("off.pdf", "1100.00", 20, 12), null).reconciliation();
        assertEquals(Reconciliation.Status.MISMATCH, r.status());
        assertEquals("-100.00", r.diff().orElseThrow().amount().toPlainString());
        assertFalse(r.verified());
    }
}
