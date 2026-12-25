package io.joshuasalcedo.valueobject.financial;

import io.joshuasalcedo.valueobject.geo.Country;
import io.joshuasalcedo.valueobject.geo.Demonym;
import io.joshuasalcedo.valueobject.geo.Language;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

/** What a till prints, in the many ways tills print it. Every shop here is made up. */
class TillReceiptTest {

    private static BigDecimal total(String lines) {
        return BillingDocument.detect("SOME SHOP SDN BHD\nRECEIPT\n" + lines).orElseThrow().total().orElseThrow().amount();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "TOTAL 4.90 / CASH 5.00 / CHANGE 0.10 | 4.90",
            "CASH 5.00 / TOTAL 4.90 | 4.90",
            "Sub Total 24.92 / GST 6% 1.50 / Total Incl. GST 26.42 | 26.42",
            "Total (Excl GST) 7.50 / Total GST 0.45 / Total Amt Payable 7.95 | 7.95",
            "Total 5.07 / Rounding Adj -0.02 / Total Rounded 5.05 | 5.05",
            "TOTAL QTY 3 / TOTAL ITEMS 3 / NETT TOTAL 12.30 | 12.30",
            "Total Discount 2.00 / Grand Total 18.00 / Total Savings 2.00 | 18.00",
            "T0TAL RM 22.60 | 22.60",
            "TOTAL / 33.80 / CASH 50.00 | 33.80",
            "TOTAL 263, 02 | 263.02",
            "TOTAL 9.43 0.57 / TOTAL DUE 10.00 / TOTAL 9.43 0.57 | 10.00",
    })
    void theTotalIsTheTotal(String lines, BigDecimal expected) {
        assertEquals(0, expected.compareTo(total(lines.replace(" / ", "\n"))), () -> total(lines.replace(" / ", "\n")).toString());
    }

    @Test
    void whatWasPaidSettlesWhichAmountIsTheTotal() {
        assertEquals(new BigDecimal("8.00"), total("TOTAL 8.00\nCASH 10.00\nCHANGE 2.00\nTOTAL 7.55"));
    }

    @Test
    void centsAreKeptWithoutACurrency() {
        BillingDocument d = BillingDocument.parse("CORNER SHOP\nRECEIPT\nTOTAL   22.60\n");
        assertEquals("22.60", d.total().orElseThrow().amount().toPlainString());
        assertEquals("22.60", Money.of("22.60", FiatCurrency.UNKNOWN).amount().toPlainString());
        assertEquals(Money.of("5", FiatCurrency.UNKNOWN), Money.of("5.00", FiatCurrency.UNKNOWN));
        assertEquals("1235", Money.of("1234.60", FiatCurrency.JPY).amount().toPlainString(), "a known currency still rounds");
    }

    @Test
    void aReceiptNeedsNoTitle() {
        String text = """
                2 NASI GORENG           50.000
                1 ES TEH                 8.000
                SUBTOTAL                58.000
                PAJAK                    5.800
                TOTAL                   63.800
                TUNAI                  100.000
                KEMBALI                 36.200
                """;
        Receipt r = assertInstanceOf(Receipt.class, BillingDocument.parse(text));
        assertEquals(0, new BigDecimal("63800").compareTo(r.total().orElseThrow().amount()));
        assertEquals(Reconciliation.Status.VERIFIED, Reconciliation.of(r).status(), () -> Reconciliation.of(r).toString());
    }

    @Test
    void textThatOnlySpeaksOfATotalIsNoReceipt() {
        assertTrue(BillingDocument.detect("The total was 45 people, a change from last year.").isEmpty());
        assertTrue(BillingDocument.detect("Our team\nTotal members   12\n").isEmpty());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "RM 5.00 | 03/04/2026 | 2026-04-03", "RM 5.00 | 3/4/2026 | 2026-04-03", "RM 5.00 | 03-04-2026 | 2026-04-03",
            "RM 5.00 | 03/04/26 | 2026-04-03", "RM 5.00 | 2026-04-03 | 2026-04-03", "RM 5.00 | 3 Apr 2026 | 2026-04-03",
            "RM 5.00 | 03 APR 26 | 2026-04-03", "RM 5.00 | Apr 3, 2026 | 2026-04-03",
            "USD 5.00 | 03/04/2026 | 2026-03-04", "USD 5.00 | 25/04/2026 | 2026-04-25",
    })
    void aDateIsReadAsItsCountryWritesIt(String total, String printed, LocalDate expected) {
        BillingDocument d = BillingDocument.parse("CORNER SHOP\nRECEIPT\n" + printed + "  10:15:02\nTOTAL   " + total + "\n");
        assertEquals(expected, d.date().orElseThrow());
    }

    @Test
    void aSalesReportHasItsParts() {
        SalesReport r = assertInstanceOf(SalesReport.class, BillingDocument.parse("""
                Harbour Kiosk
                Weekly Sales Summary
                Jan 5 - Jan 11, 2026

                Gross Sales     $1,250.00
                Total Fees        $250.00
                Net Sales       $1,000.00
                """));
        assertEquals("1000.00", r.netSales().orElseThrow().amount().toPlainString());
        assertEquals("1250.00", r.grossSales().orElseThrow().amount().toPlainString());
        assertEquals("250.00", r.fees().orElseThrow().amount().toPlainString());
        assertEquals(LocalDate.of(2026, 1, 11), r.period().orElseThrow().endDate());
        assertTrue(SalesReport.isValid("Sales Report"));
        assertTrue(r.toJson().contains("SalesReport"));
    }

    @Test
    void everyFormOfACountryAndLanguageIsStillFound() {
        for (Country c : Country.values()) {
            for (String form : new String[] {c.code(), c.name(), c.displayName(), c.demonym().displayName()}) {
                Country first = Arrays.stream(Country.values()).filter(o -> o.code().equalsIgnoreCase(form) || o.name().equalsIgnoreCase(form)
                        || o.displayName().equalsIgnoreCase(form) || o.demonym().matches(form)).findFirst().orElse(null);
                assertEquals(first, Country.fromAny(form), form);
                assertEquals(first, Country.fromAny(" " + form.toLowerCase(java.util.Locale.ROOT) + " "), form);
            }
        }
        for (Language l : Language.values()) {
            assertEquals(Arrays.stream(Language.values()).filter(o -> o.displayName().equalsIgnoreCase(l.displayName())).findFirst(),
                    Language.fromName(l.displayName().toUpperCase(java.util.Locale.ROOT)));
        }
        assertNull(Country.fromAny("Atlantis"));
        assertTrue(Demonym.FILIPINO.matches("pinay"));
    }
}
