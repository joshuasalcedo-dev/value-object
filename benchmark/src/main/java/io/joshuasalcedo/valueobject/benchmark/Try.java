package io.joshuasalcedo.valueobject.benchmark;

import io.joshuasalcedo.valueobject.core.ValueObjectException;
import io.joshuasalcedo.valueobject.extract.Ocr;
import io.joshuasalcedo.valueobject.extract.Pdf;
import io.joshuasalcedo.valueobject.financial.BillingDocument;
import io.joshuasalcedo.valueobject.financial.ReconciledDocument;
import io.joshuasalcedo.valueobject.financial.Reconciliation;
import io.joshuasalcedo.valueobject.format.Csv;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Reads your own documents: a PDF, an image, a text file, or a folder of them. Says which add up, and writes the CSV files.
 * Everything stays on this machine.
 *
 * <pre>{@code just try path/to/folder}</pre>
 */
public final class Try {

    private Try() {}

    public static void main(String[] args) throws IOException {
        // from the environment, where a path with spaces needs no quotes
        String in = args.length > 0 ? args[0] : System.getenv("VALUE_OBJECT_INPUT");
        String out = args.length > 1 ? args[1] : System.getenv("VALUE_OBJECT_OUTPUT");
        if (in == null || out == null) throw new IllegalArgumentException("<file or folder> <output folder>");
        Path input = Path.of(in);
        Path output = Path.of(out);
        if (!Files.exists(input)) {
            System.out.println("Nothing at " + input.toAbsolutePath());
            System.exit(1);
        }
        List<Path> files;
        try (Stream<Path> all = Files.walk(input)) {
            files = all.filter(Files::isRegularFile).filter(f -> kind(f) != null).sorted().toList();
        }
        List<ReconciledDocument> batch = new ArrayList<>();
        Ocr ocr = ocr();
        try {
            for (Path file : files) {
                String name = input.equals(file) ? String.valueOf(file.getFileName()) : input.relativize(file).toString();
                ReconciledDocument read = read(name, file, ocr);
                batch.add(read);
                System.out.printf("%-9s  %-14s  %s%s%n", read.reconciliation().status(),
                        read.document().flatMap(BillingDocument::total).map(m -> m.amount().toPlainString()).orElse("-"), name,
                        read.reconciliation().diff().map(d -> "  (off by " + d.amount().toPlainString() + ")").orElse(""));
            }
        } finally {
            if (ocr != null) ocr.close();
        }
        Csv.export(batch, output);
        Map<Reconciliation.Status, Integer> count = new TreeMap<>();
        for (ReconciledDocument d : batch) count.merge(d.reconciliation().status(), 1, Integer::sum);
        System.out.println("\n" + batch.size() + " documents: " + count + "\nsummary.csv, rows.csv and needs_review.csv are in " + output.toAbsolutePath());
        if (ocr == null) System.out.println("Scans and images were not read: run \"just ocr-data\" first.");
    }

    private static ReconciledDocument read(String name, Path file, @Nullable Ocr ocr) throws IOException {
        try {
            return switch (String.valueOf(kind(file))) {
                case "pdf" -> {
                    ReconciledDocument read = Pdf.reconcile(file, ocr);
                    yield new ReconciledDocument(name, read.document(), read.reconciliation());
                }
                case "txt" -> ReconciledDocument.read(name, Files.readString(file));
                default -> ReconciledDocument.read(name, ocr == null ? "" : ocr.text(file));
            };
        } catch (ValueObjectException | java.nio.charset.MalformedInputException e) {
            System.out.println("Not readable: " + name + " (" + e.getMessage() + ")");
            return ReconciledDocument.read(name, "");
        }
    }

    private static @Nullable String kind(Path file) {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        String end = name.substring(name.lastIndexOf('.') + 1);
        return List.of("pdf", "txt", "png", "jpg", "jpeg", "tif", "tiff").contains(end) ? end : null;
    }

    private static @Nullable Ocr ocr() {
        try {
            return Ocr.open(ReceiptAccuracyBenchmark.findTessdata(), "eng");
        } catch (IllegalStateException | ValueObjectException e) {
            return null;
        }
    }
}
