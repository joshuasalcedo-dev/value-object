package io.joshuasalcedo.valueobject.financial;

import io.joshuasalcedo.valueobject.core.ValueObjectException;
import io.joshuasalcedo.valueobject.financial.Reconciliation.Status;
import io.joshuasalcedo.valueobject.format.Csv;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ReconciliationTest {

    private static String report(String title, String clerk, String day, String net, String thirdNet) {
        return """
                %s

                Date      %s
                Cashier   %s
                NET SALES   $%s

                Date and Time          Amount     Fee      Net       Description
                Jan 5, 2026 5:02 pm    $120.00    $24.00   $96.00    Order one
                Jan 5, 2026 6:10 pm    $10.00     $2.00    $8.00     Order two
                Jan 5, 2026 7:45 pm    $125.00    $25.00   %s    Order three
                Jan 5, 2026 9:30 pm    $5.00      $1.00    $4.00     Order four
                """.formatted(title, day, clerk, net, thirdNet);
    }

    private static Reconciliation check(String text) {
        return ReconciledDocument.read("doc", text).reconciliation();
    }

    @Test
    void aReportThatAddsUpIsVerified() {
        Reconciliation r = check(report("Sales Report", "Ana", "January 5, 2026", "208.00", "$100.00"));
        assertEquals(Status.VERIFIED, r.status(), r::toString);
        assertEquals(4, r.rows().size());
        assertEquals(5, r.checks().size());
        assertTrue(r.failed().isEmpty());
        assertTrue(r.diff().isEmpty());
    }

    @Test
    void aWrongRowIsFoundWithItsDifference() {
        Reconciliation r = check(report("Sales Report", "Ana", "January 5, 2026", "208.00", "$90.00 "));
        assertEquals(Status.MISMATCH, r.status());
        assertEquals(List.of("gross - fee = net", "sum of net = total"), r.failed().stream().map(Reconciliation.Check::name).toList());
        assertEquals("page 1, row 3", r.failed().getFirst().where());
        assertEquals("10.00", r.failed().getFirst().diff().amount().toPlainString());
        assertEquals("-10.00", r.diff().orElseThrow().amount().toPlainString(), "the document's own difference comes first");
    }

    @Test
    void aMissingNetIsWorkedOutAndTheTotalProvesIt() {
        Reconciliation r = check(report("Sales Report", "Ana", "January 5, 2026", "208.00", "       "));
        assertEquals(Status.VERIFIED, r.status(), r::toString);
        assertTrue(r.rows().get(2).derived());
        assertEquals("100.00", r.rows().get(2).net().orElseThrow().amount().toPlainString());
    }

    @Test
    void aWorkedOutNetDoesNotHideAWrongTotal() {
        assertEquals(Status.MISMATCH, check(report("Sales Report", "Ana", "January 5, 2026", "300.00", "       ")).status());
    }

    @Test
    void theToleranceIsWhatYouSay() {
        SalesReport report = SalesReport.parse(report("Sales Report", "Ana", "January 5, 2026", "208.05", "$100.00"));
        assertEquals(Status.MISMATCH, Reconciliation.of(report).status());
        assertEquals(Status.VERIFIED, Reconciliation.of(report, report.tables(), new BigDecimal("0.05")).status());
        assertThrows(ValueObjectException.class, () -> Reconciliation.of(report, report.tables(), new BigDecimal("-1")));
    }

    @Test
    void aReceiptIsCheckedByWhatWasPaid() {
        String text = """
                CORNER MART

                05/01/2026  14:02
                Tea                    2.50
                Bread                  4.75
                TOTAL                  %s
                CASH                  10.00
                CHANGE                 2.75
                """;
        Reconciliation right = check(text.formatted("7.25"));
        assertEquals(Status.VERIFIED, right.status(), right::toString);
        Reconciliation wrong = check(text.formatted("7.75"));
        assertEquals(Status.MISMATCH, wrong.status());
        assertEquals("-0.50", wrong.diff().orElseThrow().amount().toPlainString());
    }

    @Test
    void aTotalWorkedOutFromTheAmountsIsNotVerifiedByThem() {
        ReconciledDocument paid = ReconciledDocument.read("paid", "CORNER MART\nRECEIPT\nTOTAL   a~b\nCASH   10.00\nCHANGE   2.75\n");
        assertEquals("7.25", paid.document().orElseThrow().total().orElseThrow().amount().toPlainString());
        assertEquals(Status.PARTIAL, paid.reconciliation().status(), paid::toString);
        ReconciledDocument lines = ReconciledDocument.read("lines", """
                INVOICE
                Invoice No: A-17
                Date: 2026-01-05

                Description        Qty    Unit Price    Amount
                Bolt M8             10      USD 1.50     USD 15.00
                Washer               4      USD 0.25      USD 1.00
                """);
        assertEquals("16.00", lines.document().orElseThrow().total().orElseThrow().amount().toPlainString());
        assertEquals(Status.PARTIAL, lines.reconciliation().status(), lines::toString);
    }

    @Test
    void anInvoiceIsCheckedLineByLine() {
        String text = """
                INVOICE
                Invoice No: A-17
                Date: 2026-01-05

                Description        Qty    Unit Price    Amount
                Bolt M8             10          1.50     15.00
                Washer               4          0.25     %s

                Subtotal                                 16.00
                Tax                                       1.60
                Total                                    17.60
                """;
        assertEquals(Status.VERIFIED, check(text.formatted(" 1.00")).status());
        Reconciliation wrong = check(text.formatted(" 1.50"));
        assertEquals(Status.MISMATCH, wrong.status());
        assertTrue(wrong.failed().stream().anyMatch(c -> c.name().equals("quantity x price = amount") && c.where().equals("line 2")), wrong::toString);
    }

    @Test
    void nothingToCheckIsNotVerified() {
        assertEquals(Status.PARTIAL, check("Sales Report\nJanuary 5, 2026\nNET SALES   $208.00\n").status());
        assertEquals(Status.UNPARSED, check("A note to say hello.").status());
        assertEquals(Status.UNPARSED, check("").status());
    }

    @Test
    void theSamePeriodTwiceIsADuplicateUnlessTheWordsDiffer() {
        ReconciledDocument a = ReconciledDocument.read("a.pdf", report("Sales Report", "Ana", "January 5, 2026", "208.00", "$100.00"));
        ReconciledDocument again = ReconciledDocument.read("again.pdf", report("Sales Report", "Ana", "January 5, 2026", "208.00", "$100.00"));
        ReconciledDocument other = ReconciledDocument.read("other.pdf", report("Sales Report", "Ben", "January 5, 2026", "208.00", "$100.00"));
        ReconciledDocument next = ReconciledDocument.read("next.pdf", report("Sales Report", "Ana", "January 6, 2026", "208.00", "$100.00"));
        assertEquals(Map.of("a.pdf", List.of("again.pdf"), "again.pdf", List.of("a.pdf")),
                ReconciledDocument.duplicates(List.of(a, again, other, next)));
    }

    @Test
    void aBatchIsExportedAsThreeFiles(@TempDir Path folder) throws Exception {
        ReconciledDocument good = ReconciledDocument.read("good.pdf", report("Sales Report", "Ana", "January 5, 2026", "208.00", "$100.00"));
        ReconciledDocument off = ReconciledDocument.read("off, by 20.pdf", report("Sales Report", "Ana", "January 6, 2026", "228.00", "$100.00"));
        ReconciledDocument none = ReconciledDocument.read("=cmd.pdf", "A note.");
        Path out = folder.resolve("new/folder");
        Csv.export(List.of(good, off, none), out);

        List<Map<String, String>> summary = Csv.read(Files.readString(out.resolve("summary.csv")));
        assertEquals(List.of("VERIFIED", "MISMATCH", "UNPARSED"), summary.stream().map(r -> r.get("status")).toList());
        assertEquals("off, by 20.pdf", summary.get(1).get("source"));
        assertEquals("-20.00", summary.get(1).get("diff"));
        assertEquals("'=cmd.pdf", summary.get(2).get("source"), "a spreadsheet must not run it");
        assertEquals("208.00", summary.getFirst().get("total"));

        List<Map<String, String>> rows = Csv.read(Files.readString(out.resolve("rows.csv")));
        assertEquals(8, rows.size());
        assertEquals("96.00", rows.getFirst().get("net"));
        assertEquals("OK", rows.getFirst().get("check"));

        List<Map<String, String>> review = Csv.read(Files.readString(out.resolve("needs_review.csv")));
        assertEquals(List.of("off, by 20.pdf", "'=cmd.pdf"), review.stream().map(r -> r.get("source")).toList());
        assertEquals("sum of net = total (document): expected 228.00, got 208.00", review.getFirst().get("reason"));
    }
}
