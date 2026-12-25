package io.joshuasalcedo.valueobject.financial;

import io.joshuasalcedo.valueobject.contact.Party;
import io.joshuasalcedo.valueobject.core.ValueObjectException;
import io.joshuasalcedo.valueobject.table.Table;
import io.joshuasalcedo.valueobject.temporal.DateRange;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * A document of a batch: where it came from, what was read, and whether it adds up. {@code Csv.summary},
 * {@code Csv.rows} and {@code Csv.needsReview} export a list of them.
 *
 * @param source         its name in the batch, such as its file name
 * @param document       what was read; empty when it is no bill, invoice, receipt or sales report
 * @param reconciliation whether it adds up
 * @author JoshuaSalcedo
 * @since 2.0.1
 */
public record ReconciledDocument(String source, Optional<BillingDocument> document, Reconciliation reconciliation) {

    /**
     * Makes one; a null document is empty.
     *
     * @throws ValueObjectException if it has no source or no reconciliation
     */
    public ReconciledDocument {
        if (source == null || source.isBlank()) throw new ValueObjectException("A document of a batch needs a source");
        if (reconciliation == null) throw new ValueObjectException("A document of a batch needs its reconciliation");
        document = document == null ? Optional.empty() : document;
    }

    /**
     * Reads and checks a document's text.
     *
     * @param source its name in the batch
     * @param text   its text
     * @return what was read, and whether it adds up; never fails on what the text holds
     */
    public static ReconciledDocument read(String source, String text) {
        return read(source, text, List.of());
    }

    /**
     * Reads and checks a document's text, with tables read apart from it.
     *
     * @param source its name in the batch
     * @param text   its text
     * @param tables its tables; when empty, those found in its text
     * @return what was read, and whether it adds up; never fails on what the text holds
     */
    public static ReconciledDocument read(String source, String text, List<Table> tables) {
        Optional<BillingDocument> document = BillingDocument.tryParse(text);
        return new ReconciledDocument(source, document, document
                .map(d -> Reconciliation.of(d, tables.isEmpty() ? d.tables() : tables, Reconciliation.CENT))
                .orElseGet(Reconciliation::unparsed));
    }

    /** {@return the period it covers: a report's or a bill's, else the day it is dated} */
    public Optional<DateRange> period() {
        return document.flatMap(d -> switch (d) {
            case SalesReport r -> r.period();
            case Bill b when b.billingPeriod().isPresent() -> b.billingPeriod();
            default -> d.date().map(day -> DateRange.of(day, day));
        });
    }

    /**
     * Finds the documents of a batch that cover what another one does: reports and bills of one issuer for the same
     * period, and invoices and receipts of one issuer with the same number, or the same day and total. Two whose other
     * labelled words differ (another cashier, another branch) are not the same.
     *
     * @param batch the documents
     * @return for each document that has any, by its source, the sources of the others
     */
    public static Map<String, List<String>> duplicates(List<ReconciledDocument> batch) {
        Map<String, List<ReconciledDocument>> alike = new java.util.LinkedHashMap<>();
        for (ReconciledDocument d : batch) d.key().ifPresent(k -> alike.computeIfAbsent(k, x -> new ArrayList<>()).add(d));
        Map<String, List<String>> out = new java.util.LinkedHashMap<>();
        for (List<ReconciledDocument> group : alike.values()) {
            for (ReconciledDocument d : group) {
                List<String> others = group.stream().filter(o -> o != d && d.sameWords(o)).map(ReconciledDocument::source).toList();
                if (!others.isEmpty()) out.put(d.source(), others);
            }
        }
        return out;
    }

    private Optional<String> key() {
        if (document.isEmpty()) return Optional.empty();
        BillingDocument d = document.get();
        String issuer = d.issuer().map(Party::name).orElse("").toLowerCase(java.util.Locale.ROOT);
        if (d instanceof SalesReport || d instanceof Bill) return period().map(p -> issuer + "|" + p);
        if (d.number().isPresent()) return Optional.of(issuer + "|#" + d.number().get());
        return period().flatMap(p -> d.total().map(t -> issuer + "|" + p + "|" + t));
    }

    private boolean sameWords(ReconciledDocument other) {
        Map<String, String> a = words();
        Map<String, String> b = other.words();
        return a.entrySet().stream().allMatch(e -> !b.containsKey(e.getKey()) || b.get(e.getKey()).equals(e.getValue()));
    }

    /** What its labels say in words, with a colon or without ({@code "Cashier   Ana"}); no numbers, dates or amounts. */
    private Map<String, String> words() {
        Map<String, String> out = new java.util.HashMap<>();
        BillingDocument d = document.orElseThrow();
        d.metadata().forEach((k, v) -> {
            if (v instanceof String s) word(k, s, out);
        });
        d.text().lines().filter(l -> !l.isBlank()).limit(15).map(l -> l.strip().split("\\s{2,}|:\\s+")).filter(c -> c.length == 2)
                .forEach(c -> word(c[0], c[1], out));
        return out;
    }

    private static void word(String label, String value, Map<String, String> out) {
        if (value.isBlank() || value.chars().anyMatch(Character::isDigit)) return;
        out.putIfAbsent(BillingDocumentReader.normalize(label), value.strip().toLowerCase(java.util.Locale.ROOT));
    }
}
