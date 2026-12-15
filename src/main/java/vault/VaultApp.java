package vault;

import uk.co.caprica.vlcj.factory.discovery.NativeDiscovery;

import javafx.animation.PauseTransition;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.beans.binding.Bindings;
import javafx.concurrent.Task;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.*;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.input.*;
import javafx.scene.layout.*;
import javafx.scene.effect.GaussianBlur;
import javafx.scene.shape.Rectangle;
import javafx.stage.DirectoryChooser;
import javafx.stage.FileChooser;
import javafx.stage.Stage;
import javafx.util.Duration;
import javafx.beans.property.SimpleStringProperty;
import javafx.collections.ListChangeListener;

import java.awt.Desktop;
import java.io.File;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.DoubleConsumer;

public class VaultApp extends Application {
    private static final Set<String> EXT = Set.of("mp4", "mkv", "mov", "avi", "webm", "wmv", "flv", "m4v", "ts");

    private Path vaultDir;
    private VaultDb db;
    private List<VideoEntry> all = List.of();
    private List<VideoEntry> visible = List.of();
    private VideoEntry selected;

    // ---- queue state (FX thread only, except where noted) ----
    private final List<Job> jobs = new ArrayList<>();
    private int pending = 0;
    private boolean taskBusy = false;
    private boolean ytOk = true;
    private final VBox queueBox = new VBox(8);
    private final VBox sidePanel = new VBox(10);
    private final ToggleButton activityBtn = new ToggleButton("Activity");
    private final Label sideEmpty = new Label("No downloads or imports yet.");
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "queue"); t.setDaemon(true); return t;
    });

    private final TilePane grid = new TilePane(14, 14);
    private final Label empty = new Label();
    private final ProgressBar bar = new ProgressBar(0);
    private final Label status = new Label("Ready");
    private final Label summary = new Label();
    private final Label storageLabel = new Label();
    private final Button importBtn = new Button("Import videos...");
    private final Button dlBtn = new Button("Download");
    private final Button installBtn = new Button("Install yt-dlp");
    private final Button folderBtn = new Button("Change storage...");
    private final TextField urlField = new TextField();
    private final TextField search = new TextField();
    private final ComboBox<String> sort = new ComboBox<>();
    private final ToggleButton favOnly = new ToggleButton("\u2605 Favorites");
    private final HBox contRow = new HBox(12);
    private final VBox contSection = new VBox(6);
    private final ExecutorService saver = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "progress-saver"); t.setDaemon(true); return t;
    });
    
    private final Slider crf = new Slider(18, 35, 28);
    private final CheckBox smartSkip = new CheckBox("Skip re-encode if already efficient");
    private final CheckBox delOrig = new CheckBox("Delete original after import");
    private final ComboBox<String> encoderBox = new ComboBox<>();

    // ---- tags, list view, multi-select ----
    private static final String ALL_TAGS = "All tags";
    private final TableView<VideoEntry> listTable = new TableView<>();
    private final ToggleButton listBtn = new ToggleButton("List view");
    private final ComboBox<String> tagFilter = new ComboBox<>();
    private final HBox bulkBar = new HBox(10);
    private final Label bulkLabel = new Label();
    private final Set<Long> selectedIds = new LinkedHashSet<>();
    private VideoEntry anchor;
    private boolean syncing = false, updatingTags = false;
    
    // ---- privacy lock ----
    private final StackPane lockPane = new StackPane();
    private final PasswordField lockField = new PasswordField();
    private final Button lockBtn = new Button("Unlock");
    private final Label lockError = new Label();
    private final MenuButton securityBtn = new MenuButton("Security");
    private final PauseTransition idleLock = new PauseTransition(Duration.minutes(5));
    private HBox mainRoot;
    private boolean locked = false;
    private boolean privacy = Config.get("privacy", "false").equals("true");
    private long lastArm = 0;    
    
    private final ExecutorService bg = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "thumbs"); t.setDaemon(true); return t;
    });

    @Override
    public void start(Stage stage) throws Exception {
        boolean firstRun = Config.isFirstRun();
        vaultDir = Config.load();
        String note = null;
        try {
            Files.createDirectories(vaultDir);
            Config.save(vaultDir);
        } catch (Exception e) {      // e.g. drive D: not connected
            note = "Storage folder " + vaultDir + " is not available, using the default folder on C:.";
            vaultDir = Config.fallback();
            Files.createDirectories(vaultDir);
        }
        db = new VaultDb(vaultDir);

        Label title = new Label("Video Vault");
        title.getStyleClass().add("app-title");
        storageLabel.getStyleClass().add("muted");
        status.getStyleClass().add("muted");
        summary.getStyleClass().add("muted");
        Region sp1 = new Region(); HBox.setHgrow(sp1, Priority.ALWAYS);
        HBox header = new HBox(12, title, sp1, storageLabel, folderBtn, securityBtn, activityBtn);        header.setAlignment(Pos.CENTER_LEFT);

        importBtn.getStyleClass().add("primary");
        dlBtn.getStyleClass().add("primary");
        search.setPromptText("Search videos...");
        HBox.setHgrow(search, Priority.ALWAYS);
        sort.getItems().addAll("Newest", "Oldest", "Name A-Z", "Largest", "Most saved");
        sort.setValue("Newest");
        tagFilter.getItems().add(ALL_TAGS);
        tagFilter.setValue(ALL_TAGS);
        tagFilter.setTooltip(new Tooltip("Filter by tag"));
        search.setMinWidth(140);
        HBox toolbar = new HBox(10, importBtn, search, tagFilter, sort, favOnly, listBtn);        toolbar.setAlignment(Pos.CENTER_LEFT);

        urlField.setPromptText("Paste a video link here (https://...)");
        HBox.setHgrow(urlField, Priority.ALWAYS);
        installBtn.setVisible(false); installBtn.setManaged(false);
        HBox linkRow = new HBox(10, urlField, dlBtn, installBtn);

        crf.setShowTickLabels(true); crf.setMajorTickUnit(5); crf.setPrefWidth(180);
        Label crfLabel = new Label();
        crfLabel.textProperty().bind(crf.valueProperty().asString("Quality CRF %.0f (higher = smaller)"));
        crfLabel.getStyleClass().add("muted");
        smartSkip.setSelected(true);
        Label encLabel = new Label("Encoder");
        encLabel.getStyleClass().add("muted");
        encoderBox.getItems().add(Compressor.Encoder.CPU.label);
        encoderBox.setValue(Compressor.Encoder.CPU.label);
        encoderBox.setTooltip(new Tooltip("GPU encoding is much faster, but files are somewhat larger than CPU."));
        encoderBox.valueProperty().addListener((o, a, b) -> {
            if (b != null) Config.put("encoder", selectedEncoder().name());
        });
        Thread detect = new Thread(() -> {                 // find out which GPU encoders really work
            List<Compressor.Encoder> hw = Compressor.detectHardware();
            Platform.runLater(() -> {
                for (Compressor.Encoder enc : hw) encoderBox.getItems().add(enc.label);
                String saved = Config.get("encoder", "CPU");
                for (Compressor.Encoder enc : Compressor.Encoder.values())
                    if (enc.name().equals(saved) && encoderBox.getItems().contains(enc.label))
                        encoderBox.setValue(enc.label);
            });
        }, "detect-gpu");
        detect.setDaemon(true); detect.start();
        FlowPane opts = new FlowPane(14, 6, crfLabel, crf, encLabel, encoderBox, smartSkip, delOrig);        opts.setAlignment(Pos.CENTER_LEFT);

        // activity panel on the right: every download / import with its own progress bar
        Label sideTitle = new Label("Activity");
        sideTitle.getStyleClass().add("section-title");
        Region sp3 = new Region(); HBox.setHgrow(sp3, Priority.ALWAYS);
        Button clearBtn = new Button("Clear finished");
        clearBtn.setOnAction(e -> clearFinished());
        HBox sideHead = new HBox(8, sideTitle, sp3, clearBtn);
        sideHead.setAlignment(Pos.CENTER_LEFT);
        sideEmpty.getStyleClass().add("muted");
        sideEmpty.setWrapText(true);
        sideEmpty.visibleProperty().bind(Bindings.isEmpty(queueBox.getChildren()));
        sideEmpty.managedProperty().bind(sideEmpty.visibleProperty());
        ScrollPane sideScroll = new ScrollPane(queueBox);
        sideScroll.setFitToWidth(true);
        VBox.setVgrow(sideScroll, Priority.ALWAYS);
        sidePanel.getChildren().addAll(sideHead, sideEmpty, sideScroll);
        sidePanel.getStyleClass().add("side");
        sidePanel.setPrefWidth(330); sidePanel.setMinWidth(330); sidePanel.setMaxWidth(330);
        activityBtn.setSelected(true);
        sidePanel.visibleProperty().bind(activityBtn.selectedProperty());
        sidePanel.managedProperty().bind(sidePanel.visibleProperty());

        grid.setPadding(new Insets(4));
        grid.setPrefTileWidth(226);
        Label contTitle = new Label("Continue watching");
        contTitle.getStyleClass().add("section-title");
        ScrollPane contScroll = new ScrollPane(contRow);
        contScroll.setFitToHeight(true);
        contScroll.setVbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        contScroll.setPrefHeight(250); contScroll.setMinHeight(250);        contRow.setPadding(new Insets(2));
        contSection.getChildren().addAll(contTitle, contScroll);
        VBox content = new VBox(16, contSection, grid);
        ScrollPane scroll = new ScrollPane(content);
        scroll.setFitToWidth(true);
        empty.getStyleClass().add("empty");
        buildListTable();
        listTable.setVisible(false);
        listBtn.selectedProperty().addListener((o, a, b) -> {
            scroll.setVisible(!b);
            listTable.setVisible(b);
            Config.put("view", b ? "list" : "grid");
        });
        StackPane center = new StackPane(scroll, listTable, empty);
        if (Config.get("view", "grid").equals("list")) listBtn.setSelected(true);        VBox.setVgrow(center, Priority.ALWAYS);

        bar.setMaxWidth(Double.MAX_VALUE);
        Region sp2 = new Region(); HBox.setHgrow(sp2, Priority.ALWAYS);
        HBox footer = new HBox(10, status, sp2, summary);

        buildBulkBar();
        VBox left = new VBox(12, header, toolbar, bulkBar, linkRow, opts, center, bar, footer);        left.setMinWidth(0);
        HBox.setHgrow(left, Priority.ALWAYS);
        HBox root = new HBox(16, left, sidePanel);
        root.setPadding(new Insets(16));
        mainRoot = root;
        StackPane layer = new StackPane(root, buildLockPane());        root.setPadding(new Insets(16));

        importBtn.setOnAction(e -> {
            FileChooser fc = new FileChooser();
            fc.getExtensionFilters().add(new FileChooser.ExtensionFilter("Videos",
                    "*.mp4", "*.mkv", "*.mov", "*.avi", "*.webm", "*.wmv", "*.flv", "*.m4v", "*.ts"));
            List<File> files = fc.showOpenMultipleDialog(stage);
            if (files != null && !files.isEmpty()) importPaths(files.stream().map(File::toPath).toList());
        });
        dlBtn.setOnAction(e -> downloadLink());
        installBtn.setOnAction(e -> installYtDlp());
        folderBtn.setOnAction(e -> changeFolder(stage));
        search.textProperty().addListener((o, a, b) -> applyFilter());
        sort.valueProperty().addListener((o, a, b) -> applyFilter());
        favOnly.selectedProperty().addListener((o, a, b) -> applyFilter());
        tagFilter.valueProperty().addListener((o, a, b) -> { if (!updatingTags) applyFilter(); });
        
        Scene scene = new Scene(layer, 1320, 760);
        scene.addEventFilter(InputEvent.ANY, e -> {            // any activity restarts the auto-lock timer
            long now = System.currentTimeMillis();
            if (!locked && now - lastArm > 1000) { lastArm = now; armIdle(); }
        });
        idleLock.setOnFinished(e -> { if (Player.isOpen()) armIdle(); else lockNow(); });
        buildSecurityMenu();
        securityBtn.setOnShowing(e -> buildSecurityMenu());
        if (Security.isEnabled()) lockNow(); else armIdle();        
        scene.getStylesheets().add(getClass().getResource("/vault/style.css").toExternalForm());
        scene.setOnKeyPressed(e -> {
            if (locked || scene.getFocusOwner() instanceof TextInputControl) return;
            if (e.isControlDown() && e.getCode() == KeyCode.A) { selectAll(); e.consume(); }
            else if (e.getCode() == KeyCode.ESCAPE) select(null);
            else if (selected == null) return;
            else if (e.getCode() == KeyCode.ENTER) play(selected);
            else if (e.getCode() == KeyCode.DELETE) removeSelected();
        });
        scene.setOnDragOver(e -> {
            if (e.getDragboard().hasFiles()) e.acceptTransferModes(TransferMode.COPY);
            e.consume();
        });
        scene.setOnDragDropped(e -> {
            if (locked) { e.setDropCompleted(false); e.consume(); return; }
            List<Path> files = e.getDragboard().getFiles().stream().map(File::toPath)                    .filter(p -> EXT.contains(ext(p))).toList();
            e.setDropCompleted(!files.isEmpty());
            if (!files.isEmpty()) importPaths(files);
            e.consume();
        });

        stage.setOnCloseRequest(e -> {
            if (pending > 0) {
                var r = new Alert(Alert.AlertType.CONFIRMATION,
                        pending + " job(s) are still running or waiting.\nCancel them and exit?").showAndWait();
                if (r.orElse(ButtonType.CANCEL) != ButtonType.OK) e.consume();
            }
        });

        stage.setTitle("Video Vault");
        stage.setMinWidth(900); stage.setMinHeight(520);
        stage.setScene(scene);
        stage.show();
        refresh();
        if (note != null) status.setText(note);
        checkYtDlp();
        checkTools();
        if (firstRun) Platform.runLater(this::offerLegacyMove);
    }

    @Override public void stop() {
        for (Job j : new ArrayList<>(jobs)) j.cancel.cancel();
        worker.shutdownNow();
        try { worker.awaitTermination(2, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
        Player.closeCurrent();
        bg.shutdownNow();
        saver.shutdown();
        try { saver.awaitTermination(2, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
    }

    // ================= job queue =================
    private interface Work { String run(Job j) throws Exception; }

    private final class Job {
        final Work work;
        final Cancel cancel = new Cancel();
        final Label nameLbl = new Label();
        final Label stateLbl = new Label("Waiting");
        final Label pctLbl = new Label("0%");
        final Label etaLbl = new Label("");
        final ProgressBar pb = new ProgressBar(0);
        final Button btn = new Button("Cancel");
        final VBox row;
        volatile boolean started;
        volatile double base = 0, span = 1;      // this phase fills [base, base+span] of the bar
        volatile long startedAt;
        private volatile double shown = 0;
        private volatile long lastUi = 0;
        boolean done;                            // FX thread only

        Job(String label, Work work) {
            this.work = work;
            nameLbl.setText(label);
            nameLbl.setWrapText(true);
            nameLbl.setMinWidth(0);
            nameLbl.setMaxWidth(Double.MAX_VALUE);
            nameLbl.getStyleClass().add("job-name");
            HBox.setHgrow(nameLbl, Priority.ALWAYS);
            btn.getStyleClass().add("small");
            btn.setOnAction(e -> cancelOrDismiss());
            HBox head = new HBox(8, nameLbl, btn);
            head.setAlignment(Pos.TOP_LEFT);

            pb.setMaxWidth(Double.MAX_VALUE);
            pb.setPrefHeight(12);

            stateLbl.getStyleClass().add("muted");
            stateLbl.setWrapText(true);
            stateLbl.setMinWidth(0);
            stateLbl.setMaxWidth(Double.MAX_VALUE);
            HBox.setHgrow(stateLbl, Priority.ALWAYS);
            etaLbl.getStyleClass().add("muted");
            pctLbl.getStyleClass().add("job-pct");
            HBox info = new HBox(8, stateLbl, etaLbl, pctLbl);
            info.setAlignment(Pos.CENTER_LEFT);

            row = new VBox(8, head, pb, info);
            row.getStyleClass().add("job");
        }

        void state(String s) { Platform.runLater(() -> stateLbl.setText(s)); }

        /** The next progress() calls (0..1) fill [base, base+span] of the whole bar. */
        void phase(double b, double s) { base = b; span = s; }

        /** Any thread. Never moves backwards, and is throttled so the UI is not flooded. */
        void progress(double p) {
            double t = Math.max(shown, Math.min(1, Math.max(0, base + span * p)));
            long now = System.currentTimeMillis();
            if (t - shown < 0.002 && now - lastUi < 250 && t < 1) return;
            shown = t; lastUi = now;
            Platform.runLater(() -> showProgress(t));
        }

        private void showProgress(double t) {
            if (done) return;
            pb.setProgress(t);
            pctLbl.setText(String.format("%.0f%%", t * 100));
            long el = System.currentTimeMillis() - startedAt;
            if (startedAt > 0 && t > 0.03 && el > 3000)
                etaLbl.setText("~" + fmt((long) (el / t * (1 - t) / 1000.0)) + " left");
        }

        void cancelOrDismiss() {
            if (done) { queueBox.getChildren().remove(row); return; }
            cancel.cancel();
            if (!started) finish(this, "Cancelled", false, true);   // still waiting: remove right away
            else { stateLbl.setText("Cancelling..."); btn.setDisable(true); }
        }
    }

    private void enqueue(String label, Work work) {
        Job j = new Job(label, work);
        jobs.add(j);
        pending++;
        queueBox.getChildren().add(j.row);
        activityBtn.setSelected(true);                 // open the panel
        updateLocks();
        worker.submit(() -> process(j));
    }

    /** Runs on the worker thread. */
    private void process(Job j) {
        if (j.cancel.isCancelled()) { Platform.runLater(() -> finish(j, "Cancelled", false, true)); return; }
        j.started = true;
        j.startedAt = System.currentTimeMillis();
        j.state("Running...");
        try {
            String note = j.work.run(j);
            Platform.runLater(() -> finish(j, note == null ? "Done" : "Done - " + note, false, false));
        } catch (CancellationException e) {
            Platform.runLater(() -> finish(j, "Cancelled", false, true));
        } catch (Exception e) {
            if (j.cancel.isCancelled()) { Platform.runLater(() -> finish(j, "Cancelled", false, true)); return; }
            String m = String.valueOf(e.getMessage());
            Platform.runLater(() -> finish(j, "Failed: " + m, true, false));
        }
    }

    /** FX thread only. Finished cards stay in the list until removed. */
    private void finish(Job j, String text, boolean failed, boolean removeNow) {
        if (j.done) return;
        j.done = true;
        pending--;
        jobs.remove(j);
        if (!failed) j.pb.setProgress(1.0);
        j.pctLbl.setText(failed ? "" : "100%");
        j.etaLbl.setText("");
        j.stateLbl.setText(text);
        j.stateLbl.setTooltip(new Tooltip(text));
        j.btn.setDisable(false);
        j.btn.setText(failed ? "Dismiss" : "Remove");
        j.row.getStyleClass().add(failed ? "failed" : "finished");
        if (removeNow) queueBox.getChildren().remove(j.row);
        updateLocks();
        refresh();
    }

    private void clearFinished() {
        queueBox.getChildren().removeIf(n -> jobs.stream().noneMatch(j -> j.row == n));
    }

    private void updateLocks() {
        importBtn.setDisable(taskBusy);
        dlBtn.setDisable(taskBusy || !ytOk);
        installBtn.setDisable(taskBusy);
        folderBtn.setDisable(taskBusy || pending > 0);
        activityBtn.setText(pending > 0 ? "Activity (" + pending + ")" : "Activity");
    }

        // ================= privacy lock =================
    private Node buildLockPane() {
        Label t = new Label("Video Vault is locked");
        t.getStyleClass().add("app-title");
        lockField.setPromptText("Password");
        lockField.setMaxWidth(260);
        lockField.setOnAction(e -> tryUnlock());
        lockBtn.getStyleClass().add("primary");
        lockBtn.setOnAction(e -> tryUnlock());
        lockError.setStyle("-fx-text-fill: #ff5d6c;");
        VBox box = new VBox(14, t, lockField, lockBtn, lockError);
        box.setAlignment(Pos.CENTER);
        box.setMaxWidth(360);
        box.setMaxHeight(Region.USE_PREF_SIZE);
        box.setStyle("-fx-background-color: #1d1e25; -fx-background-radius: 14; -fx-padding: 30;");
        lockPane.getChildren().add(box);
        lockPane.setStyle("-fx-background-color: #14151a;");     // fully opaque: hides everything behind it
        lockPane.setVisible(false);
        return lockPane;
    }

    private void lockNow() {
        if (!Security.isEnabled()) return;
        if (Player.isOpen()) Player.closeCurrent();
        locked = true;
        idleLock.stop();
        mainRoot.setDisable(true);                                // no keyboard access to the hidden UI
        lockField.clear();
        lockError.setText("");
        lockPane.setVisible(true);
        Platform.runLater(lockField::requestFocus);
    }

    private void tryUnlock() {
        if (Security.verify(lockField.getText())) {
            locked = false;
            lockPane.setVisible(false);
            mainRoot.setDisable(false);
            lockField.clear();
            lockError.setText("");
            armIdle();
        } else {
            lockError.setText("Wrong password");
            lockField.clear();
            lockBtn.setDisable(true);                            // short pause after a wrong attempt
            PauseTransition p = new PauseTransition(Duration.seconds(1));
            p.setOnFinished(e -> { lockBtn.setDisable(false); lockField.requestFocus(); });
            p.play();
        }
    }

    private int lockMinutes() {
        try { return Integer.parseInt(Config.get("lock.minutes", "5")); } catch (Exception e) { return 5; }
    }

    private void armIdle() {
        idleLock.stop();
        int m = lockMinutes();
        if (locked || !Security.isEnabled() || m <= 0) return;
        idleLock.setDuration(Duration.minutes(m));
        idleLock.playFromStart();
    }

    private void buildSecurityMenu() {
        securityBtn.getItems().clear();
        if (!Security.isEnabled()) {
            MenuItem set = new MenuItem("Set password...");
            set.setOnAction(e -> {
                String pw = askNewPassword();
                if (pw == null) return;
                Security.setPassword(pw);
                status.setText("Password set. The app will lock after " + lockMinutes() + " minute(s) of inactivity.");
                armIdle();
            });
            securityBtn.getItems().add(set);
        } else {
            MenuItem lock = new MenuItem("Lock now");
            lock.setOnAction(e -> lockNow());
            MenuItem change = new MenuItem("Change password...");
            change.setOnAction(e -> {
                if (!askVerify("Enter your current password")) return;
                String pw = askNewPassword();
                if (pw == null) return;
                Security.setPassword(pw);
                status.setText("Password changed.");
            });
            MenuItem remove = new MenuItem("Remove password...");
            remove.setOnAction(e -> {
                if (!askVerify("Enter your password to remove the lock")) return;
                Security.clear();
                idleLock.stop();
                status.setText("Password removed.");
            });
            Menu auto = new Menu("Auto-lock after idle");
            ToggleGroup g = new ToggleGroup();
            String cur = String.valueOf(lockMinutes());
            for (String[] o : new String[][]{{"1 minute", "1"}, {"5 minutes", "5"}, {"15 minutes", "15"},
                                             {"30 minutes", "30"}, {"Never", "0"}}) {
                RadioMenuItem r = new RadioMenuItem(o[0]);
                r.setToggleGroup(g);
                r.setSelected(o[1].equals(cur));
                r.setOnAction(e -> { Config.put("lock.minutes", o[1]); armIdle(); });
                auto.getItems().add(r);
            }
            securityBtn.getItems().addAll(lock, change, remove, new SeparatorMenuItem(), auto);
        }
        CheckMenuItem priv = new CheckMenuItem("Privacy mode (blur thumbnails)");
        priv.setSelected(privacy);
        priv.setOnAction(e -> {
            privacy = priv.isSelected();
            Config.put("privacy", String.valueOf(privacy));
            applyFilter();
        });
        securityBtn.getItems().addAll(new SeparatorMenuItem(), priv);
    }

    private Dialog<ButtonType> dialog(String header, Node... content) {
        Dialog<ButtonType> d = new Dialog<>();
        d.setTitle("Video Vault");
        d.setHeaderText(header);
        d.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
        d.getDialogPane().setContent(new VBox(8, content));
        d.getDialogPane().getStylesheets().add(getClass().getResource("/vault/style.css").toExternalForm());
        Platform.runLater(() -> content[0].requestFocus());
        return d;
    }

    /** Asks for the current password until it is right (true) or the user cancels (false). */
    private boolean askVerify(String header) {
        String msg = header;
        while (true) {
            PasswordField p = new PasswordField();
            p.setPromptText("Password");
            var r = dialog(msg, p).showAndWait();
            if (r.isEmpty() || r.get() != ButtonType.OK) return false;
            if (Security.verify(p.getText())) return true;
            msg = "Wrong password. Try again.";
        }
    }

    /** Asks for a new password twice; returns null if cancelled. */
    private String askNewPassword() {
        String msg = "Choose a password (at least 4 characters)";
        while (true) {
            PasswordField p1 = new PasswordField(), p2 = new PasswordField();
            p1.setPromptText("New password");
            p2.setPromptText("Repeat password");
            var r = dialog(msg, p1, p2).showAndWait();
            if (r.isEmpty() || r.get() != ButtonType.OK) return null;
            if (p1.getText().length() < 4) { msg = "Too short. Use at least 4 characters."; continue; }
            if (!p1.getText().equals(p2.getText())) { msg = "The passwords did not match. Try again."; continue; }
            return p1.getText();
        }
    }

    // ================= library view =================

    private void refresh() {
        double freeGb = vaultDir.toFile().getUsableSpace() / 1_073_741_824.0;
        storageLabel.setText(String.format("%s  |  %.1f GB free", vaultDir, freeGb));
        try {
            long sid = selected == null ? -1 : selected.id();
            all = db.all();
            selected = all.stream().filter(v -> v.id() == sid).findFirst().orElse(null);
            rebuildTagFilter();        
        } catch (Exception e) { status.setText(String.valueOf(e.getMessage())); }
        applyFilter();
    }

    private void applyFilter() {
        String q = search.getText().trim().toLowerCase();
        Comparator<VideoEntry> cmp = switch (sort.getValue() == null ? "Newest" : sort.getValue()) {
            case "Oldest" -> Comparator.comparingLong(VideoEntry::id);
            case "Name A-Z" -> Comparator.comparing(v -> v.name().toLowerCase());
            case "Largest" -> Comparator.comparingLong(VideoEntry::compressedSize).reversed();
            case "Most saved" -> Comparator.comparingDouble(VideoEntry::savedPercent).reversed();
            default -> Comparator.comparingLong(VideoEntry::id).reversed();
        };
        String tag = tagFilter.getValue();
        boolean tagOn = tag != null && !tag.equals(ALL_TAGS);
        visible = all.stream()
                .filter(v -> !favOnly.isSelected() || v.favorite())
                .filter(v -> !tagOn || v.tagList().stream().anyMatch(t -> t.equalsIgnoreCase(tag)))
                .filter(v -> q.isEmpty() || v.name().toLowerCase().contains(q) || v.tags().toLowerCase().contains(q))
                .sorted(cmp).toList();
        grid.getChildren().setAll(visible.stream().map(this::card).toList());
        List<VideoEntry> cont = (q.isEmpty() && !favOnly.isSelected() && !tagOn) ? all.stream()                .filter(v -> v.positionMs() > 5000
                        && (v.durationSec() <= 0 || v.positionMs() < (v.durationSec() - 10) * 1000))
                .sorted(Comparator.comparingLong(VideoEntry::lastPlayed).reversed())
                .limit(10).toList() : List.of();
        contRow.getChildren().setAll(cont.stream().map(this::card).toList());
        contSection.setVisible(!cont.isEmpty());
        contSection.setManaged(!cont.isEmpty());
        empty.setVisible(visible.isEmpty());
        empty.setText(all.isEmpty() ? "No videos yet.\nImport files, drop them here, or paste a link."
                                    : "No videos match.");
        syncing = true;
        listTable.getItems().setAll(visible);
        syncing = false;
        var vis = visible.stream().map(VideoEntry::id).collect(java.util.stream.Collectors.toSet());
        selectedIds.retainAll(vis);                    // never keep hidden videos selected
        syncSelection(true);        long o = all.stream().mapToLong(VideoEntry::originalSize).sum();
        long c = all.stream().mapToLong(VideoEntry::compressedSize).sum();
        summary.setText(String.format("%d videos  |  stored %s  |  saved %s", all.size(), mb(c), mb(o - c)));
    }

        // ---- selection ----
    private VideoEntry byId(long id) {
        for (VideoEntry v : all) if (v.id() == id) return v;
        return null;
    }

    private int visibleIndex(long id) {
        for (int i = 0; i < visible.size(); i++) if (visible.get(i).id() == id) return i;
        return -1;
    }

    private List<VideoEntry> selectedEntries() {
        List<VideoEntry> r = new ArrayList<>();
        for (VideoEntry v : all) if (selectedIds.contains(v.id())) r.add(v);
        return r;
    }

    /** Plain click: select only this video (null clears the selection). */
    private void select(VideoEntry v) {
        selectedIds.clear();
        if (v != null) selectedIds.add(v.id());
        anchor = v;
        syncSelection(true);
    }

    /** Ctrl+click: add or remove one video. */
    private void toggleSelect(VideoEntry v) {
        if (!selectedIds.remove(v.id())) selectedIds.add(v.id());
        anchor = v;
        syncSelection(true);
    }

    /** Shift+click: everything between the last clicked video and this one. */
    private void rangeSelect(VideoEntry v) {
        int a = anchor == null ? -1 : visibleIndex(anchor.id()), b = visibleIndex(v.id());
        if (a < 0 || b < 0) { select(v); return; }
        selectedIds.clear();
        for (int i = Math.min(a, b); i <= Math.max(a, b); i++) selectedIds.add(visible.get(i).id());
        syncSelection(true);
    }

    private void selectAll() {
        selectedIds.clear();
        for (VideoEntry v : visible) selectedIds.add(v.id());
        syncSelection(true);
    }

    /** Makes cards, the table and the bulk bar agree with selectedIds. */
    private void syncSelection(boolean updateTable) {
        selected = null;
        for (Long id : selectedIds) selected = byId(id);          // the last one is the "primary"
        List<Node> cards = new ArrayList<>(grid.getChildren());
        cards.addAll(contRow.getChildren());
        for (Node n : cards) {
            n.getStyleClass().remove("selected");
            if (n.getUserData() instanceof Long id && selectedIds.contains(id)) n.getStyleClass().add("selected");
        }
        if (updateTable) {
            syncing = true;
            listTable.getSelectionModel().clearSelection();
            for (int i = 0; i < listTable.getItems().size(); i++)
                if (selectedIds.contains(listTable.getItems().get(i).id())) listTable.getSelectionModel().select(i);
            syncing = false;
        }
        boolean multi = selectedIds.size() > 1;
        bulkBar.setVisible(multi);
        bulkBar.setManaged(multi);
        bulkLabel.setText(selectedIds.size() + " selected");
    }

    // ---- bulk actions ----
    private void buildBulkBar() {
        bulkLabel.setStyle("-fx-font-weight: bold;");
        Button tags = new Button("Tags...");
        Button fav = new Button("\u2605 Favorite");
        Button del = new Button("Remove...");
        Button allBtn = new Button("Select all");
        Button clear = new Button("Clear");
        tags.setOnAction(e -> editTags(selectedEntries()));
        fav.setOnAction(e -> bulkFavorite());
        del.setOnAction(e -> removeSelected());
        allBtn.setOnAction(e -> selectAll());
        clear.setOnAction(e -> select(null));
        Region sp = new Region();
        HBox.setHgrow(sp, Priority.ALWAYS);
        bulkBar.getChildren().setAll(bulkLabel, tags, fav, del, sp, allBtn, clear);
        bulkBar.setAlignment(Pos.CENTER_LEFT);
        bulkBar.getStyleClass().add("bulk");
        bulkBar.setVisible(false);
        bulkBar.setManaged(false);
    }

    private ContextMenu bulkMenu() {
        int n = selectedIds.size();
        MenuItem tags = new MenuItem("Edit tags for " + n + " videos...");
        MenuItem fav = new MenuItem("Favorite / unfavorite " + n + " videos");
        MenuItem del = new MenuItem("Remove " + n + " videos...");
        MenuItem clear = new MenuItem("Clear selection");
        tags.setOnAction(e -> editTags(selectedEntries()));
        fav.setOnAction(e -> bulkFavorite());
        del.setOnAction(e -> removeSelected());
        clear.setOnAction(e -> select(null));
        return new ContextMenu(tags, fav, new SeparatorMenuItem(), del, new SeparatorMenuItem(), clear);
    }

    private void bulkFavorite() {
        List<VideoEntry> t = selectedEntries();
        boolean on = !t.stream().allMatch(VideoEntry::favorite);   // all favorite already -> remove the star
        try { for (VideoEntry v : t) db.setFavorite(v.id(), on); }
        catch (Exception ex) { status.setText(String.valueOf(ex.getMessage())); }
        refresh();
    }

    private void removeSelected() {
        List<VideoEntry> t = selectedEntries();
        if (t.isEmpty()) return;
        if (t.size() == 1) { remove(t.get(0)); return; }
        var ok = new Alert(Alert.AlertType.CONFIRMATION,
                "Delete " + t.size() + " videos from the vault?\nThis cannot be undone.").showAndWait();
        if (ok.orElse(ButtonType.CANCEL) != ButtonType.OK) return;
        for (VideoEntry v : t) {
            try {
                Files.deleteIfExists(Path.of(v.path()));
                Files.deleteIfExists(Media.thumbPath(Path.of(v.path())));
                db.delete(v.id());
            } catch (Exception ex) { status.setText(String.valueOf(ex.getMessage())); }
        }
        selectedIds.clear();
        refresh();
    }

    // ---- tags ----
    private List<String> allTags() {
        Map<String, String> m = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (VideoEntry v : all) for (String t : v.tagList()) m.putIfAbsent(t, t);
        return new ArrayList<>(m.values());
    }

    private void rebuildTagFilter() {
        String cur = tagFilter.getValue();
        updatingTags = true;
        List<String> items = new ArrayList<>();
        items.add(ALL_TAGS);
        items.addAll(allTags());
        tagFilter.getItems().setAll(items);
        tagFilter.setValue(cur != null && items.contains(cur) ? cur : ALL_TAGS);
        updatingTags = false;
    }

    /** One video: edit its tag list. Several: add tags and/or remove tags on all of them. */
    private void editTags(List<VideoEntry> targets) {
        if (targets.isEmpty()) return;
        List<String> known = allTags();
        Label hint = new Label(known.isEmpty()
                ? "Separate tags with commas, e.g. family, trip, 2024."
                : "Separate tags with commas. Existing: " + String.join(", ", known.subList(0, Math.min(known.size(), 12))));
        hint.setWrapText(true);
        hint.setMaxWidth(380);
        hint.getStyleClass().add("muted");
        try {
            if (targets.size() == 1) {
                VideoEntry v = targets.get(0);
                TextField f = new TextField(String.join(", ", v.tagList()));
                var r = dialog("Tags for \"" + v.name() + "\"", f, hint).showAndWait();
                if (r.isEmpty() || r.get() != ButtonType.OK) return;
                db.setTags(v.id(), VideoEntry.joinTags(VideoEntry.parseTags(f.getText())));
            } else {
                TextField add = new TextField(), rem = new TextField();
                add.setPromptText("Tags to add");
                rem.setPromptText("Tags to remove (optional)");
                var r = dialog("Tags for " + targets.size() + " videos", add, rem, hint).showAndWait();
                if (r.isEmpty() || r.get() != ButtonType.OK) return;
                List<String> toAdd = VideoEntry.parseTags(add.getText());
                List<String> toRemove = VideoEntry.parseTags(rem.getText());
                for (VideoEntry v : targets) {
                    List<String> t = new ArrayList<>(v.tagList());
                    t.removeIf(x -> toRemove.stream().anyMatch(y -> y.equalsIgnoreCase(x)));
                    for (String a : toAdd) if (t.stream().noneMatch(x -> x.equalsIgnoreCase(a))) t.add(a);
                    db.setTags(v.id(), VideoEntry.joinTags(t));
                }
            }
        } catch (Exception ex) { status.setText(String.valueOf(ex.getMessage())); }
        refresh();
    }

    // ---- list view ----
    private void buildListTable() {
        listTable.getSelectionModel().setSelectionMode(SelectionMode.MULTIPLE);
        listTable.setPlaceholder(new Label(""));
        TableColumn<VideoEntry, String> fav = textCol("", 36, v -> v.favorite() ? "\u2605" : "");
        TableColumn<VideoEntry, String> name = textCol("Name", 320, VideoEntry::name);
        TableColumn<VideoEntry, String> tags = textCol("Tags", 200, v -> String.join(", ", v.tagList()));
        TableColumn<VideoEntry, String> len = textCol("Length", 80, v -> v.durationSec() > 0 ? fmt(v.durationSec()) : "");
        TableColumn<VideoEntry, String> size = textCol("Size", 90, v -> mb(v.compressedSize()));
        TableColumn<VideoEntry, String> saved = textCol("Saved", 70,
                v -> v.savedPercent() > 0 ? String.format("%.0f%%", v.savedPercent()) : "Original");
        name.setCellFactory(c -> privacyCell());
        tags.setCellFactory(c -> privacyCell());
        listTable.getColumns().setAll(List.of(fav, name, tags, len, size, saved));
        listTable.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY_ALL_COLUMNS);

        listTable.getSelectionModel().getSelectedItems().addListener((ListChangeListener<VideoEntry>) c -> {
            if (syncing) return;
            selectedIds.clear();
            for (VideoEntry v : listTable.getSelectionModel().getSelectedItems()) if (v != null) selectedIds.add(v.id());
            syncSelection(false);
        });
        listTable.setRowFactory(tv -> {
            TableRow<VideoEntry> row = new TableRow<>();
            row.setOnMouseClicked(e -> {
                if (e.getButton() == MouseButton.PRIMARY && e.getClickCount() == 2 && !row.isEmpty()
                        && !e.isControlDown() && !e.isShiftDown()) play(row.getItem());
            });
            row.setOnContextMenuRequested(e -> {
                if (row.isEmpty()) return;
                VideoEntry v = row.getItem();
                if (!selectedIds.contains(v.id())) select(v);
                (selectedIds.size() > 1 ? bulkMenu() : menu(v)).show(row, e.getScreenX(), e.getScreenY());
                e.consume();
            });
            return row;
        });
    }

    private static TableColumn<VideoEntry, String> textCol(String title, double w,
            java.util.function.Function<VideoEntry, String> f) {
        TableColumn<VideoEntry, String> c = new TableColumn<>(title);
        c.setPrefWidth(w);
        c.setSortable(false);
        c.setCellValueFactory(d -> new SimpleStringProperty(f.apply(d.getValue())));
        return c;
    }

    /** Text cell that is blurred in privacy mode until the mouse is over its row. */
    private TableCell<VideoEntry, String> privacyCell() {
        return new TableCell<>() {
            {
                tableRowProperty().addListener((o, a, row) -> {
                    if (row != null) row.hoverProperty().addListener((x, y, h) -> blur());
                });
            }
            private void blur() {
                TableRow<?> row = getTableRow();
                setEffect(privacy && !(row != null && row.isHover()) ? new GaussianBlur(6) : null);
            }
            @Override protected void updateItem(String s, boolean empty) {
                super.updateItem(s, empty);
                setText(empty ? null : s);
                blur();
            }
        };
    }

        private Node card(VideoEntry v) {
        Path vp = Path.of(v.path());
        Path th = Media.thumbPath(vp);
        ImageView iv = new ImageView();
        iv.setFitWidth(210); iv.setFitHeight(118); iv.setPreserveRatio(true);
        if (Files.exists(th)) iv.setImage(img(th));

        StackPane pic = new StackPane(iv);
        pic.getStyleClass().add("thumb");
        pic.setMinSize(210, 118); pic.setPrefSize(210, 118); pic.setMaxSize(210, 118);
        Label playIco = new Label("\u25B6"); playIco.getStyleClass().add("play-glyph"); playIco.setVisible(false);
        Label star = badge("\u2605"); star.getStyleClass().add("star"); star.setVisible(v.favorite());
        Label saved = badge(v.savedPercent() > 0 ? String.format("-%.0f%%", v.savedPercent()) : "Original");
        Label dur = badge(v.durationSec() > 0 ? fmt(v.durationSec()) : ""); dur.setVisible(v.durationSec() > 0);
        StackPane.setAlignment(star, Pos.TOP_LEFT);
        StackPane.setAlignment(saved, Pos.TOP_RIGHT);
        StackPane.setAlignment(dur, Pos.BOTTOM_RIGHT);
        for (Node n : List.of(star, saved, dur)) StackPane.setMargin(n, new Insets(6));
        pic.getChildren().addAll(playIco, star, saved, dur);
        if (v.durationSec() > 0 && v.positionMs() > 5000) {
            double f = Math.min(1.0, v.positionMs() / (v.durationSec() * 1000.0));
            Region track = new Region();
            track.setStyle("-fx-background-color: rgba(255,255,255,0.28);");
            track.setMaxHeight(4);
            Region fill = new Region();
            fill.setStyle("-fx-background-color: #409cff;");
            fill.setMaxHeight(4); fill.setMaxWidth(210 * f);
            StackPane.setAlignment(track, Pos.BOTTOM_LEFT);
            StackPane.setAlignment(fill, Pos.BOTTOM_LEFT);
            pic.getChildren().addAll(track, fill);
        }

        Label name = new Label(v.name());
        name.getStyleClass().add("card-title");
        name.setWrapText(true); name.setMaxWidth(210); name.setMinHeight(36); name.setPrefHeight(36);
        name.setAlignment(Pos.TOP_LEFT);
        Label meta = new Label(mb(v.compressedSize()) + "  (was " + mb(v.originalSize()) + ")");
        meta.getStyleClass().add("muted");
        Label tagLbl = new Label(v.tagList().isEmpty() ? " " : "#" + String.join("  #", v.tagList()));
        tagLbl.getStyleClass().add("tagline");
        tagLbl.setMaxWidth(210);

        VBox box = new VBox(6, pic, name, meta, tagLbl);
        box.setPadding(new Insets(8));
        box.setPrefWidth(226); box.setMaxWidth(226);
        box.getStyleClass().add("card");
        box.setUserData(v.id());

        // privacy mode: blurred until the mouse is over the card
        GaussianBlur blur = new GaussianBlur(22);
        if (privacy) {
            iv.setEffect(blur);
            name.setEffect(new GaussianBlur(6));
            tagLbl.setEffect(new GaussianBlur(5));
            pic.setClip(new Rectangle(210, 118));
        }
        box.setOnMouseEntered(e -> {
            playIco.setVisible(true);
            if (privacy) { iv.setEffect(null); name.setEffect(null); tagLbl.setEffect(null); }
        });
        box.setOnMouseExited(e -> {
            playIco.setVisible(false);
            if (privacy) { iv.setEffect(blur); name.setEffect(new GaussianBlur(6)); tagLbl.setEffect(new GaussianBlur(5)); }
        });

        // selection: click, Ctrl+click, Shift+click, double-click to play
        box.setOnMouseClicked(e -> {
            if (e.getButton() != MouseButton.PRIMARY) return;
            if (e.isShiftDown()) { rangeSelect(v); return; }
            if (e.isControlDown()) { toggleSelect(v); return; }
            select(v);
            if (e.getClickCount() == 2) play(v);
        });
        box.setOnContextMenuRequested(e -> {
            if (!selectedIds.contains(v.id())) select(v);
            (selectedIds.size() > 1 ? bulkMenu() : menu(v)).show(box, e.getScreenX(), e.getScreenY());
            e.consume();
        });

        // missing thumbnail / duration (older videos): create them in the background
        if (Files.exists(vp) && (!Files.exists(th) || v.durationSec() == 0)) {
            VaultDb d0 = db;
            bg.submit(() -> {
                try {
                    long d = v.durationSec();
                    if (d == 0) { d = Math.round(Compressor.durationSec(vp)); d0.setDuration(v.id(), d); }
                    Path t = Media.ensureThumb(vp, d);
                    long fd = d;
                    Platform.runLater(() -> {
                        if (t != null) iv.setImage(img(t));
                        if (fd > 0) { dur.setText(fmt(fd)); dur.setVisible(true); }
                    });
                } catch (Exception ignored) { }
            });
        }
        return box;
    }

    private ContextMenu menu(VideoEntry v) {
        MenuItem play = new MenuItem("Play");
        MenuItem fav = new MenuItem(v.favorite() ? "Remove from favorites" : "Add to favorites");
        MenuItem ren = new MenuItem("Rename...");
        MenuItem show = new MenuItem("Show in folder");
        MenuItem del = new MenuItem("Remove...");
        play.setOnAction(e -> play(v));
        fav.setOnAction(e -> { try { db.setFavorite(v.id(), !v.favorite()); } catch (Exception ex) { status.setText(ex.getMessage()); } refresh(); });
        ren.setOnAction(e -> {
            TextInputDialog d = new TextInputDialog(v.name());
            d.setHeaderText("Rename video");
            d.showAndWait().map(String::trim).filter(s -> !s.isEmpty()).ifPresent(s -> {
                try { db.rename(v.id(), s); } catch (Exception ex) { status.setText(ex.getMessage()); }
                refresh();
            });
        });
        show.setOnAction(e -> {
            try {
                if (System.getProperty("os.name").toLowerCase().contains("win"))
                    new ProcessBuilder("explorer.exe", "/select,", v.path()).start();
                else Desktop.getDesktop().open(new File(v.path()).getParentFile());
            } catch (Exception ex) { status.setText(String.valueOf(ex.getMessage())); }
        });
        del.setOnAction(e -> remove(v));
        MenuItem clear = new MenuItem("Clear watch progress");
        clear.setDisable(v.positionMs() <= 0);
        clear.setOnAction(e -> {
            try { db.setProgress(v.id(), 0); } catch (Exception ex) { status.setText(ex.getMessage()); }
            refresh();
        });
        MenuItem tagsItem = new MenuItem("Edit tags...");
        tagsItem.setOnAction(e -> editTags(List.of(v)));
        return new ContextMenu(play, fav, tagsItem, clear, ren, show, new SeparatorMenuItem(), del);
    }
    
    private void play(VideoEntry v) {
        VaultDb d0 = db;
        Player.play(new ArrayList<>(visible), Math.max(0, visible.indexOf(v)), new Player.Listener() {
            @Override public void onProgress(long id, long positionMs) {
                saver.submit(() -> { try { d0.setProgress(id, positionMs); } catch (Exception ignored) { } });
            }
            @Override public void onClosed() {
                saver.submit(() -> Platform.runLater(VaultApp.this::refresh));
            }
        });
    }

    private void remove(VideoEntry v) {
        if (v == null) return;
        var ok = new Alert(Alert.AlertType.CONFIRMATION, "Delete \"" + v.name() + "\" from the vault?").showAndWait();
        if (ok.orElse(ButtonType.CANCEL) != ButtonType.OK) return;
        try {
            Files.deleteIfExists(Path.of(v.path()));
            Files.deleteIfExists(Media.thumbPath(Path.of(v.path())));
            db.delete(v.id());
        } catch (Exception ex) { status.setText(String.valueOf(ex.getMessage())); }
        selected = null;
        refresh();
    }

    // ================= storage folder =================
    /** First run only: videos from the old C: folder can be moved to the new storage folder. */
    private void offerLegacyMove() {
        Path legacy = Config.fallback();
        if (legacy.equals(vaultDir) || !Files.exists(legacy.resolve("vault.db"))) return;
        try {
            VaultDb old = new VaultDb(legacy);
            int n = old.all().size();
            if (n == 0) return;
            var r = new Alert(Alert.AlertType.CONFIRMATION, "Found " + n + " video(s) in " + legacy
                    + ".\nMove them to " + vaultDir + " to free space on C:?").showAndWait();
            if (r.orElse(ButtonType.CANCEL) != ButtonType.OK) return;
            Path target = vaultDir;
            Task<Void> task = new Task<>() {
                @Override protected Void call() throws Exception {
                    migrate(old, legacy, target, this::updateMessage, p -> updateProgress(p, 1.0));
                    return null;
                }
            };
            run(task, "Moved " + n + " video(s) to " + target, null);
        } catch (Exception e) { status.setText(String.valueOf(e.getMessage())); }
    }

    private void changeFolder(Stage stage) {
        DirectoryChooser dc = new DirectoryChooser();
        dc.setTitle("Choose storage folder");
        File f = dc.showDialog(stage);
        if (f == null) return;
        Path target = f.toPath();
        if (target.equals(vaultDir)) return;

        boolean move = false;
        if (!all.isEmpty()) {
            ButtonType mv = new ButtonType("Move videos");
            ButtonType keep = new ButtonType("Don't move");
            var r = new Alert(Alert.AlertType.CONFIRMATION,
                    "Move the existing videos to the new folder?\nMoving large files can take a while.",
                    mv, keep, ButtonType.CANCEL).showAndWait();
            if (r.isEmpty() || r.get() == ButtonType.CANCEL) return;
            move = r.get() == mv;
        }
        VaultDb oldDb = db;
        Path oldDir = vaultDir;
        boolean doMove = move;
        Task<Void> task = new Task<>() {
            @Override protected Void call() throws Exception {
                Files.createDirectories(target);
                if (doMove) migrate(oldDb, oldDir, target, this::updateMessage, p -> updateProgress(p, 1.0));
                Config.save(target);
                return null;
            }
        };
        run(task, "Storage is now " + target, () -> {
            vaultDir = target;
            try { db = new VaultDb(target); } catch (Exception e) { status.setText(String.valueOf(e.getMessage())); }
        });
    }

    /** Moves every video of 'from' into 'target' (files + database rows). Safe to repeat after a failure. */
    private static void migrate(VaultDb from, Path fromDir, Path target,
                                Consumer<String> msg, DoubleConsumer prog) throws Exception {
        Files.createDirectories(target);
        VaultDb dest = new VaultDb(target);
        List<VideoEntry> items = from.all();
        FileStore tgt = Files.getFileStore(target);
        long need = 0;
        for (VideoEntry v : items) {
            Path s = Path.of(v.path());
            if (Files.exists(s) && !Files.getFileStore(s).equals(tgt)) need += Files.size(s);
        }
        if (need > tgt.getUsableSpace())
            throw new IllegalStateException("Not enough free space on the target drive (need " + mb(need) + ").");
        int n = 0;
        for (VideoEntry v : items) {
            msg.accept("Moving " + (n + 1) + " / " + items.size() + ": " + v.name());
            prog.accept((double) n / items.size());
            Path src = Path.of(v.path());
            Path dst = target.resolve(src.getFileName());
            if (Files.exists(src) && !src.equals(dst)) Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
            if (Files.exists(dst)) dest.addFull(v, dst.toString());
            from.delete(v.id());
            n++;
        }
        prog.accept(1.0);
        if (!fromDir.equals(target)) Files.deleteIfExists(fromDir.resolve("vault.db"));
    }

    // ================= required tools =================
    /** At startup: warns clearly if FFmpeg or VLC is missing (the app needs both). */
    private void checkTools() {
        Thread t = new Thread(() -> {
            List<String> missing = new ArrayList<>();
            if (!toolWorks("ffmpeg") || !toolWorks("ffprobe"))
                missing.add("FFmpeg (ffmpeg and ffprobe on the PATH)  ->  winget install Gyan.FFmpeg");
            boolean vlc;
            try { vlc = new NativeDiscovery().discover(); } catch (Throwable e) { vlc = false; }
            if (!vlc) missing.add("VLC media player, 64-bit  ->  videolan.org");
            if (missing.isEmpty()) return;
            Platform.runLater(() -> {
                Alert a = new Alert(Alert.AlertType.WARNING,
                        "Some required tools were not found:\n\n- " + String.join("\n- ", missing)
                        + "\n\nImporting or playing videos will not work until they are installed.\n"
                        + "Restart Video Vault afterwards.");
                a.setHeaderText("Missing tools");
                a.show();
            });
        }, "check-tools");
        t.setDaemon(true); t.start();
    }

    private static boolean toolWorks(String exe) {
        try {
            Process p = new ProcessBuilder(exe, "-version").redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            return p.waitFor() == 0;
        } catch (Exception e) { return false; }
    }

    // ================= yt-dlp =================
    private void checkYtDlp() {
        Thread t = new Thread(() -> {
            boolean ok = Downloader.isInstalled();
            Platform.runLater(() -> {
                ytOk = ok;
                installBtn.setVisible(!ok); installBtn.setManaged(!ok);
                updateLocks();
                if (!ok) status.setText("yt-dlp not found. Click \"Install yt-dlp\" to enable link downloads.");
            });
        }, "check-ytdlp");
        t.setDaemon(true); t.start();
    }

    private void installYtDlp() {
        Task<Void> task = new Task<>() {
            @Override protected Void call() throws Exception {
                updateMessage("Installing yt-dlp (pip)...");
                updateProgress(-1, 1);
                Downloader.install();
                return null;
            }
        };
        run(task, "yt-dlp installed. You can paste a link now.", this::checkYtDlp);
    }

    // ================= import / download (queued) =================
    private void importPaths(List<Path> files) {
        if (taskBusy) { status.setText("Please wait for the current operation to finish."); return; }
        int q = (int) crf.getValue();
        boolean del = delOrig.isSelected(), smart = smartSkip.isSelected();
        Compressor.Encoder enc = selectedEncoder();
        Path dir = vaultDir;
        VaultDb d0 = db;
        for (Path in : files) {
            enqueue("Import: " + in.getFileName(), j ->
                    compressAndStore(d0, dir, in, title(in.getFileName().toString()), q, enc, smart, del, j));
        }
    }

    private Compressor.Encoder selectedEncoder() {
        String s = encoderBox.getValue();
        for (Compressor.Encoder e : Compressor.Encoder.values()) if (e.label.equals(s)) return e;
        return Compressor.Encoder.CPU;
    }

    private void downloadLink() {
        if (taskBusy) { status.setText("Please wait for the current operation to finish."); return; }
        String url = urlField.getText().trim();
        if (!url.startsWith("http")) { status.setText("Please paste a valid link starting with http"); return; }
        int q = (int) crf.getValue();
        boolean smart = smartSkip.isSelected();
        Compressor.Encoder enc = selectedEncoder();
        Path dir = vaultDir;
        VaultDb d0 = db;
        urlField.clear();
        enqueue("Download: " + (url.length() > 60 ? url.substring(0, 57) + "..." : url), j -> {
            Path tmp = Files.createTempDirectory(dir, "dl_");   // temporary download stays on the storage drive
            try {
                j.phase(0, 0.3);                                   // download = first 30% of the bar
                j.state("Downloading...");
                Path f = Downloader.download(url, tmp, j.cancel, j::progress);
                j.phase(0.3, 0.7);                                 // compression = the rest
                j.progress(0);
                return compressAndStore(d0, dir, f, title(f.getFileName().toString()), q, enc, smart, true, j);
            } finally {
                deleteTree(tmp);
            }
        });
    }

    /**
     * Stores 'in' in the vault: compressed, or as the original when compression is pointless (already efficient)
     * or not smaller. 'consumeOriginal' = the source may be moved/deleted afterwards.
     * Returns a short result note for the queue row.
     */
    private static String compressAndStore(VaultDb d0, Path dir, Path in, String name, int q,
                                           Compressor.Encoder enc, boolean smart,
                                           boolean consumeOriginal, Job j) throws Exception {
        long stamp = System.currentTimeMillis();
        long origSize = Files.size(in);
        Path result = dir.resolve("vault_" + stamp + ".mp4");
        String note = null, how = "";
        boolean keepOriginal = false, moved = false;
        try {
            j.cancel.check();
            j.state("Checking...");
            if (smart && Compressor.alreadyEfficient(Compressor.probe(in))) {
                keepOriginal = true;
                note = "kept original (already efficient)";
            } else {
                j.state("Compressing (" + enc.shortName + ")...");
                Compressor.Encoder used = Compressor.compress(in, result, q, enc, j.cancel, j::progress);
                if (used != enc) how = " (GPU failed, used CPU)";
                else if (used != Compressor.Encoder.CPU) how = " (" + used.shortName + ")";
                if (Files.size(result) >= origSize) {            // compression did not help
                    Files.deleteIfExists(result);
                    keepOriginal = true;
                    note = "kept original (not smaller)";
                }
            }
            if (keepOriginal) {
                result = dir.resolve("vault_" + stamp + "." + ext(in));
                if (consumeOriginal) { Files.move(in, result, StandardCopyOption.REPLACE_EXISTING); moved = true; }
                else Files.copy(in, result);
            }
            long outSize = Files.size(result);
            long dur = Math.round(Compressor.durationSec(result));
            try { Media.ensureThumb(result, dur); } catch (Exception ignored) { }
            d0.add(name, origSize, outSize, result.toString(), dur, false);
            if (!keepOriginal) note = String.format("saved %.0f%%", 100.0 * (origSize - outSize) / origSize) + how;
        } catch (Exception e) {
            if (!moved) Files.deleteIfExists(result);              // never delete the user's only copy
            throw e;
        }
        if (!keepOriginal && consumeOriginal) Files.deleteIfExists(in);
        return note;
    }

    // ================= one-off tasks (move storage, install yt-dlp) =================
    private void run(Task<Void> task, String okMsg, Runnable after) {
        taskBusy = true;
        updateLocks();
        bar.progressProperty().bind(task.progressProperty());
        status.textProperty().bind(task.messageProperty());
        Runnable end = () -> {
            bar.progressProperty().unbind(); bar.setProgress(0);
            status.textProperty().unbind();
            taskBusy = false;
            updateLocks();
        };
        task.setOnSucceeded(e -> { end.run(); status.setText(okMsg); if (after != null) after.run(); refresh(); });
        task.setOnFailed(e -> {
            end.run(); status.setText("Failed");
            new Alert(Alert.AlertType.ERROR, String.valueOf(task.getException().getMessage())).show();
            checkYtDlp();
            refresh();
        });
        Thread t = new Thread(task, "job"); t.setDaemon(true); t.start();
    }

    // ================= helpers =================
    private static Image img(Path p) { return new Image(p.toUri().toString(), 420, 0, true, true); }
    private static Label badge(String s) { Label l = new Label(s); l.getStyleClass().add("badge"); return l; }
    private static String title(String file) { return file.replaceFirst("\\.[^.]+$", ""); }
    private static String ext(Path p) { String n = p.getFileName().toString(); return n.substring(n.lastIndexOf('.') + 1).toLowerCase(); }
    private static String mb(long bytes) { return String.format("%.1f MB", bytes / 1_048_576.0); }
    private static String fmt(long s) {
        return s >= 3600 ? String.format("%d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60)
                         : String.format("%02d:%02d", s / 60, s % 60);
    }

    private static void deleteTree(Path dir) {
        try (var s = Files.walk(dir)) {
            s.sorted(Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) { } });
        } catch (Exception ignored) { }
    }

    public static void main(String[] args) { launch(args); }
}