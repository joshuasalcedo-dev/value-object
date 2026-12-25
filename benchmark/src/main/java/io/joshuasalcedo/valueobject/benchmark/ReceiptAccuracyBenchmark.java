package io.joshuasalcedo.valueobject.benchmark;

import io.joshuasalcedo.valueobject.core.Found;
import io.joshuasalcedo.valueobject.core.ValueObject;
import io.joshuasalcedo.valueobject.extract.Ocr;
import io.joshuasalcedo.valueobject.financial.BillingDocument;
import io.joshuasalcedo.valueobject.financial.Money;
import io.joshuasalcedo.valueobject.format.Json;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Evaluates unmodified io.joshuasalcedo:value-object against public receipt datasets
 * (CORD-v2 test split and, when present, SROIE test split) in two modes:
 *   Mode A: Ground-truth text -> BillingDocument.detect / ValueObject.scan (isolates parser accuracy)
 *   Mode B: Real receipt image -> in-JVM Tesseract OCR -> BillingDocument.detect (end-to-end)
 *
 * Separates OCR misses (total digits absent from OCR output) from parser misses.
 */
public final class ReceiptAccuracyBenchmark {

    private static final Pattern NUMBER_TOKEN = Pattern.compile("\\d[\\d.,]*\\d|\\d");
    private static final List<DateTimeFormatter> DATE_FORMATS = List.of(
            DateTimeFormatter.ofPattern("dd/MM/yyyy"),
            DateTimeFormatter.ofPattern("d/M/yyyy"),
            DateTimeFormatter.ofPattern("dd-MM-yyyy"),
            DateTimeFormatter.ofPattern("d-M-yyyy"),
            DateTimeFormatter.ofPattern("dd/MM/yy"),
            DateTimeFormatter.ofPattern("d/M/yy"),
            DateTimeFormatter.ofPattern("yyyy-MM-dd"),
            DateTimeFormatter.ofPattern("yyyy/MM/dd"),
            DateTimeFormatter.ofPattern("MM/dd/yyyy"),
            DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH),
            DateTimeFormatter.ofPattern("dd MMM yyyy", Locale.ENGLISH),
            DateTimeFormatter.ofPattern("d MMM yy", Locale.ENGLISH)
    );

    private ReceiptAccuracyBenchmark() {}

    public static void main(String[] args) throws IOException {
        Path dataDir = args.length > 0 ? Path.of(args[0]) : Path.of("benchmark/data");
        Path tessdata = findTessdata();
        System.out.println("DATA_DIR=" + dataDir.toAbsolutePath());
        System.out.println("TESSDATA=" + tessdata);

        try (Ocr ocr = Ocr.open(tessdata, "eng")) {
            Path cordManifest = dataDir.resolve("cord/manifest.json");
            if (Files.isRegularFile(cordManifest)) {
                runCord(dataDir, cordManifest, ocr);
            } else {
                System.out.println("No CORD manifest at " + cordManifest);
            }

            Path sroieManifest = dataDir.resolve("sroie/manifest.json");
            if (Files.isRegularFile(sroieManifest)) {
                runSroie(dataDir, sroieManifest, ocr);
            } else {
                System.out.println("No SROIE manifest at " + sroieManifest);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static void runCord(Path dataDir, Path manifestPath, Ocr ocr) throws IOException {
        List<Map<String, Object>> rows = (List<Map<String, Object>>) Json.parse(Files.readString(manifestPath, StandardCharsets.UTF_8));
        System.out.println("\n=== CORD-v2 TEST SPLIT (" + rows.size() + " real receipts) ===");

        int gtTotalCount = 0;
        int modeADetected = 0, modeAExact = 0, modeAScanAny = 0;
        long modeANanos = 0;

        int modeBOcrOk = 0, modeBDetected = 0, modeBExact = 0, modeBScanAny = 0;
        int ocrMiss = 0, parserWrong = 0, parserNoDoc = 0;
        long modeBNanos = 0;

        List<String> modeAFails = new ArrayList<>();
        List<String> modeBFails = new ArrayList<>();

        for (Map<String, Object> row : rows) {
            String id = str(row, "id");
            String gtText = str(row, "gt_text");
            Path img = dataDir.resolve(str(row, "image"));
            Optional<BigDecimal> gtTotal = parseAmount(str(row, "gt_total"));
            if (gtTotal.isPresent()) gtTotalCount++;

            // Mode A: Ground-truth text -> parser only
            long t0 = System.nanoTime();
            Optional<BillingDocument> docA = BillingDocument.detect(gtText);
            List<Found> scanA = ValueObject.scan(gtText);
            modeANanos += System.nanoTime() - t0;

            if (docA.isPresent()) modeADetected++;
            if (gtTotal.isPresent()) {
                BigDecimal expected = gtTotal.get();
                Optional<BigDecimal> got = docA.flatMap(BillingDocument::total).map(Money::amount);
                if (got.isPresent() && closeAmount(got.get(), expected)) {
                    modeAExact++;
                } else if (modeAFails.size() < 5) {
                    modeAFails.add(id + " | gt=" + expected + " | doc=" + (docA.isPresent() ? "yes" : "no")
                            + " | got=" + got.map(BigDecimal::toPlainString).orElse("none"));
                }
                if (amountAppearsInScan(scanA, gtText, expected)) {
                    modeAScanAny++;
                }
            }

            // Mode B: Real image -> in-JVM Tesseract OCR -> parser
            long t1 = System.nanoTime();
            String ocrText = "";
            boolean ok = false;
            try {
                ocrText = ocr.text(img);
                ok = !ocrText.isBlank();
            } catch (RuntimeException e) {
                ocrText = "";
            }
            Optional<BillingDocument> docB = ok ? BillingDocument.detect(ocrText) : Optional.empty();
            List<Found> scanB = ok ? ValueObject.scan(ocrText) : List.of();
            modeBNanos += System.nanoTime() - t1;

            if (ok) modeBOcrOk++;
            if (docB.isPresent()) modeBDetected++;
            if (gtTotal.isPresent()) {
                BigDecimal expected = gtTotal.get();
                Optional<BigDecimal> got = docB.flatMap(BillingDocument::total).map(Money::amount);
                boolean inOcr = amountInText(ocrText, expected);
                if (got.isPresent() && closeAmount(got.get(), expected)) {
                    modeBExact++;
                } else {
                    String cat;
                    if (!inOcr) {
                        ocrMiss++;
                        cat = "OCR_MISS";
                    } else if (docB.isEmpty()) {
                        parserNoDoc++;
                        cat = "PARSER_MISS_NO_DOC";
                    } else {
                        parserWrong++;
                        cat = "PARSER_MISS_DETECTED_WRONG";
                    }
                    if (modeBFails.size() < 5) {
                        modeBFails.add(id + " | " + cat + " | gt=" + expected
                                + " | got=" + got.map(BigDecimal::toPlainString).orElse("none"));
                    }
                }
                if (amountAppearsInScan(scanB, ocrText, expected)) {
                    modeBScanAny++;
                }
            }
        }

        int n = rows.size();
        System.out.printf(Locale.ROOT, "Mode A (GT text -> parser):   docs=%d/%d (%.1f%%), exactTotal=%d/%d (%.1f%%), valueInScanOrMoney=%d/%d (%.1f%%), avg=%.2f ms/doc%n",
                modeADetected, n, pct(modeADetected, n),
                modeAExact, gtTotalCount, pct(modeAExact, gtTotalCount),
                modeAScanAny, gtTotalCount, pct(modeAScanAny, gtTotalCount),
                (modeANanos / 1_000_000.0) / Math.max(1, n));
        System.out.printf(Locale.ROOT, "Mode B (Image -> OCR -> parse): ocrOk=%d/%d (%.1f%%), docs=%d/%d (%.1f%%), exactTotal=%d/%d (%.1f%%), valueInScanOrMoney=%d/%d (%.1f%%), avg=%.1f ms/img%n",
                modeBOcrOk, n, pct(modeBOcrOk, n),
                modeBDetected, n, pct(modeBDetected, n),
                modeBExact, gtTotalCount, pct(modeBExact, gtTotalCount),
                modeBScanAny, gtTotalCount, pct(modeBScanAny, gtTotalCount),
                (modeBNanos / 1_000_000.0) / Math.max(1, n));
        System.out.printf(Locale.ROOT, "Mode B Total Miss Breakdown (of %d misses): OCR_MISS=%d, PARSER_MISS_DETECTED_WRONG=%d, PARSER_MISS_NO_DOC=%d%n",
                (ocrMiss + parserWrong + parserNoDoc), ocrMiss, parserWrong, parserNoDoc);
        System.out.println("Sample Mode A misses:");
        modeAFails.forEach(s -> System.out.println("  - " + s));
        System.out.println("Sample Mode B misses:");
        modeBFails.forEach(s -> System.out.println("  - " + s));
    }

    @SuppressWarnings("unchecked")
    private static void runSroie(Path dataDir, Path manifestPath, Ocr ocr) throws IOException {
        List<Map<String, Object>> rows = (List<Map<String, Object>>) Json.parse(Files.readString(manifestPath, StandardCharsets.UTF_8));
        System.out.println("\n=== SROIE TEST SPLIT (" + rows.size() + " real receipts) ===");

        int gtTotalCount = 0, gtDateCount = 0, gtCompanyCount = 0;
        int ocrOk = 0, docsDetected = 0;
        int exactTotal = 0, totalOcrMiss = 0, totalParserWrong = 0, totalParserNoDoc = 0;
        int exactDate = 0, dateOcrMiss = 0;
        int companyMatch = 0;
        long nanos = 0;
        List<String> fails = new ArrayList<>();

        for (Map<String, Object> row : rows) {
            String id = str(row, "id");
            Path img = dataDir.resolve(str(row, "image"));
            Optional<BigDecimal> gtTotal = parseAmount(str(row, "gt_total"));
            Optional<LocalDate> gtDate = parseDate(str(row, "gt_date"));
            String gtCompany = str(row, "gt_company").trim();

            if (gtTotal.isPresent()) gtTotalCount++;
            if (gtDate.isPresent()) gtDateCount++;
            if (!gtCompany.isEmpty()) gtCompanyCount++;

            long t0 = System.nanoTime();
            String text = "";
            boolean ok = false;
            try {
                text = ocr.text(img);
                ok = !text.isBlank();
            } catch (RuntimeException e) {
                text = "";
            }
            Optional<BillingDocument> doc = ok ? BillingDocument.detect(text) : Optional.empty();
            nanos += System.nanoTime() - t0;

            if (ok) ocrOk++;
            if (doc.isPresent()) docsDetected++;

            if (gtTotal.isPresent()) {
                BigDecimal expected = gtTotal.get();
                Optional<BigDecimal> got = doc.flatMap(BillingDocument::total).map(Money::amount);
                if (got.isPresent() && closeAmount(got.get(), expected)) {
                    exactTotal++;
                } else {
                    String cat;
                    if (!amountInText(text, expected)) {
                        totalOcrMiss++;
                        cat = "OCR_MISS";
                    } else if (doc.isEmpty()) {
                        totalParserNoDoc++;
                        cat = "PARSER_MISS_NO_DOC";
                    } else {
                        totalParserWrong++;
                        cat = "PARSER_MISS_DETECTED_WRONG";
                    }
                    if (fails.size() < 5) {
                        fails.add(id + " | " + cat + " | gtTotal=" + expected
                                + " | got=" + got.map(BigDecimal::toPlainString).orElse("none"));
                    }
                }
            }

            if (gtDate.isPresent()) {
                LocalDate expected = gtDate.get();
                Optional<LocalDate> gotDate = doc.flatMap(BillingDocument::date);
                if (gotDate.isPresent() && gotDate.get().equals(expected)) {
                    exactDate++;
                } else {
                    String lower = text;
                    boolean rawPresent = lower.contains(str(row, "gt_date").trim());
                    if (!rawPresent) dateOcrMiss++;
                }
            }

            if (!gtCompany.isEmpty()) {
                String normGt = gtCompany.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ").trim();
                String normIssuer = doc.flatMap(BillingDocument::issuer)
                        .map(p -> p.name().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ").trim())
                        .orElse("");
                if (!normIssuer.isEmpty() && (normIssuer.contains(normGt) || normGt.contains(normIssuer))) {
                    companyMatch++;
                }
            }
        }

        int n = rows.size();
        System.out.printf(Locale.ROOT, "Mode B (Image -> OCR -> parse): ocrOk=%d/%d (%.1f%%), docs=%d/%d (%.1f%%), avg=%.1f ms/img%n",
                ocrOk, n, pct(ocrOk, n), docsDetected, n, pct(docsDetected, n), (nanos / 1_000_000.0) / Math.max(1, n));
        System.out.printf(Locale.ROOT, "  Exact Total:   %d/%d (%.1f%%) | OCR_MISS=%d, PARSER_WRONG=%d, PARSER_NO_DOC=%d%n",
                exactTotal, gtTotalCount, pct(exactTotal, gtTotalCount), totalOcrMiss, totalParserWrong, totalParserNoDoc);
        System.out.printf(Locale.ROOT, "  Exact Date:    %d/%d (%.1f%%) | RawDateNotInOcr=%d%n",
                exactDate, gtDateCount, pct(exactDate, gtDateCount), dateOcrMiss);
        System.out.printf(Locale.ROOT, "  Company Match: %d/%d (%.1f%%)%n",
                companyMatch, gtCompanyCount, pct(companyMatch, gtCompanyCount));
        System.out.println("Sample SROIE total misses:");
        fails.forEach(s -> System.out.println("  - " + s));
    }

    static Path findTessdata() {
        return Ocr.findTessdata("eng")
                .or(() -> {
                    Path fallback = Path.of(System.getProperty("user.home"), ".tessdata");
                    return Files.isRegularFile(fallback.resolve("eng.traineddata")) ? Optional.of(fallback) : Optional.empty();
                })
                .orElseThrow(() -> new IllegalStateException("No eng.traineddata found (checked standard locations and ~/.tessdata)"));
    }

    private static String str(Map<String, Object> row, String key) {
        Object v = row.get(key);
        return v == null ? "" : String.valueOf(v);
    }

    /** Parses receipt amounts across US/PH ("1,234.50") and Indonesian/EU ("15,000", "15.000") conventions. */
    static Optional<BigDecimal> parseAmount(String raw) {
        if (raw == null || raw.isBlank()) return Optional.empty();
        // the point of "Rp. 91,000" is not part of the number
        String cleaned = raw.replaceAll("[^0-9.,]", "").replaceAll("^[.,]+|[.,]+$", "");
        if (cleaned.isEmpty()) return Optional.empty();
        int lastDot = cleaned.lastIndexOf('.');
        int lastComma = cleaned.lastIndexOf(',');
        try {
            if (lastDot >= 0 && lastComma >= 0) {
                if (lastDot > lastComma) {
                    return Optional.of(new BigDecimal(cleaned.replace(",", "")));
                } else {
                    return Optional.of(new BigDecimal(cleaned.replace(".", "").replace(",", ".")));
                }
            }
            if (lastComma >= 0) {
                int digitsAfter = cleaned.length() - lastComma - 1;
                if (digitsAfter == 3 && cleaned.indexOf(',') == lastComma || cleaned.chars().filter(c -> c == ',').count() > 1) {
                    return Optional.of(new BigDecimal(cleaned.replace(",", "")));
                }
                return Optional.of(new BigDecimal(cleaned.replace(",", ".")));
            }
            if (lastDot >= 0) {
                int digitsAfter = cleaned.length() - lastDot - 1;
                long dots = cleaned.chars().filter(c -> c == '.').count();
                if (dots > 1 || (digitsAfter == 3 && cleaned.replace(".", "").length() >= 4)) {
                    return Optional.of(new BigDecimal(cleaned.replace(".", "")));
                }
            }
            return Optional.of(new BigDecimal(cleaned));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    private static boolean closeAmount(BigDecimal a, BigDecimal b) {
        return a.subtract(b).abs().compareTo(new BigDecimal("0.01")) <= 0;
    }

    private static boolean amountInText(String text, BigDecimal expected) {
        if (text == null || text.isBlank()) return false;
        Matcher m = NUMBER_TOKEN.matcher(text);
        while (m.find()) {
            Optional<BigDecimal> cand = parseAmount(m.group());
            if (cand.isPresent() && closeAmount(cand.get(), expected)) return true;
        }
        return false;
    }

    private static boolean amountAppearsInScan(List<Found> found, String text, BigDecimal expected) {
        for (Found f : found) {
            if (f.value() instanceof Money m && closeAmount(m.amount(), expected)) return true;
            if (parseAmount(f.text()).map(b -> closeAmount(b, expected)).orElse(false)) return true;
        }
        return amountInText(text, expected);
    }

    static Optional<LocalDate> parseDate(String raw) {
        if (raw == null || raw.isBlank()) return Optional.empty();
        String s = raw.trim().replaceAll("\\s+", " ");
        for (DateTimeFormatter fmt : DATE_FORMATS) {
            try {
                return Optional.of(LocalDate.parse(s, fmt));
            } catch (DateTimeParseException ignored) {}
        }
        return Optional.empty();
    }

    private static double pct(int num, int den) {
        return den == 0 ? 0.0 : (100.0 * num) / den;
    }
}
