package io.joshuasalcedo.valueobject.benchmark;

import io.joshuasalcedo.valueobject.contact.Party;
import io.joshuasalcedo.valueobject.extract.Ocr;
import io.joshuasalcedo.valueobject.financial.BillingDocument;
import io.joshuasalcedo.valueobject.financial.Currency;
import io.joshuasalcedo.valueobject.financial.Money;
import io.joshuasalcedo.valueobject.financial.ReconciledDocument;
import io.joshuasalcedo.valueobject.format.Json;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Four columns on the same receipts, scored by the same code: value-object 2.0.0, this version, an LLM alone, and this version with
 * an LLM asked only about the receipts it could not verify itself.
 *
 * <pre>
 * read    dataDir out.json                                  OCR and parse every receipt with the library on the class path
 * compare dataDir baseline.json current.json answers.json llm-alone.json   gate the LLM's answers and print the table
 * </pre>
 *
 * <p>Nothing here looks at a label before {@code compare} scores: which receipts go to the LLM, and which answers are
 * accepted, is decided from the receipt alone, as it would be in use.
 */
public final class HybridBenchmark {

    private HybridBenchmark() {}

    public static void main(String[] args) throws IOException {
        if (args.length == 3 && args[0].equals("read")) read(Path.of(args[1]), Path.of(args[2]));
        else if (args.length == 6 && args[0].equals("compare")) compare(Path.of(args[1]), Path.of(args[2]), Path.of(args[3]), Path.of(args[4]), Path.of(args[5]));
        else throw new IllegalArgumentException("read <dataDir> <out.json> | compare <dataDir> <baseline> <current> <answers> <llm-alone>");
    }

    // ── read ──────────────────────────────────────────────────────────────

    private static void read(Path data, Path out) throws IOException {
        List<Map<String, Object>> receipts = new ArrayList<>();
        try (Ocr ocr = Ocr.open(ReceiptAccuracyBenchmark.findTessdata(), "eng")) {
            for (Map<String, Object> row : rows(data)) {
                long start = System.nanoTime();
                String text;
                try {
                    text = ocr.text(data.resolve(string(row, "image")));
                } catch (RuntimeException e) {
                    text = "";
                }
                Optional<BillingDocument> doc = text.isBlank() ? Optional.empty() : BillingDocument.tryParse(text);
                String status = status(text);
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("id", row.get("id"));
                r.put("image", row.get("image"));
                r.put("status", status);
                r.put("total", doc.flatMap(BillingDocument::total).map(m -> m.amount().toPlainString()).orElse(null));
                r.put("date", doc.flatMap(BillingDocument::date).map(LocalDate::toString).orElse(null));
                r.put("company", doc.flatMap(BillingDocument::issuer).map(Party::name).orElse(null));
                // asked only when the library itself can tell that it needs help
                r.put("route", !status.equals("VERIFIED") || r.get("date") == null || r.get("company") == null);
                r.put("millis", (System.nanoTime() - start) / 1_000_000);
                receipts.add(r);
            }
        }
        Files.createDirectories(out.toAbsolutePath().getParent());
        Files.writeString(out, Json.pretty(receipts));
        System.out.printf("%d receipts, %d verified, %d to ask about: %s%n", receipts.size(),
                receipts.stream().filter(r -> r.get("status").equals("VERIFIED")).count(),
                receipts.stream().filter(r -> r.get("route").equals(true)).count(), out);
    }

    /** What the library's own arithmetic says; 2.0.0 has none. */
    private static String status(String text) {
        try {
            return Verify.status(text);
        } catch (LinkageError e) {
            return "NONE";
        }
    }

    private static final class Verify {
        static String status(String text) {
            return ReconciledDocument.read("receipt", text).reconciliation().status().name();
        }
    }

    // ── the gate ──────────────────────────────────────────────────────────

    /** An answer after the gate: verified, or the reasons a person should look. */
    record Gated(boolean verified, Object total, boolean corrected, List<String> reasons) {}

    /**
     * Checks an LLM's answer with value-object: a real currency; a total that is what the receipt prints, as value-object
     * reads it ({@code 16.000} is not 16); and amounts that add up to it. Where the LLM's number is not what it copied from
     * the receipt, but what it copied adds up, value-object's reading of the copy is the total.
     */
    static Gated gate(Map<String, Object> a) {
        List<String> why = new ArrayList<>();
        String currency = string(a, "currency");
        if (currency.isBlank() || Currency.tryParse(currency).isEmpty()) why.add("no currency");
        Optional<BigDecimal> said = number(a.get("total"));
        Optional<BigDecimal> total = printed(a, "total_printed");
        if (said.isEmpty() || total.isEmpty()) {
            why.add("no total");
            return new Gated(false, a.get("total"), false, why);
        }
        List<BigDecimal> sums = sums(a);
        boolean addsUp = sums.stream().anyMatch(s -> equal(s, total.get()));
        boolean same = equal(said.get(), total.get());
        if (!same && !addsUp) {
            why.add("reads " + said.get().toPlainString() + " but the receipt prints \"" + string(a, "total_printed") + "\"");
        }
        if (sums.isEmpty()) why.add("nothing printed to check the total against");
        else if (!addsUp) {
            why.add("does not add up: " + total.get().toPlainString() + ", its parts come to " + sums.getFirst().toPlainString());
        }
        boolean corrected = !same && addsUp;
        return new Gated(why.isEmpty(), corrected ? total.get() : said.get(), corrected, why);
    }

    /** What the total should be: the cash less the change; the subtotal, or the lines, with what is added and taken off. */
    private static List<BigDecimal> sums(Map<String, Object> a) {
        List<BigDecimal> out = new ArrayList<>();
        Optional<BigDecimal> cash = printed(a, "cash_printed");
        Optional<BigDecimal> change = printed(a, "change_printed");
        if (cash.isPresent() && change.isPresent()) out.add(cash.get().subtract(change.get().abs()));
        BigDecimal extra = printed(a, "service_printed").orElse(BigDecimal.ZERO)
                .subtract(printed(a, "discount_printed").orElse(BigDecimal.ZERO).abs())
                .add(printed(a, "rounding_printed").orElse(BigDecimal.ZERO));
        BigDecimal tax = printed(a, "tax_printed").orElse(BigDecimal.ZERO);
        List<BigDecimal> bases = new ArrayList<>();
        printed(a, "subtotal_printed").ifPresent(bases::add);
        if (a.get("line_amounts_printed") instanceof List<?> lines && lines.size() > 1) {
            List<Optional<BigDecimal>> amounts = lines.stream().map(l -> amount(String.valueOf(l))).toList();
            if (amounts.stream().allMatch(Optional::isPresent)) {
                bases.add(amounts.stream().map(Optional::get).reduce(BigDecimal.ZERO, BigDecimal::add));
            }
        }
        for (BigDecimal base : bases) {
            out.add(base.add(extra).add(tax));
            out.add(base.add(extra));                        // prices that include the tax
        }
        return out;
    }

    private static Optional<BigDecimal> printed(Map<String, Object> a, String field) {
        return amount(string(a, field));
    }

    /** An amount as printed, read by value-object as it reads one on a receipt. */
    static Optional<BigDecimal> amount(String printed) {
        if (printed.chars().noneMatch(Character::isDigit)) return Optional.empty();
        boolean negative = printed.contains("-") || printed.contains("(");
        return BillingDocument.tryParse("RECEIPT\nTOTAL   " + printed.replaceAll("[-()]", "").strip() + "\n")
                .flatMap(BillingDocument::total).map(Money::amount).map(v -> negative ? v.negate() : v);
    }

    // ── compare ───────────────────────────────────────────────────────────

    /** How one column did on one dataset. */
    private static final class Tally {
        int total, totals, date, dates, company, companies, accepted, acceptedWrong;
        final List<String> misses = new ArrayList<>();

        void score(Map<String, Object> label, Object total, Object date, Object company, boolean accept, String note) {
            Optional<BigDecimal> want = ReceiptAccuracyBenchmark.parseAmount(string(label, "gt_total"));
            if (want.isPresent()) {
                totals++;
                Optional<BigDecimal> got = number(total);
                boolean right = got.isPresent() && equal(got.get(), want.get());
                if (right) this.total++;
                else misses.add(label.get("id") + ": label " + want.get().toPlainString() + ", got " + total + (note.isEmpty() ? "" : " [" + note + "]"));
                if (accept) {
                    accepted++;
                    if (!right) acceptedWrong++;
                }
            }
            Optional<LocalDate> wantDate = ReceiptAccuracyBenchmark.parseDate(string(label, "gt_date"));
            if (wantDate.isPresent()) {
                dates++;
                if (date != null && wantDate.get().toString().equals(date.toString())) this.date++;
            }
            String wantCompany = words(string(label, "gt_company"));
            if (!wantCompany.isEmpty()) {
                companies++;
                String got = words(company == null ? "" : company.toString());
                if (!got.isEmpty() && (got.contains(wantCompany) || wantCompany.contains(got))) this.company++;
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static void compare(Path data, Path baselineFile, Path currentFile, Path answersFile, Path aloneFile) throws IOException {
        Map<String, Map<String, Object>> baseline = byId(baselineFile);
        Map<String, Map<String, Object>> current = byId(currentFile);
        Map<String, Object> run = (Map<String, Object>) Json.parse(Files.readString(answersFile));
        Map<String, Object> answers = (Map<String, Object>) run.get("answers");
        // claude_batch.py's answers for every receipt, taken as they are: no Java, no gate
        Map<String, Object> aloneRun = Files.exists(aloneFile) ? (Map<String, Object>) Json.parse(Files.readString(aloneFile)) : Map.of();
        Map<String, Object> alone = (Map<String, Object>) aloneRun.getOrDefault("results", Map.of());
        Map<String, Map<String, Integer>> flags = new LinkedHashMap<>();

        for (String dataset : List.of("sroie", "cord")) {
            Tally[] columns = {new Tally(), new Tally(), new Tally(), new Tally()};
            int receipts = 0;
            int routed = 0;
            int asAnswered = 0;
            int corrected = 0;
            for (Map<String, Object> label : rows(data)) {
                String id = string(label, "id");
                if (!id.startsWith(dataset)) continue;
                receipts++;
                Map<String, Object> b = baseline.get(id);
                Map<String, Object> c = current.get(id);
                columns[0].score(label, b.get("total"), b.get("date"), b.get("company"), false, "");
                Map<String, Object> only = alone.get(id) instanceof Map<?, ?> m && m.get("fields") instanceof Map<?, ?> f ? (Map<String, Object>) f : Map.of();
                columns[3].score(label, only.get("total"), only.get("date"), only.get("company"), false, "");
                boolean own = "VERIFIED".equals(c.get("status"));
                columns[1].score(label, c.get("total"), c.get("date"), c.get("company"), own, string(c, "status"));
                if (!Boolean.TRUE.equals(c.get("route"))) {
                    columns[2].score(label, c.get("total"), c.get("date"), c.get("company"), own, "Java, " + c.get("status"));
                    continue;
                }
                routed++;
                Map<String, Object> a = answers.get(id) instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
                if (a == null) {
                    columns[2].score(label, c.get("total"), c.get("date"), c.get("company"), false, "no answer from the LLM");
                    continue;
                }
                Gated g = gate(a);
                for (String why : g.reasons()) {
                    flags.computeIfAbsent(dataset, k -> new LinkedHashMap<>()).merge(why.replaceAll("^(reads|does not add up).*", "$1"), 1, Integer::sum);
                }
                if (g.corrected()) corrected++;
                Optional<BigDecimal> want = ReceiptAccuracyBenchmark.parseAmount(string(label, "gt_total"));
                if (g.corrected() && want.isPresent() && !number(a.get("total")).filter(v -> equal(v, want.get())).isPresent()) asAnswered++;
                columns[2].score(label, g.total(), a.get("date"), a.get("company"), g.verified(),
                        g.verified() ? "LLM, VERIFIED" : "LLM, flagged: " + String.join("; ", g.reasons()));
            }
            print(dataset, receipts, routed, columns, !alone.isEmpty());
            System.out.println("Corrected by the gate: " + corrected + ", of which the LLM's own number was wrong: " + asAnswered);
            System.out.println("Gate flags: " + flags.getOrDefault(dataset, Map.of()));
            System.out.println("Hybrid total misses:");
            columns[2].misses.forEach(m -> System.out.println("  - " + m));
        }
        System.out.println("\nLLM run: " + run.get("provider") + ", " + run.get("model") + ", " + run.get("asked") + " asked, "
                + answers.size() + " answered, " + run.get("tokens_in") + " tokens in, " + run.get("tokens_out") + " out, "
                + run.get("seconds") + " s, $" + run.get("cost_usd"));
        if (!alone.isEmpty()) System.out.println("LLM only: " + aloneRun.get("model") + ", " + alone.size() + " asked, $" + aloneRun.get("cost_usd"));
    }

    private static void print(String dataset, int receipts, int routed, Tally[] c, boolean alone) {
        System.out.printf("%n### %s (%d receipts)%n%n| | v2.0.0 Java | v2.0.1 Java | LLM only | Hybrid |%n|---|---:|---:|---:|---:|%n", dataset.toUpperCase(Locale.ROOT), receipts);
        line("Exact `total`", c[0].total, c[1].total, alone ? c[3].total : -1, c[2].total, c[0].totals);
        if (c[0].dates > 0) line("Exact `date`", c[0].date, c[1].date, alone ? c[3].date : -1, c[2].date, c[0].dates);
        if (c[0].companies > 0) line("`company`", c[0].company, c[1].company, alone ? c[3].company : -1, c[2].company, c[0].companies);
        System.out.printf("| Total verified by arithmetic | n/a | %d / %d | n/a | %d / %d |%n", c[1].accepted, c[1].totals, c[2].accepted, c[2].totals);
        System.out.printf("| Verified, but wrong | n/a | %d | n/a | %d |%n", c[1].acceptedWrong, c[2].acceptedWrong);
        System.out.printf("| Sent to the LLM | 0 | 0 | all | %d / %d (%.0f%%) |%n", routed, receipts, 100.0 * routed / receipts);
    }

    private static void line(String name, int a, int b, int alone, int c, int of) {
        System.out.printf("| %s | %d / %d | %d / %d | %s | %d / %d |%n", name, a, of, b, of, alone < 0 ? "not run" : alone + " / " + of, c, of);
    }

    // ── small things ──────────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> rows(Path data) throws IOException {
        List<Map<String, Object>> out = new ArrayList<>();
        for (String set : List.of("sroie", "cord")) {
            out.addAll((List<Map<String, Object>>) Json.parse(Files.readString(data.resolve(set + "/manifest.json"))));
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Map<String, Object>> byId(Path file) throws IOException {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        for (Map<String, Object> r : (List<Map<String, Object>>) Json.parse(Files.readString(file))) out.put(string(r, "id"), r);
        return out;
    }

    private static String string(Map<String, Object> m, String key) {
        Object v = m.get(key);
        return v == null ? "" : v.toString();
    }

    private static Optional<BigDecimal> number(Object v) {
        try {
            return v == null ? Optional.empty() : Optional.of(new BigDecimal(v.toString()));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    private static boolean equal(BigDecimal a, BigDecimal b) {
        return a.subtract(b).abs().compareTo(new BigDecimal("0.01")) <= 0;
    }

    private static String words(String s) {
        return s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ").strip();
    }
}
