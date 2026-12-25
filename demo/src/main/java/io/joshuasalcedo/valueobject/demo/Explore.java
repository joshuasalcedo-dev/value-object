package io.joshuasalcedo.valueobject.demo;

import atlantafx.base.controls.Spacer;
import atlantafx.base.theme.Styles;
import io.joshuasalcedo.valueobject.core.Found;
import io.joshuasalcedo.valueobject.format.Json;
import javafx.application.Platform;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.SplitPane;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import org.kordamp.ikonli.feather.Feather;
import org.kordamp.ikonli.javafx.FontIcon;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Search any scanned folder by real-world concept (email, money, phone, date, country, financial, contact, etc.)
 * or raw text, inspect the surrounding lines and image preview, and attach persistent local tags and notes.
 */
final class Explore extends BorderPane {

    private static final int MAX_TEXT_HITS = 200;
    private static final int CONTEXT_RADIUS = 4;
    private static final String ALL_CONCEPTS = "__ALL__";
    private static final String ANNOTATED_ONLY = "__ANNOTATED__";

    /** High-level category aliases so searching e.g. "financial" finds MONEY, IBAN, TAX_ID, etc. */
    private static final Map<String, Set<String>> CONCEPT_ALIASES = Map.ofEntries(
            Map.entry("contact", Set.of("EMAIL", "PHONE_NUMBER", "ADDRESS", "FULL_NAME", "PARTY", "LINK", "TELEGRAM_ACCOUNT")),
            Map.entry("person", Set.of("FULL_NAME", "PARTY", "USERNAME", "DISPLAY_NAME", "GENDER", "DATE_OF_BIRTH")),
            Map.entry("financial", Set.of("MONEY", "CURRENCY", "FIAT_CURRENCY", "CRYPTO_COIN", "CRYPTO_CURRENCY_ADDRESS",
                    "IBAN", "BIC", "CARD_NUMBER", "MASKED_CARD", "CARD_BRAND", "PAYMENT_TERMS", "PERCENTAGE", "TAX_ID")),
            Map.entry("finance", Set.of("MONEY", "CURRENCY", "FIAT_CURRENCY", "IBAN", "BIC", "CARD_NUMBER", "MASKED_CARD", "TAX_ID")),
            Map.entry("price", Set.of("MONEY", "PERCENTAGE")),
            Map.entry("amount", Set.of("MONEY", "QUANTITY", "PERCENTAGE")),
            Map.entry("payment", Set.of("MONEY", "IBAN", "BIC", "CARD_NUMBER", "MASKED_CARD", "CARD_BRAND", "PAYMENT_TERMS")),
            Map.entry("bank", Set.of("IBAN", "BIC", "CARD_NUMBER", "MASKED_CARD", "CARD_BRAND")),
            Map.entry("crypto", Set.of("CRYPTO_COIN", "CRYPTO_CURRENCY_ADDRESS")),
            Map.entry("geo", Set.of("COUNTRY", "CONTINENT", "COORDINATES", "POSTAL_CODE", "ADDRESS", "LANGUAGE", "DEMONYM")),
            Map.entry("location", Set.of("COUNTRY", "CONTINENT", "COORDINATES", "POSTAL_CODE", "ADDRESS")),
            Map.entry("place", Set.of("COUNTRY", "CONTINENT", "COORDINATES", "POSTAL_CODE", "ADDRESS")),
            Map.entry("time", Set.of("CALENDAR_DATE", "DATE_OF_BIRTH", "DATE_RANGE", "DATE_TIME_WITH_ZONE",
                    "TIME", "TIME_ZONE", "TIMESTAMP", "DURATION_NANO", "MERIDIEM", "RECURRENCE_INTERVAL")),
            Map.entry("date", Set.of("CALENDAR_DATE", "DATE_OF_BIRTH", "DATE_RANGE", "DATE_TIME_WITH_ZONE", "TIMESTAMP")),
            Map.entry("when", Set.of("CALENDAR_DATE", "DATE_OF_BIRTH", "DATE_RANGE", "DATE_TIME_WITH_ZONE", "TIME", "TIMESTAMP")),
            Map.entry("network", Set.of("DOMAIN_NAME", "IP_ADDRESS", "IPV4_ADDRESS", "IPV6_ADDRESS", "MAC_ADDRESS", "PORT", "LINK")),
            Map.entry("web", Set.of("DOMAIN_NAME", "LINK", "EMAIL", "IP_ADDRESS", "IPV4_ADDRESS", "IPV6_ADDRESS")),
            Map.entry("server", Set.of("IP_ADDRESS", "IPV4_ADDRESS", "IPV6_ADDRESS", "DOMAIN_NAME", "PORT", "MAC_ADDRESS")),
            Map.entry("url", Set.of("LINK", "DOMAIN_NAME")),
            Map.entry("id", Set.of("UNIQUE_ID", "GTIN", "TAX_ID", "SLUG", "USERNAME", "DISPLAY_NAME", "JWT_TOKEN")),
            Map.entry("identity", Set.of("FULL_NAME", "USERNAME", "DISPLAY_NAME", "EMAIL", "TAX_ID", "UNIQUE_ID", "JWT_TOKEN", "GENDER")),
            Map.entry("security", Set.of("JWT_TOKEN", "HASHED_PASSWORD", "CARD_NUMBER", "MASKED_CARD")),
            Map.entry("measure", Set.of("QUANTITY", "DISTANCE", "WEIGHT", "FILE_SIZE", "UNIT_OF_MEASURE", "DISTANCE_UNIT", "WEIGHT_UNIT", "DATA_UNIT")),
            Map.entry("size", Set.of("FILE_SIZE", "DISTANCE", "WEIGHT", "QUANTITY")),
            Map.entry("unit", Set.of("UNIT_OF_MEASURE", "DISTANCE_UNIT", "WEIGHT_UNIT", "DATA_UNIT", "QUANTITY"))
    );

    record Annotation(String tag, String note) {
        boolean isEmpty() {
            return (tag == null || tag.isBlank()) && (note == null || note.isBlank());
        }
    }

    record Hit(String key, Path file, int page, int line, String concept, String value, String rawText, String snippet) {}

    private record ConceptOption(String id, String label, int count) {
        @Override
        public String toString() {
            return label + " (" + count + ")";
        }
    }

    private final Path annotationFile;
    private final Map<String, Annotation> annotations = new LinkedHashMap<>();
    private final List<Scan.FileResult> files = new ArrayList<>();
    private final Map<Path, Scan.FileResult> fileIndex = new HashMap<>();
    private final Map<Path, String[]> filePages = new HashMap<>();
    private final List<Hit> conceptHits = new ArrayList<>();
    private final Map<String, Hit> hitsByKey = new LinkedHashMap<>();

    private final TextField search = new TextField();
    private final CheckBox annotatedOnly = new CheckBox("Annotated only");
    private final Label countLabel = new Label("Showing 0 of 0");
    private final ObservableList<ConceptOption> conceptOptions = FXCollections.observableArrayList();
    private final ListView<ConceptOption> conceptList = new ListView<>(conceptOptions);
    private final ObservableList<Hit> matchItems = FXCollections.observableArrayList();
    private final ListView<Hit> matchList = new ListView<>(matchItems);

    private final Label inspectTitle = new Label("Select a match to inspect");
    private final Label inspectMeta = new Label("");
    private final TextArea contextArea = new TextArea();
    private final ImageView imagePreview = new ImageView();
    private final ScrollPane imageScroll = new ScrollPane(imagePreview);
    private final TextField tagField = new TextField();
    private final TextArea noteArea = new TextArea();
    private final Button saveBtn = new Button("Save annotation", new FontIcon(Feather.SAVE));
    private final Button clearBtn = new Button("Clear");
    private final Label savedStatus = new Label("");

    private String selectedConcept = ALL_CONCEPTS;
    private Hit currentHit;
    private boolean updatingConcepts;

    Explore() {
        this(defaultAnnotationPath());
    }

    Explore(Path annotationFile) {
        this.annotationFile = annotationFile;
        annotations.putAll(loadAnnotations(annotationFile));
        setTop(buildSearchBar());
        setCenter(buildSplitPane());
        rebuildConceptList();
        applyFilter();
    }

    static Path defaultAnnotationPath() {
        return Path.of(System.getProperty("user.home"), ".value-object-studio", "annotations.json");
    }

    private Node buildSearchBar() {
        search.setPromptText("Search concept (email, money, phone, date, country, financial, contact…) or any text, file, tag");
        HBox.setHgrow(search, Priority.ALWAYS);
        search.textProperty().addListener((o, a, b) -> applyFilter());

        Button clearSearch = new Button("Clear", new FontIcon(Feather.X));
        clearSearch.getStyleClass().add(Styles.BUTTON_OUTLINED);
        clearSearch.setMinWidth(Button.USE_PREF_SIZE);
        clearSearch.setOnAction(e -> {
            search.clear();
            annotatedOnly.setSelected(false);
            selectedConcept = ALL_CONCEPTS;
            selectConceptInList(ALL_CONCEPTS);
            applyFilter();
        });

        annotatedOnly.selectedProperty().addListener((o, a, b) -> applyFilter());
        countLabel.getStyleClass().addAll(Styles.TEXT_MUTED, Styles.TEXT_SMALL);
        countLabel.setMinWidth(Button.USE_PREF_SIZE);

        HBox bar = new HBox(10, new FontIcon(Feather.SEARCH), search, clearSearch, annotatedOnly, new Spacer(8), countLabel);
        bar.setAlignment(Pos.CENTER_LEFT);
        bar.setPadding(new Insets(10, 12, 8, 12));
        return bar;
    }

    private Node buildSplitPane() {
        conceptList.setPlaceholder(new Label("No concepts yet"));
        conceptList.getSelectionModel().selectedItemProperty().addListener((o, a, opt) -> {
            if (updatingConcepts || opt == null) return;
            selectedConcept = opt.id();
            applyFilter();
        });

        matchList.setPlaceholder(new Label("No matches. Try another concept or open a folder."));
        matchList.setCellFactory(v -> new ListCell<>() {
            @Override
            protected void updateItem(Hit hit, boolean empty) {
                super.updateItem(hit, empty);
                if (empty || hit == null) {
                    setText(null);
                    setGraphic(null);
                    return;
                }
                Annotation ann = annotations.get(hit.key());
                Label badge = new Label(hit.concept());
                badge.getStyleClass().addAll(Styles.TEXT_SMALL);
                badge.setStyle("-fx-font-weight: bold;");
                Label val = new Label(hit.value().length() > 80 ? hit.value().substring(0, 80) + "…" : hit.value());
                val.setWrapText(false);
                HBox top = new HBox(8, badge, val);
                if (ann != null && ann.tag() != null && !ann.tag().isBlank()) {
                    Label tag = new Label("[" + ann.tag() + "]");
                    tag.getStyleClass().addAll(Styles.TEXT_SMALL, Styles.ACCENT);
                    top.getChildren().add(tag);
                }
                top.setAlignment(Pos.CENTER_LEFT);
                Label meta = new Label(hit.file().getFileName() + " · p." + hit.page() + ":" + hit.line());
                meta.getStyleClass().addAll(Styles.TEXT_MUTED, Styles.TEXT_SMALL);
                VBox box = new VBox(2, top, meta);
                setGraphic(box);
                setText(null);
            }
        });
        matchList.getSelectionModel().selectedItemProperty().addListener((o, a, hit) -> showHit(hit));

        VBox left = new VBox(6, sectionLabel("Concepts"), conceptList);
        left.setPadding(new Insets(0, 6, 8, 12));
        VBox.setVgrow(conceptList, Priority.ALWAYS);

        VBox center = new VBox(6, sectionLabel("Matches"), matchList);
        center.setPadding(new Insets(0, 6, 8, 6));
        VBox.setVgrow(matchList, Priority.ALWAYS);

        SplitPane split = new SplitPane(left, center, buildInspector());
        split.setDividerPositions(0.20, 0.56);
        return split;
    }

    private Node buildInspector() {
        inspectTitle.getStyleClass().add(Styles.TITLE_4);
        inspectTitle.setWrapText(true);
        inspectMeta.getStyleClass().addAll(Styles.TEXT_MUTED, Styles.TEXT_SMALL);
        inspectMeta.setWrapText(true);

        contextArea.setEditable(false);
        contextArea.setWrapText(false);
        contextArea.setPrefRowCount(10);
        contextArea.setStyle("-fx-font-family: 'Consolas', 'JetBrains Mono', monospace; -fx-font-size: 12px;");

        imagePreview.setPreserveRatio(true);
        imagePreview.setFitWidth(420);
        imageScroll.setPrefHeight(200);
        imageScroll.setVisible(false);
        imageScroll.setManaged(false);

        tagField.setPromptText("Tag / label (e.g. vendor, client-email, verified)");
        noteArea.setPromptText("Notes about this match (why it matters, what to link it to, follow-up…)");
        noteArea.setPrefRowCount(3);
        noteArea.setWrapText(true);

        saveBtn.getStyleClass().add(Styles.ACCENT);
        saveBtn.setDisable(true);
        saveBtn.setOnAction(e -> saveCurrentAnnotation());
        clearBtn.getStyleClass().add(Styles.BUTTON_OUTLINED);
        clearBtn.setDisable(true);
        clearBtn.setOnAction(e -> clearCurrentAnnotation());
        savedStatus.getStyleClass().addAll(Styles.TEXT_MUTED, Styles.TEXT_SMALL);

        HBox actions = new HBox(8, saveBtn, clearBtn, savedStatus);
        actions.setAlignment(Pos.CENTER_LEFT);

        VBox content = new VBox(8,
                inspectTitle,
                inspectMeta,
                sectionLabel("Context"),
                contextArea,
                imageScroll,
                sectionLabel("Annotation (saved locally)"),
                tagField,
                noteArea,
                actions);
        content.setPadding(new Insets(0, 12, 12, 6));
        VBox.setVgrow(contextArea, Priority.SOMETIMES);

        ScrollPane scroll = new ScrollPane(content);
        scroll.setFitToWidth(true);
        return scroll;
    }

    private static Label sectionLabel(String text) {
        Label l = new Label(text);
        l.getStyleClass().addAll(Styles.TEXT_SMALL, Styles.TEXT_MUTED);
        l.setStyle("-fx-font-weight: bold;");
        return l;
    }

    /** Demo/screenshot helper: sets the live search text. */
    void setSearchText(String text) {
        search.setText(text == null ? "" : text);
    }

    /** Demo/screenshot helper: selects the first visible match if needed, annotates and saves it. */
    void demoAnnotateSelected(String tag, String note) {
        if (matchItems.isEmpty()) return;
        if (currentHit == null) {
            matchList.getSelectionModel().select(0);
            showHit(matchItems.getFirst());
        }
        if (currentHit != null) {
            tagField.setText(tag);
            noteArea.setText(note);
            saveCurrentAnnotation();
        }
    }

    /** Updates discovered concepts and hits during or after scanning without resetting search or selection. */
    void refresh(List<Scan.FileResult> results, List<Scan.Value> values) {
        files.clear();
        files.addAll(results);
        fileIndex.clear();
        filePages.clear();
        for (Scan.FileResult r : results) {
            Path norm = normalize(r.file());
            fileIndex.put(norm, r);
            if (r.error().isEmpty()) {
                filePages.put(norm, r.text().split("\n\f\n", -1));
            }
        }

        conceptHits.clear();
        hitsByKey.clear();
        for (Scan.Value v : values) {
            Found f = v.found();
            String concept = f.type().name();
            String raw = f.text();
            String val = String.valueOf(f.value());
            String key = makeKey(v.file(), v.page(), v.line(), concept, raw);
            String snippet = lineAt(v.file(), v.page(), v.line());
            Hit hit = new Hit(key, v.file(), v.page(), v.line(), concept, val, raw, snippet);
            conceptHits.add(hit);
            hitsByKey.put(key, hit);
        }
        rebuildConceptList();
        applyFilter();
    }

    private void rebuildConceptList() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        int annotatedCount = 0;
        for (Hit h : conceptHits) {
            counts.merge(h.concept(), 1, Integer::sum);
            if (isAnnotated(h.key())) annotatedCount++;
        }
        List<ConceptOption> next = new ArrayList<>();
        next.add(new ConceptOption(ALL_CONCEPTS, "All concepts", conceptHits.size()));
        next.add(new ConceptOption(ANNOTATED_ONLY, "Annotated", annotatedCount));
        counts.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue(Comparator.reverseOrder())
                        .thenComparing(Map.Entry::getKey))
                .forEach(e -> next.add(new ConceptOption(e.getKey(), e.getKey(), e.getValue())));

        updatingConcepts = true;
        try {
            conceptOptions.setAll(next);
            if (!selectConceptInList(selectedConcept)) {
                selectedConcept = ALL_CONCEPTS;
                selectConceptInList(ALL_CONCEPTS);
            }
        } finally {
            updatingConcepts = false;
        }
    }

    private boolean selectConceptInList(String id) {
        for (ConceptOption opt : conceptOptions) {
            if (opt.id().equals(id)) {
                conceptList.getSelectionModel().select(opt);
                return true;
            }
        }
        return false;
    }

    private void applyFilter() {
        String query = search.getText() == null ? "" : search.getText().trim();
        String[] tokens = query.isEmpty() ? new String[0] : query.toLowerCase(Locale.ROOT).split("\\s+");
        boolean onlyAnn = annotatedOnly.isSelected() || ANNOTATED_ONLY.equals(selectedConcept);
        String chosenKey = currentHit == null ? null : currentHit.key();

        List<Hit> filtered = new ArrayList<>();
        Set<String> coveredLines = new HashSet<>();

        for (Hit h : conceptHits) {
            if (onlyAnn && !isAnnotated(h.key())) continue;
            if (!ALL_CONCEPTS.equals(selectedConcept) && !ANNOTATED_ONLY.equals(selectedConcept)
                    && !h.concept().equals(selectedConcept)) {
                continue;
            }
            if (matchesQuery(h, annotations.get(h.key()), tokens)) {
                filtered.add(h);
                coveredLines.add(normalize(h.file()) + "|" + h.page() + "|" + h.line());
            }
        }

        // Full-text fallback when searching and viewing all concepts / annotated
        if (tokens.length > 0 && (ALL_CONCEPTS.equals(selectedConcept) || ANNOTATED_ONLY.equals(selectedConcept))) {
            int added = 0;
            for (Scan.FileResult r : files) {
                if (added >= MAX_TEXT_HITS || !r.error().isEmpty()) break;
                Path norm = normalize(r.file());
                String[] pages = filePages.getOrDefault(norm, new String[0]);
                for (int p = 0; p < pages.length && added < MAX_TEXT_HITS; p++) {
                    String[] lines = pages[p].split("\\R", -1);
                    for (int l = 0; l < lines.length && added < MAX_TEXT_HITS; l++) {
                        String lineText = lines[l].trim();
                        if (lineText.isEmpty()) continue;
                        int pageNo = p + 1;
                        int lineNo = l + 1;
                        if (coveredLines.contains(norm + "|" + pageNo + "|" + lineNo)) continue;
                        String key = makeKey(r.file(), pageNo, lineNo, "TEXT_MATCH", lineText);
                        Annotation ann = annotations.get(key);
                        if (onlyAnn && (ann == null || ann.isEmpty())) continue;
                        Hit textHit = new Hit(key, r.file(), pageNo, lineNo, "TEXT_MATCH", lineText, lineText, lineText);
                        if (matchesQuery(textHit, ann, tokens)) {
                            filtered.add(textHit);
                            hitsByKey.putIfAbsent(key, textHit);
                            added++;
                        }
                    }
                }
            }
        }

        matchItems.setAll(filtered);
        int totalKnown = conceptHits.size();
        countLabel.setText("Showing " + filtered.size() + " of " + totalKnown + (tokens.length > 0 ? " (+ text)" : ""));

        if (chosenKey != null) {
            for (Hit h : filtered) {
                if (h.key().equals(chosenKey)) {
                    matchList.getSelectionModel().select(h);
                    return;
                }
            }
        }
        if (!filtered.isEmpty() && matchList.getSelectionModel().isEmpty()) {
            Platform.runLater(() -> {
                if (!matchItems.isEmpty() && matchList.getSelectionModel().isEmpty()) {
                    matchList.getSelectionModel().select(0);
                }
            });
        } else if (filtered.isEmpty()) {
            showHit(null);
        }
    }

    private void showHit(Hit hit) {
        currentHit = hit;
        savedStatus.setText("");
        if (hit == null) {
            inspectTitle.setText("Select a match to inspect");
            inspectMeta.setText("");
            contextArea.clear();
            imagePreview.setImage(null);
            imageScroll.setVisible(false);
            imageScroll.setManaged(false);
            tagField.clear();
            noteArea.clear();
            saveBtn.setDisable(true);
            clearBtn.setDisable(true);
            return;
        }
        inspectTitle.setText(hit.concept() + " — " + hit.value());
        inspectMeta.setText(hit.file().toString() + "  ·  Page " + hit.page() + ", line " + hit.line());
        contextArea.setText(contextAround(hit.file(), hit.page(), hit.line()));

        Optional<Path> pic = DemoApp.picture(hit.file());
        if (pic.isPresent()) {
            imagePreview.setImage(new Image(pic.get().toUri().toString(), true));
            imageScroll.setVisible(true);
            imageScroll.setManaged(true);
        } else {
            imagePreview.setImage(null);
            imageScroll.setVisible(false);
            imageScroll.setManaged(false);
        }

        Annotation ann = annotations.get(hit.key());
        tagField.setText(ann == null || ann.tag() == null ? "" : ann.tag());
        noteArea.setText(ann == null || ann.note() == null ? "" : ann.note());
        saveBtn.setDisable(false);
        clearBtn.setDisable(ann == null || ann.isEmpty());
    }

    private void saveCurrentAnnotation() {
        if (currentHit == null) return;
        Annotation ann = new Annotation(tagField.getText().trim(), noteArea.getText().trim());
        if (ann.isEmpty()) {
            annotations.remove(currentHit.key());
        } else {
            annotations.put(currentHit.key(), ann);
        }
        persistAndRefresh("Saved");
    }

    private void clearCurrentAnnotation() {
        if (currentHit == null) return;
        annotations.remove(currentHit.key());
        tagField.clear();
        noteArea.clear();
        persistAndRefresh("Cleared");
    }

    private void persistAndRefresh(String label) {
        try {
            saveAnnotations(annotationFile, annotations);
            savedStatus.setText(label + " to " + annotationFile.getFileName());
        } catch (IOException ex) {
            savedStatus.setText("Could not save: " + ex.getMessage());
        }
        clearBtn.setDisable(!isAnnotated(currentHit.key()));
        rebuildConceptList();
        matchList.refresh();
        if (annotatedOnly.isSelected() || ANNOTATED_ONLY.equals(selectedConcept)) {
            applyFilter();
        }
    }

    private String lineAt(Path file, int page, int line) {
        String[] pages = filePages.get(normalize(file));
        if (pages == null || page < 1 || page > pages.length) return "";
        String[] lines = pages[page - 1].split("\\R", -1);
        return line >= 1 && line <= lines.length ? lines[line - 1].trim() : "";
    }

    private String contextAround(Path file, int page, int line) {
        Scan.FileResult r = fileIndex.get(normalize(file));
        if (r != null && !r.error().isEmpty()) return "Could not read: " + r.error();
        String[] pages = filePages.get(normalize(file));
        if (pages == null || page < 1 || page > pages.length) return "";
        String[] lines = pages[page - 1].split("\\R", -1);
        int from = Math.max(0, line - 1 - CONTEXT_RADIUS);
        int to = Math.min(lines.length - 1, line - 1 + CONTEXT_RADIUS);
        StringBuilder out = new StringBuilder();
        for (int i = from; i <= to; i++) {
            out.append(i == line - 1 ? ">>> " : "    ")
                    .append(String.format("%4d | ", i + 1))
                    .append(lines[i])
                    .append('\n');
        }
        return out.toString();
    }

    private boolean isAnnotated(String key) {
        Annotation a = annotations.get(key);
        return a != null && !a.isEmpty();
    }

    // ── exports ───────────────────────────────────────────────────────────

    /** Rows for CSV export: File, Page, Line, Concept, Value, Tag, Note. */
    List<List<?>> annotationRows() {
        List<List<?>> rows = new ArrayList<>();
        annotations.forEach((key, ann) -> {
            if (ann.isEmpty()) return;
            Hit hit = hitsByKey.get(key);
            if (hit != null) {
                rows.add(List.of(hit.file().getFileName().toString(), hit.page(), hit.line(),
                        hit.concept(), hit.value(), ann.tag(), ann.note()));
            } else {
                String[] parts = key.split("\\|", 5);
                String fileName = parts.length > 0 ? Path.of(parts[0]).getFileName().toString() : key;
                String page = parts.length > 1 ? parts[1] : "";
                String line = parts.length > 2 ? parts[2] : "";
                String concept = parts.length > 3 ? parts[3] : "";
                String value = parts.length > 4 ? parts[4] : "";
                rows.add(List.of(fileName, page, line, concept, value, ann.tag(), ann.note()));
            }
        });
        return rows;
    }

    /** Saved annotations belonging to one scanned file (for JSON export). */
    Map<String, Annotation> annotationsFor(Path file) {
        String prefix = normalize(file) + "|";
        Map<String, Annotation> out = new LinkedHashMap<>();
        annotations.forEach((key, ann) -> {
            if (!ann.isEmpty() && key.startsWith(prefix)) {
                out.put(key.substring(prefix.length()), ann);
            }
        });
        return out;
    }

    // ── matching & persistence helpers (package-private for tests) ────────

    static String makeKey(Path file, int page, int line, String concept, String rawText) {
        return normalize(file) + "|" + page + "|" + line + "|" + concept + "|" + rawText;
    }

    private static Path normalize(Path file) {
        return file.toAbsolutePath().normalize();
    }

    static boolean matchesQuery(Hit hit, Annotation ann, String[] tokens) {
        if (tokens == null || tokens.length == 0) return true;
        String conceptUpper = hit.concept().toUpperCase(Locale.ROOT);
        String conceptLower = hit.concept().toLowerCase(Locale.ROOT);
        String haystack = (conceptLower + " "
                + hit.value() + " "
                + hit.rawText() + " "
                + hit.snippet() + " "
                + hit.file().getFileName() + " "
                + (ann == null ? "" : (ann.tag() == null ? "" : ann.tag()) + " " + (ann.note() == null ? "" : ann.note())))
                .toLowerCase(Locale.ROOT);

        for (String token : tokens) {
            if (token.isEmpty()) continue;
            boolean aliasHit = false;
            Set<String> mapped = CONCEPT_ALIASES.get(token);
            if (mapped != null && mapped.contains(conceptUpper)) {
                aliasHit = true;
            } else {
                // Allow partial prefix match on alias keys (e.g. "finan" -> financial)
                for (Map.Entry<String, Set<String>> e : CONCEPT_ALIASES.entrySet()) {
                    if (e.getKey().startsWith(token) && e.getValue().contains(conceptUpper)) {
                        aliasHit = true;
                        break;
                    }
                }
            }
            if (!aliasHit && !haystack.contains(token)) {
                return false;
            }
        }
        return true;
    }

    static Map<String, Annotation> loadAnnotations(Path file) {
        Map<String, Annotation> out = new LinkedHashMap<>();
        if (file == null || !Files.isRegularFile(file)) return out;
        try {
            Object parsed = Json.parse(Files.readString(file, StandardCharsets.UTF_8));
            if (parsed instanceof Map<?, ?> map) {
                map.forEach((k, v) -> {
                    if (k != null && v instanceof Map<?, ?> entry) {
                        String tag = entry.get("tag") == null ? "" : String.valueOf(entry.get("tag"));
                        String note = entry.get("note") == null ? "" : String.valueOf(entry.get("note"));
                        Annotation ann = new Annotation(tag, note);
                        if (!ann.isEmpty()) out.put(String.valueOf(k), ann);
                    }
                });
            }
        } catch (IOException | RuntimeException ignored) {
            // Leave annotations empty if file is unreadable or corrupt
        }
        return out;
    }

    static void saveAnnotations(Path file, Map<String, Annotation> data) throws IOException {
        if (file.getParent() != null) Files.createDirectories(file.getParent());
        Map<String, Map<String, String>> plain = new LinkedHashMap<>();
        data.forEach((k, ann) -> {
            if (ann != null && !ann.isEmpty()) {
                Map<String, String> entry = new LinkedHashMap<>();
                entry.put("tag", ann.tag() == null ? "" : ann.tag());
                entry.put("note", ann.note() == null ? "" : ann.note());
                plain.put(k, entry);
            }
        });
        Files.writeString(file, Json.pretty(plain), StandardCharsets.UTF_8);
    }
}
