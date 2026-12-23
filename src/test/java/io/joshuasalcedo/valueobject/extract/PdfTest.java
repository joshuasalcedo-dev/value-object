package io.joshuasalcedo.valueobject.extract;

import io.joshuasalcedo.valueobject.core.ValueObjectException;
import io.joshuasalcedo.valueobject.format.Json;
import io.joshuasalcedo.valueobject.table.Table;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class PdfTest {

    private static final Path SAMPLES = Path.of("src/test/resources/samples");

    @Test
    void aPageHoldsTheSameTextAsTheWholeRead() {
        Path pdf = SAMPLES.resolve("bill-telco.pdf");
        try (Pdf.Document doc = Pdf.open(pdf)) {
            Pdf.Page page = doc.page(1, null);
            assertEquals(Pdf.pages(pdf, null).getFirst(), page.text());
            assertFalse(page.scanned());
            assertFalse(page.tables().isEmpty());
        }
    }

    @Test
    void aTableCanBeSavedAsJsonAndReadBack() {
        try (Pdf.Document doc = Pdf.open(SAMPLES.resolve("invoice-contractor.pdf"))) {
            for (Table table : doc.page(1, null).tables()) {
                assertEquals(table, Json.read(Json.of(table), Table.class));
            }
        }
    }

    @Test
    void aScannedPageIsEmptyWithoutOcrAndReadWithIt() {
        try (Pdf.Document doc = Pdf.open(SAMPLES.resolve("receipt-store-scan.pdf"))) {
            assertEquals("", doc.page(1, null).text().strip());
            assumeTrue(Ocr.findTessdata("eng").isPresent(), "needs eng.traineddata");
            try (Ocr ocr = Ocr.english()) {
                Pdf.Page page = doc.page(1, ocr);
                assertTrue(page.scanned());
                assertFalse(page.tables().isEmpty());
                assertTrue(page.tables().stream().allMatch(t -> t.page() == 1));
            }
        }
    }

    @Test
    void saysWhatIsMissing() {
        assertThrows(ValueObjectException.class, () -> Pdf.open(SAMPLES.resolve("none.pdf")));
        try (Pdf.Document doc = Pdf.open(SAMPLES.resolve("bill-telco.pdf"))) {
            assertThrows(ValueObjectException.class, () -> doc.page(99, null));
        }
    }
}
