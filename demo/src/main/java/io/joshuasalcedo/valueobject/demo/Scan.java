package io.joshuasalcedo.valueobject.demo;

import io.joshuasalcedo.valueobject.core.Found;
import io.joshuasalcedo.valueobject.core.ValueObject;
import io.joshuasalcedo.valueobject.extract.Ocr;
import io.joshuasalcedo.valueobject.extract.Pdf;
import io.joshuasalcedo.valueobject.financial.Bill;
import io.joshuasalcedo.valueobject.financial.BillingDocument;
import io.joshuasalcedo.valueobject.financial.Invoice;
import io.joshuasalcedo.valueobject.financial.Receipt;
import io.joshuasalcedo.valueobject.format.Json;
import io.joshuasalcedo.valueobject.table.Layout;
import io.joshuasalcedo.valueobject.table.Table;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Reads files: images through OCR (Tesseract in the JVM), PDFs page by page (scanned pages through OCR, several at the
 * same time), text files as they are. It tells a {@link Listener} what each page held as soon as it is read, and keeps
 * the pages' text and tables on disk, in a folder that is deleted when the program ends.
 */
final class Scan {

    static final Set<String> IMAGES = Set.of("png", "jpg", "jpeg", "tif", "tiff", "bmp");
    static final Set<String> TEXTS = Set.of("txt", "tsv", "text");
    static final Set<String> PDFS = Set.of("pdf");

    /** Pages read with OCR at the same time: half the processors, so the computer stays usable. */
    private static final int WORKERS = Math.clamp(Runtime.getRuntime().availableProcessors() / 2, 1, 6);

    /** Told what was read, on the thread that reads, in page order. */
    interface Listener {

        /** A page was read; a file that is not a PDF is one page. A table that goes on from the page before comes again, longer. */
        void page(Path file, int page, int pages, List<TableRef> tables, List<Value> values);

        /** A file was read to its end, or failed. */
        void file(FileResult result);
    }

    /**
     * A table that was found, with its rows on disk.
     *
     * @param file     the file it is in
     * @param number   which of the file's tables it is, from 1
     * @param page     its first page, from 1
     * @param lastPage its last page: a table can go on over several
     * @param about    its columns and what they hold: "Item, Price (MONEY)"
     * @param saved    where its rows are, page by page
     */
    record TableRef(Path file, int number, int page, int lastPage, int height, int width, String about, List<Path> saved) {

        /** Every page's part of it, as one table. */
        Table load() {
            Table whole = null;
            for (Path part : saved) {
                Table t = Json.read(read(part), Table.class);
                whole = whole == null ? t : whole.continuedBy(t).orElseThrow();
            }
            return whole;
        }

        String pages() {
            return page == lastPage ? "Page " + page : "Pages " + page + "–" + lastPage;
        }

        /** This table with one page more; {@code tail} is its part on the page before. */
        Optional<TableRef> with(Table tail, Table next, Path part) {
            return tail.continuedBy(next).map(both -> {
                List<Path> all = new ArrayList<>(saved);
                all.add(part);
                return new TableRef(file, number, page, next.page(), height + both.height() - tail.height(), width, about, List.copyOf(all));
            });
        }

        @Override
        public String toString() {
            return file.getFileName() + " · table " + number + " (" + height + " × " + width + ")";
        }
    }

    /** A value object that was found, with its page and its line on that page, both from 1. */
    record Value(Path file, int page, int line, Found found) {}

    /**
     * What one file held.
     *
     * @param file     the file
     * @param source   how it was read: "OCR", "PDF" or "Text"
     * @param saved    where its text is (laid out as on the page, for images and PDFs)
     * @param document the bill, invoice or receipt it is, if it is one
     * @param tables   the tables in it
     * @param values   every value object in its text
     * @param error    why it could not be read, or ""
     * @param took     how long it took
     */
    record FileResult(Path file, String source, Path saved, Optional<BillingDocument> document, List<TableRef> tables,
                      List<Value> values, String error, Duration took) {

        String text() {
            return read(saved);
        }

        String name() {
            return file.getFileName().toString();
        }

        String kind() {
            return document.map(FileResult::kindOf).orElse(error.isEmpty() ? "Other" : "Error");
        }

        static String kindOf(BillingDocument d) {
            return switch (d) {
                case Receipt r -> "Receipt";
                case Invoice i -> "Invoice";
                case Bill b -> "Bill";
                default -> "Document";
            };
        }

        /** A receipt's paid-on day; an invoice's or bill's due day. */
        Optional<LocalDate> dueOrPaid() {
            return document.flatMap(d -> switch (d) {
                case Receipt r -> r.paidOn();
                case Invoice i -> i.dueDate();
                case Bill b -> b.dueDate();
                default -> Optional.empty();
            });
        }
    }

    private final Path store;
    private final Ocr[] ocrs = new Ocr[WORKERS];
    private int saved;

    Scan() throws IOException {
        store = Files.createTempDirectory("value-object-studio-");
        Runtime.getRuntime().addShutdownHook(new Thread(this::deleteStore));
    }

    /**
     * @param chosen files, and folders to look in
     * @param deep   whether to look in subfolders too
     * @return the files that can be read, in name order for a folder; when a folder has a document both as an image and
     *         as text (the same name), the text is taken and the image skipped
     */
    static List<Path> list(List<Path> chosen, boolean deep) throws IOException {
        List<Path> out = new ArrayList<>();
        for (Path path : chosen) {
            if (!Files.isDirectory(path)) {
                if (readable(path)) out.add(path);
                continue;
            }
            Map<Path, Path> byStem = new LinkedHashMap<>();
            try (Stream<Path> s = deep ? Files.walk(path) : Files.list(path)) {
                s.filter(Files::isRegularFile).filter(Scan::readable).sorted()
                        .forEach(f -> byStem.merge(f.resolveSibling(stem(f)), f, (a, b) -> rank(b) < rank(a) ? b : a));
            }
            out.addAll(byStem.values());
        }
        return out;
    }

    static boolean readable(Path file) {
        String e = ext(file);
        return IMAGES.contains(e) || TEXTS.contains(e) || PDFS.contains(e);
    }

    /**
     * Reads one file.
     *
     * @param file     the file
     * @param listener told of every page, then of the file
     * @param stopped  asked between pages; once true, the rest of the file is left
     */
    void read(Path file, Listener listener, BooleanSupplier stopped) {
        String source = IMAGES.contains(ext(file)) ? "OCR" : PDFS.contains(ext(file)) ? "PDF" : "Text";
        long start = System.nanoTime();
        Path textFile = store.resolve(++saved + ".txt");
        List<TableRef> tables = new ArrayList<>();
        List<Value> values = new ArrayList<>();
        Optional<BillingDocument> document = Optional.empty();
        String error = "";
        try {
            Files.createFile(textFile);
            Table[] tail = new Table[1];                     // the last table with a header, which may go on
            int[] open = new int[1];                         // where it is in the list
            PageReader keep = (page, pages) -> {
                List<TableRef> pageTables = new ArrayList<>();
                Table before = tail[0];
                boolean goesOn = before != null && before.page() == page.number() - 1;
                for (Table t : page.tables()) {
                    Path json = store.resolve(++saved + ".json");
                    Files.writeString(json, Json.of(t));
                    String about = t.columns().stream().map(Table.Column::toString).collect(Collectors.joining(", "));
                    TableRef ref = new TableRef(file, tables.size() + 1, page.number(), page.number(), t.height(), t.width(), about, List.of(json));
                    Optional<TableRef> longer = goesOn ? tables.get(open[0]).with(before, t, json) : Optional.empty();
                    if (longer.isPresent()) {
                        ref = longer.get();
                        tables.set(open[0], ref);
                        goesOn = false;
                    } else {
                        tables.add(ref);
                    }
                    pageTables.add(ref);
                    if (t.hasHeader()) {
                        tail[0] = t;
                        open[0] = ref.number() - 1;
                    }
                }
                List<Value> pageValues = ValueObject.scan(page.text()).stream()
                        .map(f -> new Value(file, page.number(), f.line(page.text()) + 1, f)).toList();
                Files.writeString(textFile, (page.number() == 1 ? "" : "\n\f\n") + page.text(), StandardOpenOption.APPEND);
                values.addAll(pageValues);
                listener.page(file, page.number(), pages, pageTables, pageValues);
            };
            switch (source) {
                case "OCR" -> keep.read(textPage(ocr(0).orElseGet(Ocr::english).text(file)), 1);
                case "PDF" -> readPdf(file, keep, stopped);
                default -> keep.read(textPage(Layout.text(Files.readString(file, StandardCharsets.UTF_8))), 1);
            }
            document = BillingDocument.detect(read(textFile));
        } catch (CancellationException e) {
            error = "Stopped";
        } catch (RuntimeException | IOException | LinkageError e) {
            error = String.valueOf(e.getMessage());
        }
        listener.file(new FileResult(file, source, textFile, document, List.copyOf(tables), List.copyOf(values), error,
                Duration.ofNanos(System.nanoTime() - start)));
    }

    private interface PageReader {
        void read(Pdf.Page page, int pages) throws IOException;
    }

    private static Pdf.Page textPage(String text) {
        return new Pdf.Page(1, text, ValueObject.tables(text), false);
    }

    /** Reads the pages with several workers, and hands them on in order. */
    private void readPdf(Path file, PageReader keep, BooleanSupplier stopped) throws IOException {
        int pages;
        try (Pdf.Document pdf = Pdf.open(file)) {
            pages = pdf.pages();
        }
        List<CompletableFuture<Pdf.Page>> read = new ArrayList<>();
        for (int i = 0; i < pages; i++) read.add(new CompletableFuture<>());
        AtomicInteger next = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(Math.clamp(pages, 1, WORKERS), r -> {
            Thread t = new Thread(r, "pages");
            t.setDaemon(true);
            return t;
        });
        try {
            for (int w = 0; w < Math.min(pages, WORKERS); w++) {
                int worker = w;
                pool.execute(() -> {
                    Throwable end = new CancellationException();
                    try (Pdf.Document pdf = Pdf.open(file)) {
                        Ocr ocr = ocr(worker).orElse(null);
                        for (int i; !stopped.getAsBoolean() && (i = next.getAndIncrement()) < pages; ) {
                            try {
                                read.get(i).complete(pdf.page(i + 1, ocr));
                            } catch (RuntimeException | Error e) {
                                read.get(i).completeExceptionally(e);
                            }
                        }
                        if (!stopped.getAsBoolean()) return;
                    } catch (RuntimeException | Error e) {
                        end = e;
                    }
                    // nobody waits for a page that no one will read
                    for (CompletableFuture<Pdf.Page> page : read) page.completeExceptionally(end);
                });
            }
            for (int i = 0; i < pages; i++) {
                keep.read(await(read.get(i)), pages);
            }
        } finally {
            next.set(pages);
            pool.close();
        }
    }

    private static Pdf.Page await(CompletableFuture<Pdf.Page> page) {
        try {
            return page.join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof RuntimeException cause) throw cause;
            if (e.getCause() instanceof Error cause) throw cause;
            throw e;
        }
    }

    /** A worker's own OCR, opened when it is first needed; none when this machine has no language data. */
    private Optional<Ocr> ocr(int worker) {
        if (ocrs[worker] == null && Ocr.findTessdata("eng").isPresent()) ocrs[worker] = Ocr.english();
        return Optional.ofNullable(ocrs[worker]);
    }

    private static String read(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void deleteStore() {
        try (Stream<Path> files = Files.walk(store)) {
            for (Path p : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        } catch (IOException e) {
            System.err.println("Could not delete " + store + ": " + e.getMessage());
        }
    }

    /** Text first, then a PDF, then an image: the cheapest faithful copy of a document wins. */
    private static int rank(Path p) {
        String e = ext(p);
        return TEXTS.contains(e) ? 0 : PDFS.contains(e) ? 1 : 2;
    }

    static String ext(Path p) {
        String n = p.getFileName().toString();
        int dot = n.lastIndexOf('.');
        return dot < 0 ? "" : n.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    static String stem(Path p) {
        String n = p.getFileName().toString();
        int dot = n.lastIndexOf('.');
        return dot < 0 ? n : n.substring(0, dot);
    }
}
