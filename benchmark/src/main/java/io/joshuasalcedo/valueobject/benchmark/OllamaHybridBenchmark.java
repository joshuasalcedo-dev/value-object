package io.joshuasalcedo.valueobject.benchmark;

import io.joshuasalcedo.valueobject.core.ValueObjectException;
import io.joshuasalcedo.valueobject.extract.Ocr;
import io.joshuasalcedo.valueobject.financial.BillingDocument;
import io.joshuasalcedo.valueobject.financial.Currency;
import io.joshuasalcedo.valueobject.financial.Money;
import io.joshuasalcedo.valueobject.format.Json;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Benchmarks hybrid receipt extraction:
 *   1. Deterministic fast path: in-JVM Tesseract OCR -> BillingDocument.detect(text)
 *   2. Conditional fallback: remote/local Ollama (/api/chat) when deterministic parsing
 *      returns empty, misses total, or fails the subtotal + tax ~= total invariant
 *      (or always when --mode always is passed)
 *   3. Verification gate: every Ollama field is validated back through value-object
 *      types (Currency.tryParse, Money.of, date parsing, math consistency)
 *
 * Zero extra dependencies: uses Java 25's built-in HttpClient, Base64, and value-object's Json.
 */
public final class OllamaHybridBenchmark {

    private static final String SYSTEM_PROMPT = """
            You are a precise receipt and invoice extraction engine.
            Extract fields from the provided receipt image (if attached) and OCR text hint.
            Return ONLY a single JSON object with these exact keys and no extra prose:
            {"company": string|null, "date": "YYYY-MM-DD"|null, "currency": "ISO-4217"|null, "subtotal": number|null, "tax": number|null, "total": number|null}
            Rules:
            - "total" is the final amount payable (grand total / nett total), NOT cash tendered or change.
            - Use plain numbers without currency symbols or thousands separators for subtotal, tax, and total (for example 38.90 or 60000).
            - Use ISO-8601 "YYYY-MM-DD" for "date" when readable, else null.
            - Use a 3-letter ISO-4217 code for "currency" (for example MYR, IDR, USD, PHP), else null.
            - If a field is unreadable or absent, return null. Never guess or invent values.
            """;

    private static final List<DateTimeFormatter> DATE_FORMATS = List.of(
            DateTimeFormatter.ISO_LOCAL_DATE,
            DateTimeFormatter.ofPattern("dd/MM/yyyy"),
            DateTimeFormatter.ofPattern("d/M/yyyy"),
            DateTimeFormatter.ofPattern("dd-MM-yyyy"),
            DateTimeFormatter.ofPattern("d-M-yyyy"),
            DateTimeFormatter.ofPattern("dd/MM/yy"),
            DateTimeFormatter.ofPattern("d/M/yy"),
            DateTimeFormatter.ofPattern("yyyy/MM/dd"),
            DateTimeFormatter.ofPattern("MM/dd/yyyy"),
            DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH),
            DateTimeFormatter.ofPattern("dd MMM yyyy", Locale.ENGLISH),
            DateTimeFormatter.ofPattern("d MMM yy", Locale.ENGLISH)
    );

    private OllamaHybridBenchmark() {}

    public static void main(String[] args) throws Exception {
        Config cfg = parseArgs(args);
        if (cfg.help) {
            printUsage();
            return;
        }
        if (cfg.url == null || cfg.url.isBlank()) {
            System.err.println("Error: --url (or env OLLAMA_HOST) is required.");
            printUsage();
            System.exit(1);
        }

        HttpClient http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(Math.min(15, cfg.timeoutSec)))
                .build();

        if (cfg.listModels) {
            listModels(http, cfg.url, cfg.timeoutSec);
            return;
        }

        if (cfg.model == null || cfg.model.isBlank()) {
            System.err.println("Error: --model (or env OLLAMA_MODEL) is required unless --list-models is used.");
            printUsage();
            System.exit(1);
        }

        if (!Files.isDirectory(cfg.dataDir)) {
            System.err.println("Error: data directory not found: " + cfg.dataDir.toAbsolutePath());
            System.err.println("Run: uv run --with datasets --with pillow python benchmark/fetch_datasets.py");
            System.exit(1);
        }

        Path tessdata = findTessdata();
        System.out.println("OLLAMA_URL=" + cfg.url);
        System.out.println("MODEL=" + cfg.model + (cfg.textOnly ? " (text-only)" : " (vision + OCR hint)"));
        System.out.println("MODE=" + cfg.mode + " | DATASET=" + cfg.dataset + " | LIMIT=" + (cfg.limit <= 0 ? "ALL" : cfg.limit));
        System.out.println("DATA_DIR=" + cfg.dataDir.toAbsolutePath());
        System.out.println("TESSDATA=" + tessdata);

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("ollamaUrl", cfg.url);
        report.put("model", cfg.model);
        report.put("mode", cfg.mode);
        report.put("textOnly", cfg.textOnly);
        report.put("dataset", cfg.dataset);
        report.put("limit", cfg.limit);

        List<Map<String, Object>> datasetSummaries = new ArrayList<>();
        try (Ocr ocr = Ocr.open(tessdata, "eng")) {
            if (cfg.dataset.equals("sroie") || cfg.dataset.equals("all")) {
                Path manifest = cfg.dataDir.resolve("sroie/manifest.json");
                if (Files.isRegularFile(manifest)) {
                    datasetSummaries.add(runDataset("sroie", "MYR", manifest, ocr, http, cfg));
                } else {
                    System.out.println("No SROIE manifest at " + manifest);
                }
            }
            if (cfg.dataset.equals("cord") || cfg.dataset.equals("all")) {
                Path manifest = cfg.dataDir.resolve("cord/manifest.json");
                if (Files.isRegularFile(manifest)) {
                    datasetSummaries.add(runDataset("cord", "IDR", manifest, ocr, http, cfg));
                } else {
                    System.out.println("No CORD manifest at " + manifest);
                }
            }
        }
        report.put("datasets", datasetSummaries);

        if (cfg.outFile != null) {
            Path parent = cfg.outFile.toAbsolutePath().getParent();
            if (parent != null) Files.createDirectories(parent);
            Files.writeString(cfg.outFile, Json.pretty(report) + System.lineSeparator(), StandardCharsets.UTF_8);
            System.out.println("\nWrote JSON summary to " + cfg.outFile.toAbsolutePath());
        }
    }

    @SuppressWarnings("unchecked")
    private static void listModels(HttpClient http, String baseUrl, int timeoutSec) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/api/tags"))
                .timeout(Duration.ofSeconds(Math.min(30, timeoutSec)))
                .GET()
                .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) {
            throw new IOException("GET " + baseUrl + "/api/tags returned HTTP " + resp.statusCode() + ": " + resp.body());
        }
        Map<String, Object> root = (Map<String, Object>) Json.parse(resp.body());
        List<Map<String, Object>> models = (List<Map<String, Object>>) root.get("models");
        System.out.println("Installed models on " + baseUrl + ":");
        if (models == null || models.isEmpty()) {
            System.out.println("  (none)");
            return;
        }
        for (Map<String, Object> m : models) {
            String name = str(m, "name");
            String detailsStr = "";
            if (m.get("details") instanceof Map<?, ?> details) {
                Object paramSize = details.get("parameter_size");
                Object quant = details.get("quantization_level");
                Object family = details.get("family");
                List<String> parts = new ArrayList<>();
                if (family != null && !String.valueOf(family).isBlank()) parts.add(String.valueOf(family));
                if (paramSize != null && !String.valueOf(paramSize).isBlank()) parts.add(String.valueOf(paramSize));
                if (quant != null && !String.valueOf(quant).isBlank()) parts.add(String.valueOf(quant));
                if (!parts.isEmpty()) detailsStr = " (" + String.join(", ", parts) + ")";
            }
            System.out.println("  - " + name + detailsStr);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> runDataset(
            String name,
            String defaultCurrencyCode,
            Path manifestPath,
            Ocr ocr,
            HttpClient http,
            Config cfg
    ) throws IOException {
        List<Map<String, Object>> allRows = (List<Map<String, Object>>) Json.parse(
                Files.readString(manifestPath, StandardCharsets.UTF_8));
        int count = cfg.limit <= 0 ? allRows.size() : Math.min(cfg.limit, allRows.size());
        List<Map<String, Object>> rows = allRows.subList(0, count);
        boolean hasDateAndCompany = name.equals("sroie");

        System.out.println("\n=== " + name.toUpperCase(Locale.ROOT) + " (" + count + " of " + allRows.size() + " receipts) ===");

        int gtTotalCount = 0, gtDateCount = 0, gtCompanyCount = 0;
        int detExactTotal = 0, detExactDate = 0, detCompanyMatch = 0;
        int hybExactTotal = 0, hybExactDate = 0, hybCompanyMatch = 0;
        int routedToOllama = 0, ollamaValidJson = 0, ollamaVerified = 0, ollamaErrors = 0;
        long detNanos = 0, hybNanos = 0;

        List<String> rescued = new ArrayList<>();
        List<String> stillMissed = new ArrayList<>();

        for (int i = 0; i < rows.size(); i++) {
            Map<String, Object> row = rows.get(i);
            String id = str(row, "id");
            Path img = cfg.dataDir.resolve(str(row, "image"));
            Optional<BigDecimal> gtTotal = ReceiptAccuracyBenchmark.parseAmount(str(row, "gt_total"));
            Optional<LocalDate> gtDate = hasDateAndCompany ? parseDate(str(row, "gt_date")) : Optional.empty();
            String gtCompany = hasDateAndCompany ? str(row, "gt_company").trim() : "";

            if (gtTotal.isPresent()) gtTotalCount++;
            if (gtDate.isPresent()) gtDateCount++;
            if (!gtCompany.isEmpty()) gtCompanyCount++;

            // Step 1: Deterministic fast path
            long t0 = System.nanoTime();
            String ocrText = "";
            boolean ocrOk = false;
            try {
                ocrText = ocr.text(img);
                ocrOk = !ocrText.isBlank();
            } catch (RuntimeException ignored) {
                ocrText = "";
            }
            Optional<BillingDocument> doc = ocrOk ? BillingDocument.detect(ocrText) : Optional.empty();
            long detElapsed = System.nanoTime() - t0;
            detNanos += detElapsed;

            Optional<BigDecimal> detTotal = doc.flatMap(BillingDocument::total).map(Money::amount);
            Optional<BigDecimal> detSubtotal = doc.flatMap(BillingDocument::subtotal).map(Money::amount);
            Optional<BigDecimal> detTax = doc.flatMap(BillingDocument::tax).map(Money::amount);
            Optional<LocalDate> detDate = doc.flatMap(BillingDocument::date);
            String detCompany = doc.flatMap(BillingDocument::issuer).map(p -> p.name()).orElse("");

            boolean detTotalMatch = gtTotal.isPresent() && detTotal.isPresent() && closeAmount(detTotal.get(), gtTotal.get());
            boolean detDateMatch = gtDate.isPresent() && detDate.isPresent() && detDate.get().equals(gtDate.get());
            boolean detCompMatch = !gtCompany.isEmpty() && companyMatches(detCompany, gtCompany);

            if (detTotalMatch) detExactTotal++;
            if (detDateMatch) detExactDate++;
            if (detCompMatch) detCompanyMatch++;

            // Step 2: Decide whether to route to remote Ollama
            boolean mathMismatch = detTotal.isPresent() && detSubtotal.isPresent() && detTax.isPresent()
                    && !mathConsistent(detSubtotal.get(), detTax.get(), detTotal.get());
            boolean shouldCallOllama = cfg.mode.equals("always")
                    || doc.isEmpty()
                    || detTotal.isEmpty()
                    || mathMismatch;

            Optional<BigDecimal> hybTotal = detTotal;
            Optional<LocalDate> hybDate = detDate;
            String hybCompany = detCompany;
            String routeNote = "det";
            long hybElapsed = detElapsed;

            if (shouldCallOllama) {
                routedToOllama++;
                long t1 = System.nanoTime();
                OllamaResult llm = callOllamaAndVerify(http, cfg, img, ocrText, defaultCurrencyCode);
                hybElapsed += System.nanoTime() - t1;

                if (llm.error != null) {
                    ollamaErrors++;
                    routeNote = "ollama_err";
                } else {
                    if (llm.validJson) ollamaValidJson++;
                    if (llm.verified) ollamaVerified++;
                    if (llm.total != null) hybTotal = Optional.of(llm.total.amount());
                    if (llm.date != null) hybDate = Optional.of(llm.date);
                    if (llm.company != null && !llm.company.isBlank()) hybCompany = llm.company;
                    routeNote = llm.verified ? "ollama_ok" : (llm.validJson ? "ollama_unverified" : "ollama_bad_json");
                }
            }
            hybNanos += hybElapsed;

            boolean hybTotalMatch = gtTotal.isPresent() && hybTotal.isPresent() && closeAmount(hybTotal.get(), gtTotal.get());
            boolean hybDateMatch = gtDate.isPresent() && hybDate.isPresent() && hybDate.get().equals(gtDate.get());
            boolean hybCompMatch = !gtCompany.isEmpty() && companyMatches(hybCompany, gtCompany);

            if (hybTotalMatch) hybExactTotal++;
            if (hybDateMatch) hybExactDate++;
            if (hybCompMatch) hybCompanyMatch++;

            if (gtTotal.isPresent()) {
                if (!detTotalMatch && hybTotalMatch && rescued.size() < 8) {
                    rescued.add(id + " | gt=" + gtTotal.get().toPlainString()
                            + " | det=" + detTotal.map(BigDecimal::toPlainString).orElse("none")
                            + " -> hyb=" + hybTotal.map(BigDecimal::toPlainString).orElse("none"));
                } else if (!hybTotalMatch && stillMissed.size() < 5) {
                    stillMissed.add(id + " | " + routeNote
                            + " | gt=" + gtTotal.get().toPlainString()
                            + " | det=" + detTotal.map(BigDecimal::toPlainString).orElse("none")
                            + " | hyb=" + hybTotal.map(BigDecimal::toPlainString).orElse("none"));
                }
            }

            System.out.printf(Locale.ROOT, "  [%d/%d] %s | %s | gtTotal=%s det=%s hyb=%s%n",
                    i + 1, count, id, routeNote,
                    gtTotal.map(BigDecimal::toPlainString).orElse("-"),
                    detTotal.map(BigDecimal::toPlainString).orElse("none"),
                    hybTotal.map(BigDecimal::toPlainString).orElse("none"));
        }

        double detAvgMs = (detNanos / 1_000_000.0) / Math.max(1, count);
        double hybAvgMs = (hybNanos / 1_000_000.0) / Math.max(1, count);

        System.out.println("\n--- " + name.toUpperCase(Locale.ROOT) + " SUMMARY (" + count + " receipts, mode=" + cfg.mode + ") ---");
        System.out.printf(Locale.ROOT, "  %-24s %-22s %-22s%n", "Metric", "Deterministic Only", "Hybrid (Det+Ollama)");
        System.out.printf(Locale.ROOT, "  %-24s %d/%d (%.1f%%)%-10s %d/%d (%.1f%%)%n",
                "Exact Total",
                detExactTotal, gtTotalCount, pct(detExactTotal, gtTotalCount), "",
                hybExactTotal, gtTotalCount, pct(hybExactTotal, gtTotalCount));
        if (hasDateAndCompany) {
            System.out.printf(Locale.ROOT, "  %-24s %d/%d (%.1f%%)%-10s %d/%d (%.1f%%)%n",
                    "Exact Date",
                    detExactDate, gtDateCount, pct(detExactDate, gtDateCount), "",
                    hybExactDate, gtDateCount, pct(hybExactDate, gtDateCount));
            System.out.printf(Locale.ROOT, "  %-24s %d/%d (%.1f%%)%-10s %d/%d (%.1f%%)%n",
                    "Company Match",
                    detCompanyMatch, gtCompanyCount, pct(detCompanyMatch, gtCompanyCount), "",
                    hybCompanyMatch, gtCompanyCount, pct(hybCompanyMatch, gtCompanyCount));
        }
        System.out.printf(Locale.ROOT, "  %-24s %.1f ms/img%-11s %.1f ms/img%n", "Avg Latency", detAvgMs, "", hybAvgMs);
        System.out.printf(Locale.ROOT, "  Routed to Ollama: %d/%d (%.1f%%) | Valid JSON: %d | value-object Verified: %d | Errors: %d%n",
                routedToOllama, count, pct(routedToOllama, count), ollamaValidJson, ollamaVerified, ollamaErrors);

        if (!rescued.isEmpty()) {
            System.out.println("  Sample Rescued by Ollama:");
            rescued.forEach(s -> System.out.println("    + " + s));
        }
        if (!stillMissed.isEmpty()) {
            System.out.println("  Sample Remaining Misses:");
            stillMissed.forEach(s -> System.out.println("    - " + s));
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("dataset", name);
        summary.put("count", count);
        summary.put("gtTotalCount", gtTotalCount);
        summary.put("detExactTotal", detExactTotal);
        summary.put("hybExactTotal", hybExactTotal);
        summary.put("detExactTotalPct", round1(pct(detExactTotal, gtTotalCount)));
        summary.put("hybExactTotalPct", round1(pct(hybExactTotal, gtTotalCount)));
        if (hasDateAndCompany) {
            summary.put("gtDateCount", gtDateCount);
            summary.put("detExactDate", detExactDate);
            summary.put("hybExactDate", hybExactDate);
            summary.put("gtCompanyCount", gtCompanyCount);
            summary.put("detCompanyMatch", detCompanyMatch);
            summary.put("hybCompanyMatch", hybCompanyMatch);
        }
        summary.put("routedToOllama", routedToOllama);
        summary.put("routedPct", round1(pct(routedToOllama, count)));
        summary.put("ollamaValidJson", ollamaValidJson);
        summary.put("ollamaVerified", ollamaVerified);
        summary.put("ollamaErrors", ollamaErrors);
        summary.put("detAvgMs", round1(detAvgMs));
        summary.put("hybAvgMs", round1(hybAvgMs));
        return summary;
    }

    @SuppressWarnings("unchecked")
    private static OllamaResult callOllamaAndVerify(
            HttpClient http,
            Config cfg,
            Path imagePath,
            String ocrText,
            String defaultCurrencyCode
    ) {
        try {
            String trimmedOcr = ocrText == null ? "" : ocrText.trim();
            if (trimmedOcr.length() > 4000) trimmedOcr = trimmedOcr.substring(0, 4000);
            String userPrompt = trimmedOcr.isEmpty()
                    ? "Extract the receipt fields as JSON."
                    : "Extract the receipt fields as JSON.\n\nOCR text hint (may contain errors):\n" + trimmedOcr;

            Map<String, Object> userMsg = new LinkedHashMap<>();
            userMsg.put("role", "user");
            userMsg.put("content", userPrompt);
            if (!cfg.textOnly) {
                byte[] bytes = Files.readAllBytes(imagePath);
                userMsg.put("images", List.of(Base64.getEncoder().encodeToString(bytes)));
            }

            Map<String, Object> sysMsg = new LinkedHashMap<>();
            sysMsg.put("role", "system");
            sysMsg.put("content", SYSTEM_PROMPT);

            Map<String, Object> options = new LinkedHashMap<>();
            options.put("temperature", 0);

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", cfg.model);
            body.put("stream", false);
            body.put("format", "json");
            body.put("options", options);
            body.put("messages", List.of(sysMsg, userMsg));

            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(cfg.url + "/api/chat"))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(cfg.timeoutSec))
                    .POST(HttpRequest.BodyPublishers.ofString(Json.of(body), StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() != 200) {
                return OllamaResult.error("HTTP " + resp.statusCode() + ": " + abbreviate(resp.body(), 200));
            }

            Object outer = Json.parse(resp.body());
            if (!(outer instanceof Map<?, ?> outerMap) || !(outerMap.get("message") instanceof Map<?, ?> msgMap)) {
                return OllamaResult.badJson("Missing message object");
            }
            String content = msgMap.get("content") == null ? "" : String.valueOf(msgMap.get("content"));
            String jsonText = extractJsonObject(content);
            if (jsonText == null) {
                return OllamaResult.badJson("No JSON object in content");
            }
            Object inner = Json.parse(jsonText);
            if (!(inner instanceof Map<?, ?> raw)) {
                return OllamaResult.badJson("Parsed JSON is not an object");
            }
            Map<String, Object> fields = (Map<String, Object>) raw;

            // Verification Gate via value-object types
            String rawCurrency = nullableStr(fields.get("currency"));
            Currency currency = Currency.tryParse(rawCurrency)
                    .or(() -> Currency.tryParse(defaultCurrencyCode))
                    .orElse(null);

            Money total = parseVerifiedMoney(fields.get("total"), currency);
            Money subtotal = parseVerifiedMoney(fields.get("subtotal"), currency);
            Money tax = parseVerifiedMoney(fields.get("tax"), currency);
            LocalDate date = parseDate(nullableStr(fields.get("date"))).orElse(null);
            String company = nullableStr(fields.get("company"));

            boolean mathOk = true;
            if (total != null && subtotal != null && tax != null) {
                mathOk = mathConsistent(subtotal.amount(), tax.amount(), total.amount());
            }
            boolean verified = total != null && mathOk;
            return new OllamaResult(true, verified, company, date, total, subtotal, tax, null);
        } catch (IOException | InterruptedException | RuntimeException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            return OllamaResult.error(e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    private static Money parseVerifiedMoney(Object raw, Currency currency) {
        if (raw == null || currency == null) return null;
        String text = String.valueOf(raw).trim();
        if (text.isEmpty() || text.equalsIgnoreCase("null")) return null;
        Optional<BigDecimal> parsed = ReceiptAccuracyBenchmark.parseAmount(text);
        if (parsed.isEmpty()) return null;
        try {
            return Money.of(parsed.get(), currency);
        } catch (ValueObjectException e) {
            return null;
        }
    }

    private static boolean mathConsistent(BigDecimal subtotal, BigDecimal tax, BigDecimal total) {
        BigDecimal sum = subtotal.add(tax);
        BigDecimal diff = sum.subtract(total).abs();
        BigDecimal pctTol = total.abs().multiply(new BigDecimal("0.01"));
        BigDecimal tol = pctTol.max(new BigDecimal("0.05"));
        return diff.compareTo(tol) <= 0;
    }

    private static String extractJsonObject(String content) {
        if (content == null) return null;
        String s = content.trim();
        if (s.startsWith("```")) {
            int firstNl = s.indexOf('\n');
            if (firstNl >= 0) s = s.substring(firstNl + 1);
            int endFence = s.lastIndexOf("```");
            if (endFence >= 0) s = s.substring(0, endFence);
            s = s.trim();
        }
        int start = s.indexOf('{');
        int end = s.lastIndexOf('}');
        if (start < 0 || end <= start) return null;
        return s.substring(start, end + 1);
    }

    private static boolean companyMatches(String candidate, String groundTruth) {
        String normGt = groundTruth.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ").trim();
        String normCand = candidate == null ? "" : candidate.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ").trim();
        return !normCand.isEmpty() && !normGt.isEmpty() && (normCand.contains(normGt) || normGt.contains(normCand));
    }

    private static boolean closeAmount(BigDecimal a, BigDecimal b) {
        return a.subtract(b).abs().compareTo(new BigDecimal("0.01")) <= 0;
    }

    private static Optional<LocalDate> parseDate(String raw) {
        if (raw == null || raw.isBlank()) return Optional.empty();
        String s = raw.trim().replaceAll("\\s+", " ");
        for (DateTimeFormatter fmt : DATE_FORMATS) {
            try {
                return Optional.of(LocalDate.parse(s, fmt));
            } catch (DateTimeParseException ignored) {}
        }
        return Optional.empty();
    }

    private static Path findTessdata() {
        return Ocr.findTessdata("eng")
                .or(() -> {
                    Path fallback = Path.of(System.getProperty("user.home"), ".tessdata");
                    return Files.isRegularFile(fallback.resolve("eng.traineddata")) ? Optional.of(fallback) : Optional.empty();
                })
                .orElseThrow(() -> new IllegalStateException("No eng.traineddata found (checked standard locations and ~/.tessdata)"));
    }

    private static String normalizeUrl(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String u = raw.trim();
        if (!u.startsWith("http://") && !u.startsWith("https://")) {
            u = "http://" + u;
        }
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        return u;
    }

    private static String str(Map<String, Object> row, String key) {
        Object v = row.get(key);
        return v == null ? "" : String.valueOf(v);
    }

    private static String nullableStr(Object v) {
        if (v == null) return null;
        String s = String.valueOf(v).trim();
        return (s.isEmpty() || s.equalsIgnoreCase("null")) ? null : s;
    }

    private static String abbreviate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    private static double pct(int num, int den) {
        return den == 0 ? 0.0 : (100.0 * num) / den;
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private static Config parseArgs(String[] args) {
        String url = System.getenv("OLLAMA_HOST");
        String model = System.getenv("OLLAMA_MODEL");
        String dataset = "sroie";
        int limit = 20;
        String mode = "hybrid";
        boolean textOnly = false;
        int timeoutSec = 120;
        Path dataDir = Path.of("benchmark/data");
        Path outFile = null;
        boolean listModels = false;
        boolean help = false;

        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            switch (a) {
                case "--help", "-h" -> help = true;
                case "--list-models" -> listModels = true;
                case "--text-only" -> textOnly = true;
                case "--url" -> url = requireValue(args, ++i, a);
                case "--model" -> model = requireValue(args, ++i, a);
                case "--dataset" -> dataset = requireValue(args, ++i, a).toLowerCase(Locale.ROOT);
                case "--limit" -> limit = Integer.parseInt(requireValue(args, ++i, a));
                case "--mode" -> mode = requireValue(args, ++i, a).toLowerCase(Locale.ROOT);
                case "--timeout" -> timeoutSec = Integer.parseInt(requireValue(args, ++i, a));
                case "--data" -> dataDir = Path.of(requireValue(args, ++i, a));
                case "--out" -> outFile = Path.of(requireValue(args, ++i, a));
                default -> throw new IllegalArgumentException("Unknown argument: " + a);
            }
        }
        if (!dataset.equals("sroie") && !dataset.equals("cord") && !dataset.equals("all")) {
            throw new IllegalArgumentException("--dataset must be sroie, cord, or all");
        }
        if (!mode.equals("hybrid") && !mode.equals("always")) {
            throw new IllegalArgumentException("--mode must be hybrid or always");
        }
        return new Config(normalizeUrl(url), model, dataset, limit, mode, textOnly, timeoutSec, dataDir, outFile, listModels, help);
    }

    private static String requireValue(String[] args, int idx, String flag) {
        if (idx >= args.length) throw new IllegalArgumentException("Missing value for " + flag);
        return args[idx];
    }

    private static void printUsage() {
        System.out.println("""
                Usage:
                  OllamaHybridBenchmark --url http://<host>:11434 --list-models
                  OllamaHybridBenchmark --url http://<host>:11434 --model <model> [options]

                Options:
                  --url <url>          Ollama server URL (fallback: env OLLAMA_HOST)
                  --model <name>       Model name on server (fallback: env OLLAMA_MODEL)
                  --dataset <name>     sroie | cord | all (default: sroie)
                  --limit <n>          Receipts per dataset, <= 0 for all (default: 20)
                  --mode <name>        hybrid | always (default: hybrid)
                  --text-only          Send OCR text only (no base64 image)
                  --timeout <seconds>  HTTP request timeout per receipt (default: 120)
                  --data <dir>         Dataset folder (default: benchmark/data)
                  --out <file>         Write JSON summary to file
                  --list-models        List models from GET /api/tags and exit
                  --help, -h           Show this help
                """);
    }

    private record Config(
            String url,
            String model,
            String dataset,
            int limit,
            String mode,
            boolean textOnly,
            int timeoutSec,
            Path dataDir,
            Path outFile,
            boolean listModels,
            boolean help
    ) {}

    private record OllamaResult(
            boolean validJson,
            boolean verified,
            String company,
            LocalDate date,
            Money total,
            Money subtotal,
            Money tax,
            String error
    ) {
        static OllamaResult error(String msg) {
            return new OllamaResult(false, false, null, null, null, null, null, msg);
        }
        static OllamaResult badJson(String msg) {
            return new OllamaResult(false, false, null, null, null, null, null, null);
        }
    }
}
