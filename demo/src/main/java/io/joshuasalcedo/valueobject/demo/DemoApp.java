package io.joshuasalcedo.valueobject.demo;

import atlantafx.base.controls.Message;
import atlantafx.base.controls.Spacer;
import atlantafx.base.controls.ToggleSwitch;
import atlantafx.base.theme.CupertinoDark;
import atlantafx.base.theme.CupertinoLight;
import atlantafx.base.theme.Dracula;
import atlantafx.base.theme.NordDark;
import atlantafx.base.theme.NordLight;
import atlantafx.base.theme.PrimerDark;
import atlantafx.base.theme.PrimerLight;
import atlantafx.base.theme.Styles;
import atlantafx.base.theme.Theme;
import io.joshuasalcedo.valueobject.core.Found;
import io.joshuasalcedo.valueobject.financial.Bill;
import io.joshuasalcedo.valueobject.financial.BillingDocument;
import io.joshuasalcedo.valueobject.financial.Invoice;
import io.joshuasalcedo.valueobject.financial.LineItem;
import io.joshuasalcedo.valueobject.financial.Receipt;
import io.joshuasalcedo.valueobject.format.Csv;
import io.joshuasalcedo.valueobject.format.Json;
import io.joshuasalcedo.valueobject.table.Table;
import javafx.animation.Animation;
import javafx.animation.PauseTransition;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.collections.FXCollections;
import javafx.collections.ListChangeListener;
import javafx.collections.ObservableList;
import javafx.embed.swing.SwingFXUtils;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.MenuButton;
import javafx.scene.control.MenuItem;
import javafx.scene.control.ProgressBar;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.SplitPane;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.TextArea;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.input.TransferMode;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.stage.DirectoryChooser;
import javafx.stage.FileChooser;
import javafx.stage.Stage;
import javafx.util.Duration;
import org.kordamp.ikonli.feather.Feather;
import org.kordamp.ikonli.javafx.FontIcon;

import javax.imageio.ImageIO;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Value Object Studio: open a folder of bills, invoices and receipts (images or text) and see what the library reads
 * from them, as spreadsheets (ControlsFX) and charts, in an AtlantaFX theme.
 */
public class DemoApp extends Application {

    private static final Map<String, Supplier<Theme>> THEMES = new LinkedHashMap<>();

    static {
        THEMES.put("Primer Light", PrimerLight::new);
        THEMES.put("Primer Dark", PrimerDark::new);
        THEMES.put("Nord Light", NordLight::new);
        THEMES.put("Nord Dark", NordDark::new);
        THEMES.put("Cupertino Light", CupertinoLight::new);
        THEMES.put("Cupertino Dark", CupertinoDark::new);
        THEMES.put("Dracula", Dracula::new);
    }

    private final List<Path> opened = new ArrayList<>();
    private final List<Scan.FileResult> results = new ArrayList<>();
    private final List<Scan.Value> values = new ArrayList<>();
    private final ObservableList<Scan.TableRef> found = FXCollections.observableArrayList();
    private final ObservableList<Scan.FileResult> filesRead = FXCollections.observableArrayList();
    private Path screenshots;
    private String theme = "Primer Light";

    private Stage stage;
    private final Label path = new Label("Nothing open");
    private final Label status = new Label("Open a folder, add files, or drop them here.");
    private final ProgressBar progress = new ProgressBar(0);
    private final ToggleSwitch deep = new ToggleSwitch("Subfolders");
    private final Button stop = new Button("Stop", new FontIcon(Feather.SQUARE));
    private final MenuButton export = new MenuButton("Export");
    private final VBox tiles = new VBox();
    private final TabPane tabs = new TabPane();

    public static void main(String[] args) {
        launch(args);
    }

    @Override
    public void start(Stage stage) {
        this.stage = stage;
        readArgs(getParameters().getRaw());
        deep.setSelected(true);
        Application.setUserAgentStylesheet(THEMES.get(theme).get().getUserAgentStylesheet());

        BorderPane root = new BorderPane();
        root.setTop(new VBox(header(), tiles));
        root.setCenter(tabs);
        root.setBottom(statusBar());
        tabs.getStyleClass().add(Styles.TABS_FLOATING);
        tiles.setPadding(new Insets(0, 12, 8, 12));
        showEmpty();

        root.setOnDragOver(e -> {
            if (e.getDragboard().hasFiles()) e.acceptTransferModes(TransferMode.COPY);
            e.consume();
        });
        root.setOnDragDropped(e -> {
            List<Path> dropped = e.getDragboard().getFiles().stream().map(File::toPath)
                    .filter(p -> Files.isDirectory(p) || Scan.readable(p)).toList();
            if (!dropped.isEmpty()) add(dropped);
            e.setDropCompleted(!dropped.isEmpty());
            e.consume();
        });

        Scene scene = new Scene(root, 1440, 900);
        scene.getStylesheets().add(css());
        stage.setTitle("Value Object Studio");
        stage.setScene(scene);
        stage.show();
        if (!opened.isEmpty()) open(List.copyOf(opened));
    }

    private void readArgs(List<String> args) {
        for (int i = 0; i < args.size(); i++) {
            String a = args.get(i);
            if (a.equals("--folder") && i + 1 < args.size()) opened.add(Path.of(args.get(++i)));
            else if (a.equals("--screenshots") && i + 1 < args.size()) screenshots = Path.of(args.get(++i));
            else if (a.equals("--theme") && i + 1 < args.size()) theme = args.get(++i);
            else if (!a.startsWith("--")) opened.add(Path.of(a));
        }
        if (!THEMES.containsKey(theme)) theme = "Primer Light";
    }

    // ── chrome ────────────────────────────────────────────────────────────

    private Node header() {
        Label title = new Label("Value Object Studio");
        title.getStyleClass().add(Styles.TITLE_3);
        Label subtitle = new Label("bills · invoices · receipts → sheets & charts");
        subtitle.getStyleClass().addAll(Styles.TEXT_MUTED, Styles.TEXT_SMALL);

        Button open = new Button("Open folder", new FontIcon(Feather.FOLDER));
        open.getStyleClass().add(Styles.ACCENT);
        open.setDefaultButton(true);
        open.setOnAction(e -> {
            DirectoryChooser chooser = new DirectoryChooser();
            chooser.setTitle("A folder of bills, invoices and receipts");
            File dir = chooser.showDialog(stage);
            if (dir != null) open(List.of(dir.toPath()));
        });
        Button add = new Button("Add files", new FontIcon(Feather.PLUS));
        add.getStyleClass().add(Styles.BUTTON_OUTLINED);
        add.setOnAction(e -> {
            FileChooser chooser = new FileChooser();
            chooser.setTitle("Files to read");
            chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter("PDFs, images and text",
                    Stream.of(Scan.PDFS, Scan.IMAGES, Scan.TEXTS).flatMap(Set::stream).sorted().map(x -> "*." + x).toList()));
            List<File> files = chooser.showOpenMultipleDialog(stage);
            if (files != null) add(files.stream().map(File::toPath).toList());
        });
        stop.setDisable(true);
        stop.setOnAction(e -> stopReading());
        for (Button b : List.of(open, add, stop)) b.setMinWidth(Button.USE_PREF_SIZE);
        Button reload = new Button(null, new FontIcon(Feather.REFRESH_CW));
        reload.getStyleClass().addAll(Styles.BUTTON_ICON, Styles.FLAT);
        reload.setOnAction(e -> {
            if (!opened.isEmpty()) open(List.copyOf(opened));
        });
        path.getStyleClass().addAll(Styles.TEXT_MUTED, Styles.TEXT_SMALL);

        export.setGraphic(new FontIcon(Feather.DOWNLOAD));
        export.getStyleClass().add(Styles.BUTTON_OUTLINED);
        export.setDisable(true);
        export.getItems().addAll(
                item("Documents (CSV)", "documents.csv", out -> out.write(Csv.of(documentRows()))),
                item("Line items (CSV)", "line-items.csv", out -> out.write(Csv.of(lineItemRows()))),
                item("Values found (CSV)", "values.csv", out -> out.write(Csv.of(foundRows()))),
                item("Annotations (CSV)", "annotations.csv", out -> out.write(Csv.of(annotationRows()))),
                item("Everything (JSON)", "documents.json", this::writeJson));

        ComboBox<String> themes = new ComboBox<>();
        themes.getItems().addAll(THEMES.keySet());
        themes.setValue(theme);
        themes.setOnAction(e -> {
            theme = themes.getValue();
            Application.setUserAgentStylesheet(THEMES.get(theme).get().getUserAgentStylesheet());
        });

        HBox bar = new HBox(10, new VBox(0, title, subtitle), new Spacer(16), open, add, stop, reload, deep, path, new Spacer(), export,
                new FontIcon(Feather.SUN), themes);
        bar.setAlignment(Pos.CENTER_LEFT);
        bar.setPadding(new Insets(12));
        return bar;
    }

    /** Writes what is saved, a piece at a time. */
    private interface Content {
        void to(Writer out) throws IOException;
    }

    private MenuItem item(String text, String file, Content content) {
        MenuItem m = new MenuItem(text);
        m.setOnAction(e -> save(file, content));
        return m;
    }

    /** Asks where, then writes it there. */
    private void save(String file, Content content) {
        FileChooser chooser = new FileChooser();
        chooser.setInitialFileName(file);
        File target = chooser.showSaveDialog(stage);
        if (target == null) return;
        try (Writer out = Files.newBufferedWriter(target.toPath(), StandardCharsets.UTF_8)) {
            content.to(out);
            say("Saved " + target);
        } catch (IOException | UncheckedIOException ex) {
            say("Could not save: " + ex.getMessage());
        }
    }

    /** One file after the other, so their tables are never all in memory. */
    private void writeJson(Writer out) throws IOException {
        out.write("[");
        String comma = "\n";
        for (Scan.FileResult r : results) {
            out.write(comma);
            out.write(Json.pretty(Map.of("file", r.name(), "kind", r.kind(), "document", r.document().map(d -> (Object) d).orElse(""),
                    "tables", r.tables().stream().map(Scan.TableRef::load).toList(),
                    "found", r.values().stream().map(Scan.Value::found).toList(),
                    "annotations", explore == null ? Map.of() : explore.annotationsFor(r.file()))));
            comma = ",\n";
        }
        out.write("\n]\n");
    }

    private Node statusBar() {
        progress.setPrefWidth(220);
        progress.setVisible(false);
        status.getStyleClass().add(Styles.TEXT_SMALL);
        HBox bar = new HBox(10, status, new Spacer(), progress);
        bar.setAlignment(Pos.CENTER_LEFT);
        bar.setPadding(new Insets(6, 12, 8, 12));
        return bar;
    }

    private void showEmpty() {
        Message hint = new Message("Nothing open yet",
                "Open a folder or add files (or drop them on the window). PDFs are read from their text (scanned pages with OCR), "
                        + "images (png, jpg, tiff) with OCR in the JVM, and .txt and .tsv files as they are. Each file becomes a row: a bill, invoice or receipt with its parties, "
                        + "totals and line items, its tables, and every value object in it.",
                new FontIcon(Feather.INFO));
        hint.getStyleClass().add(Styles.ACCENT);
        hint.setMaxWidth(720);
        StackPane pane = new StackPane(hint);
        pane.setPadding(new Insets(40));
        tabs.getTabs().setAll(tab("Start", Feather.HOME, pane));
        tiles.getChildren().clear();
    }

    // ── reading ───────────────────────────────────────────────────────────

    /** One request to read files; what it finds is ignored once another folder was opened. */
    private static final class Job {
        volatile boolean stopped;
    }

    private final ExecutorService reader = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "scan");
        t.setDaemon(true);
        return t;
    });
    private final List<Job> jobs = new ArrayList<>();
    private final Set<Path> known = new HashSet<>();
    private final PauseTransition refresh = new PauseTransition(Duration.millis(700));
    private Scan scan;
    private int total;
    private long rowsFound;

    /** Reads these instead of what is open. */
    private void open(List<Path> chosen) {
        stopReading();
        jobs.clear();
        opened.clear();
        known.clear();
        results.clear();
        values.clear();
        found.clear();
        filesRead.clear();
        total = 0;
        rowsFound = 0;
        shown = null;
        tabs.getTabs().clear();
        add(chosen);
    }

    /** Reads these too, after what is being read. */
    private void add(List<Path> chosen) {
        List<Path> files;
        try {
            if (scan == null) scan = new Scan();
            files = Scan.list(chosen, deep.isSelected()).stream().filter(f -> known.add(f.toAbsolutePath().normalize())).toList();
        } catch (IOException | UncheckedIOException e) {
            say("Could not read that: " + e.getMessage());
            if (screenshots != null) Platform.exit();
            return;
        }
        for (Path p : chosen) if (!opened.contains(p)) opened.add(p);
        path.setText(opened.size() <= 2 ? opened.stream().map(Path::toString).collect(Collectors.joining(", "))
                : opened.size() + " folders and files");
        if (files.isEmpty()) {
            say("No new PDF, image or text files there.");
            if (tabs.getTabs().isEmpty()) showEmpty();
            return;
        }
        total += files.size();
        if (results.isEmpty() && jobs.isEmpty()) showSheets();
        Job job = new Job();
        jobs.add(job);
        stop.setDisable(false);
        progress.setVisible(true);
        say("Reading " + files.getFirst().getFileName() + "…");
        reader.execute(() -> {
            for (Path f : files) {
                if (job.stopped) break;
                scan.read(f, new Scan.Listener() {
                    @Override
                    public void page(Path file, int page, int pages, List<Scan.TableRef> tables, List<Scan.Value> pageValues) {
                        Platform.runLater(() -> {
                            if (jobs.contains(job)) pageRead(file, page, pages, tables, pageValues);
                        });
                    }

                    @Override
                    public void file(Scan.FileResult result) {
                        Platform.runLater(() -> {
                            if (jobs.contains(job)) fileRead(result);
                        });
                    }
                }, () -> job.stopped);
            }
            Platform.runLater(() -> {
                if (jobs.remove(job) && jobs.isEmpty()) allRead();
            });
        });
    }

    /** Leaves the rest unread; what was found stays. */
    private void stopReading() {
        jobs.forEach(j -> j.stopped = true);
        stop.setDisable(true);
    }

    private void pageRead(Path file, int page, int pages, List<Scan.TableRef> tables, List<Scan.Value> pageValues) {
        for (Scan.TableRef t : tables) {
            int at = found.size() - 1;
            while (at >= 0 && found.get(at).file().equals(t.file()) && found.get(at).number() != t.number()) at--;
            if (at >= 0 && found.get(at).file().equals(t.file())) {
                rowsFound += t.height() - found.get(at).height();
                found.set(at, t);
            } else {
                rowsFound += t.height();
                found.add(t);
            }
        }
        values.addAll(pageValues);
        progress.setProgress((results.size() + (double) page / pages) / total);
        say("Reading " + file.getFileName() + ", page " + page + " of " + pages + " · file " + (results.size() + 1) + " of " + total
                + " · so far " + counts());
        refreshSoon();
    }

    private void fileRead(Scan.FileResult result) {
        results.add(result);
        filesRead.add(result);
        export.setDisable(false);
        refreshSoon();
    }

    private void allRead() {
        progress.setVisible(false);
        stop.setDisable(true);
        refresh.stop();
        refreshNow();
        long docs = results.stream().filter(r -> r.document().isPresent()).count();
        long errors = results.stream().filter(r -> !r.error().isEmpty()).count();
        String errorNote = errors > 0 ? " · " + errors + " errors (see Files tab)" : "";
        say((results.size() < total ? "Stopped. Read " + results.size() + " of " + total : "Read " + total) + " files: "
                + docs + " bills, invoices and receipts, " + counts() + errorNote + ".");
        if (screenshots == null && values.isEmpty() && !results.isEmpty()) {
            tabs.getTabs().stream().filter(t -> "Files".equals(t.getText())).findFirst()
                    .ifPresent(t -> tabs.getSelectionModel().select(t));
        }
        // what was left unread can be added again
        total = results.size();
        known.retainAll(results.stream().map(r -> r.file().toAbsolutePath().normalize()).collect(Collectors.toSet()));
        if (screenshots != null) takeScreenshots();
    }

    private String counts() {
        return found.size() + " tables (" + rowsFound + " rows), " + values.size() + " values";
    }

    private void say(String text) {
        status.setText(text);
    }

    // ── what was read ─────────────────────────────────────────────────────

    private Explore explore;
    private Sheets.Live documentSheet;
    private Sheets.Live lineItemSheet;
    private Sheets.Live foundSheet;
    private ScrollPane charts;
    private int charted;

    private void showSheets() {
        explore = screenshots != null
                ? new Explore(screenshots.resolve(".demo-annotations.json"))
                : new Explore();
        documentSheet = new Sheets.Live(
                List.of("File", "Kind", "Number", "Date", "Due / paid", "Issuer", "Customer", "Currency", "Subtotal",
                        "Tax", "Total", "Lines", "Terms / method"),
                List.of(210, 80, 130, 100, 100, 200, 200, 80, 100, 90, 110, 60, 160));
        lineItemSheet = new Sheets.Live(
                List.of("File", "Issuer", "Description", "Quantity", "Unit (Rec 20)", "Unit price", "Amount", "Currency"),
                List.of(210, 190, 340, 90, 110, 110, 110, 80));
        foundSheet = new Sheets.Live(
                List.of("File", "Page", "Line", "Type", "Value", "As printed", "Shape (regex)"),
                List.of(210, 60, 60, 140, 240, 240, 420));
        charts = new ScrollPane();
        charts.setFitToWidth(true);
        charted = -1;
        tabs.getTabs().setAll(
                tab("Search & Annotate", Feather.SEARCH, explore),
                tab("Documents", Feather.FILE_TEXT, documentSheet),
                tab("Line items", Feather.LIST, lineItemSheet),
                tab("Tables", Feather.GRID, tables()),
                tab("Values found", Feather.TAG, foundSheet),
                tab("Files", Feather.FOLDER, files()),
                tab("Analysis", Feather.BAR_CHART_2, charts));
        refresh.setOnFinished(e -> refreshNow());
        refreshNow();
    }

    /** Pages can come many a second; the sheets follow a little later, together. */
    private void refreshSoon() {
        if (refresh.getStatus() != Animation.Status.RUNNING) refresh.playFromStart();
    }

    private void refreshNow() {
        tiles.getChildren().setAll(Analysis.tiles(results, values.size()));
        if (explore != null) explore.refresh(results, values);
        documentSheet.show(documentRows());
        lineItemSheet.show(lineItemRows());
        foundSheet.show(foundRows());
        if (charted != results.size()) {
            charted = results.size();
            charts.setContent(Analysis.charts(results, false));
        }
    }

    private static Tab tab(String name, Feather icon, Node content) {
        Tab t = new Tab(name, content);
        t.setGraphic(new FontIcon(icon));
        t.setClosable(false);
        return t;
    }

    private List<List<?>> documentRows() {
        List<List<?>> rows = new ArrayList<>();
        for (Scan.FileResult r : results) {
            if (r.document().isEmpty()) continue;
            BillingDocument d = r.document().get();
            String terms = switch (d) {
                case Invoice i -> i.paymentTerms().map(Object::toString).orElse("");
                case Receipt rc -> rc.card().map(Object::toString).or(rc::paymentMethod).orElse("");
                case Bill b -> b.accountNumber().map(a -> "Account " + a).orElse("");
                default -> "";
            };
            rows.add(List.of(r.name(), r.kind(), d.number().orElse(""), d.date(), r.dueOrPaid(),
                    d.issuer().map(p -> p.name()).orElse(""), d.customer().map(p -> p.name()).orElse(""),
                    d.currency().map(c -> c.code()).orElse(""), d.subtotal(), d.tax(), d.total(), d.lineItems().size(), terms));
        }
        return rows;
    }

    private List<List<?>> lineItemRows() {
        List<List<?>> rows = new ArrayList<>();
        for (Scan.FileResult r : results) {
            r.document().ifPresent(d -> {
                for (LineItem li : d.lineItems()) {
                    rows.add(List.of(r.name(), d.issuer().map(p -> p.name()).orElse(""), li.description(),
                            li.quantity().map(q -> (Object) q.amount()), li.quantity().map(q -> q.unit().code() + " · " + q.unit().symbol()).orElse(""),
                            li.unitPrice(), li.total(), li.total().map(m -> m.currency().code()).orElse(d.currency().map(c -> c.code()).orElse(""))));
                }
            });
        }
        return rows;
    }

    private List<List<?>> annotationRows() {
        return explore == null ? List.of() : explore.annotationRows();
    }

    private List<List<?>> foundRows() {
        List<List<?>> rows = new ArrayList<>();
        for (Scan.Value v : values) {
            Found f = v.found();
            rows.add(List.of(v.file().getFileName().toString(), v.page(), v.line(), f.type().name(), String.valueOf(f.value()), f.text(), f.shape()));
        }
        return rows;
    }

    /** Every table found, listed on the left as it is found; the chosen one as a sheet on the right, to save as CSV. */
    private Node tables() {
        ListView<Scan.TableRef> list = new ListView<>(found);
        list.setPlaceholder(new Label("No tables found yet"));
        StackPane right = new StackPane(new Label("Choose a table"));
        list.getSelectionModel().selectedItemProperty().addListener((o, a, ref) -> {
            if (ref == null) return;
            Table table = ref.load();
            if (shown != null && shown.file().equals(ref.file()) && shown.number() == ref.number()) {
                shown = ref;                                 // the same table, longer: stay where the user is in it
                shownPages.setText(ref.pages() + " · " + ref.about());
                shownRows.show(new ArrayList<>(table.rows()));
                return;
            }
            shown = ref;
            List<String> headers = table.columns().stream().map(Table.Column::name).toList();
            Label about = new Label(ref.pages() + " · " + ref.about());
            shownPages = about;
            about.getStyleClass().addAll(Styles.TEXT_MUTED, Styles.TEXT_SMALL);
            Button csv = new Button("Save as CSV", new FontIcon(Feather.DOWNLOAD));
            csv.setMinWidth(Button.USE_PREF_SIZE);
            csv.setOnAction(x -> save(Scan.stem(ref.file()) + "-table-" + ref.number() + ".csv", out -> out.write(Csv.of(shown.load()))));
            HBox bar = new HBox(10, about, new Spacer(), csv);
            bar.setAlignment(Pos.CENTER_LEFT);
            bar.setPadding(new Insets(8, 12, 8, 12));
            shownRows = new Sheets.Live(headers, widths(table));
            shownRows.show(new ArrayList<>(table.rows()));
            BorderPane sheet = new BorderPane(shownRows);
            sheet.setTop(bar);
            right.getChildren().setAll(sheet);
        });
        // open on the first table; when all is read, screenshots show the biggest
        found.addListener((ListChangeListener<Scan.TableRef>) c -> {
            if (!found.isEmpty() && list.getSelectionModel().isEmpty()) Platform.runLater(() -> list.getSelectionModel().select(0));
        });
        showBiggest = () -> found.stream().max(Comparator.comparingInt(t -> t.height() * t.width())).ifPresent(t -> {
            list.getSelectionModel().select(t);
            list.scrollTo(t);
        });
        SplitPane split = new SplitPane(list, right);
        split.setDividerPositions(0.27);
        return split;
    }

    private Runnable showBiggest;
    private Scan.TableRef shown;
    private Label shownPages;
    private Sheets.Live shownRows;

    /** Each column as wide as what it holds, within reason. */
    private static List<Integer> widths(Table table) {
        return table.columns().stream().map(c -> {
            int longest = table.rows().stream().limit(200).mapToInt(r -> r.get(c.index()).length()).max().orElse(0);
            return Math.clamp(Math.max(longest, c.name().length()) * 8 + 16, 90, 420);
        }).toList();
    }

    /** Every file: what it was read as, and its text and image side by side. */
    private Node files() {
        ListView<Scan.FileResult> list = new ListView<>(filesRead);
        list.setCellFactory(v -> new ListCell<>() {
            @Override
            protected void updateItem(Scan.FileResult r, boolean empty) {
                super.updateItem(r, empty);
                if (empty || r == null) {
                    setText(null);
                    setGraphic(null);
                    return;
                }
                setText(r.name() + "  —  " + r.kind() + " · " + r.source() + " · " + r.took().toMillis() + " ms");
                setGraphic(new FontIcon(!r.error().isEmpty() ? Feather.ALERT_TRIANGLE : switch (r.source()) {
                    case "OCR" -> Feather.IMAGE;
                    case "PDF" -> Feather.FILE;
                    default -> Feather.FILE_TEXT;
                }));
            }
        });
        TextArea text = new TextArea();
        text.setEditable(false);
        text.setStyle("-fx-font-family: 'Consolas', 'JetBrains Mono', monospace; -fx-font-size: 12px;");
        ImageView image = new ImageView();
        image.setPreserveRatio(true);
        image.setFitWidth(420);
        ScrollPane imagePane = new ScrollPane(image);
        list.getSelectionModel().selectedItemProperty().addListener((o, a, r) -> {
            if (r == null) return;
            text.setText(r.error().isEmpty() ? r.text() : "Could not read: " + r.error());
            Optional<Path> picture = picture(r.file());
            image.setImage(picture.map(p -> new Image(p.toUri().toString())).orElse(null));
        });
        filesRead.addListener((ListChangeListener<Scan.FileResult>) c -> {
            if (!filesRead.isEmpty() && list.getSelectionModel().isEmpty()) Platform.runLater(() -> list.getSelectionModel().select(0));
        });
        SplitPane split = new SplitPane(list, text, imagePane);
        split.setDividerPositions(0.3, 0.68);
        return split;
    }

    /** The file itself when it is an image, else an image of the same name beside it. */
    static Optional<Path> picture(Path file) {
        if (Scan.IMAGES.contains(Scan.ext(file))) return Optional.of(file);
        for (String ext : Scan.IMAGES) {
            Path p = file.resolveSibling(Scan.stem(file) + "." + ext);
            if (Files.exists(p)) return Optional.of(p);
        }
        return Optional.empty();
    }

    // ── screenshots ───────────────────────────────────────────────────────

    /** Runs a clean 8-frame walkthrough (all real data from opened files) and saves PNGs, then quits. */
    private void takeScreenshots() {
        if (showBiggest != null) showBiggest.run();
        List<Runnable> steps = List.of(
                () -> {
                    selectTab("Search & Annotate");
                    if (explore != null) explore.setSearchText("");
                },
                () -> {
                    selectTab("Search & Annotate");
                    if (explore != null) explore.setSearchText("financial");
                },
                () -> {
                    selectTab("Search & Annotate");
                    if (explore != null) explore.demoAnnotateSelected("verified-expense", "OCR verified from receipt image");
                },
                () -> {
                    if (explore != null) explore.setSearchText("");
                    selectTab("Documents");
                },
                () -> selectTab("Line items"),
                () -> {
                    if (showBiggest != null) showBiggest.run();
                    selectTab("Tables");
                },
                () -> selectTab("Files"),
                () -> selectTab("Analysis")
        );
        List<String> names = List.of(
                "01-search-all.png",
                "02-search-financial.png",
                "03-search-annotated.png",
                "04-documents.png",
                "05-line-items.png",
                "06-tables.png",
                "07-files-ocr.png",
                "08-analysis.png"
        );
        shootStep(steps, names, 0);
    }

    private void selectTab(String name) {
        tabs.getTabs().stream().filter(t -> name.equals(t.getText())).findFirst()
                .ifPresent(t -> tabs.getSelectionModel().select(t));
    }

    private void shootStep(List<Runnable> steps, List<String> names, int i) {
        if (i >= steps.size()) {
            try {
                Files.deleteIfExists(screenshots.resolve(".demo-annotations.json"));
            } catch (IOException ignored) {}
            Platform.exit();
            return;
        }
        steps.get(i).run();
        PauseTransition settle = new PauseTransition(Duration.millis(1100));
        settle.setOnFinished(e -> {
            try {
                Files.createDirectories(screenshots);
                var image = stage.getScene().snapshot(null);
                Path out = screenshots.resolve(names.get(i));
                ImageIO.write(SwingFXUtils.fromFXImage(image, null), "png", out.toFile());
                System.out.println("Saved " + out);
            } catch (IOException ex) {
                System.err.println("Could not save a screenshot: " + ex.getMessage());
            }
            shootStep(steps, names, i + 1);
        });
        settle.play();
    }

    private static String css() {
        // ControlsFX's sheet styles look up Modena's colour names, which AtlantaFX themes do not define: map them to
        // the theme's colours, so the sheets follow whichever theme is chosen
        String css = """
                .root {
                    -fx-background: -color-bg-default;
                    -fx-control-inner-background: -color-bg-default;
                    -fx-control-inner-background-alt: -color-bg-subtle;
                    -fx-table-cell-border-color: -color-border-muted;
                    -fx-text-inner-color: -color-fg-default;
                    -fx-text-base-color: -color-fg-default;
                    -fx-selection-bar: -color-accent-subtle;
                    -fx-selection-bar-non-focused: -color-bg-subtle;
                    -fx-selection-bar-text: -color-fg-default;
                    -fx-box-border: -color-border-default;
                    -fx-body-color: -color-bg-subtle;
                }
                .spreadsheet-cell.number { -fx-alignment: center-right; }
                .spreadsheet-view .column-header { -fx-font-weight: bold; }
                .chart { -fx-padding: 4; }
                """;
        return "data:text/css;base64," + java.util.Base64.getEncoder().encodeToString(css.getBytes(StandardCharsets.UTF_8));
    }
}
