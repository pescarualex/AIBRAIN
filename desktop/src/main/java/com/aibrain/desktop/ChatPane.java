package com.aibrain.desktop;

import com.aibrain.chat.ChatEngine;
import com.aibrain.chat.ChatEngine.Entry;
import com.aibrain.chat.ChatEngine.Route;
import com.aibrain.chat.ChatEngine.ThreadInfo;
import javafx.animation.Animation;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.application.HostServices;
import javafx.application.Platform;
import javafx.concurrent.Worker;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.*;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.ScrollEvent;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.scene.shape.SVGPath;
import javafx.scene.text.FontSmoothingType;
import javafx.scene.web.WebEngine;
import javafx.scene.web.WebView;
import javafx.stage.DirectoryChooser;
import javafx.stage.Window;
import javafx.util.Duration;
import netscape.javascript.JSObject;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The Chat tab: the same project threads as the terminal `dual-cli`, through {@link ChatEngine}.
 * Native controls for project, routing and input; a WebView for the thread, so answers render as
 * Markdown (tables, code) and can be selected and copied.
 */
final class ChatPane extends BorderPane {

    private static final int INITIAL_HISTORY = 200;
    static final double WHEEL_FACTOR = 2.5;
    /** How often the thread is checked for messages from elsewhere (phone, terminal). */
    private static final Duration LIVE_EVERY = Duration.millis(1500);

    private final HostServices host;
    private final PhoneAccess phone;
    private final ToggleButton phoneToggle = new ToggleButton("Telefon");
    private final Button qrButton = new Button("Cod QR");
    private final Timeline live = new Timeline(new KeyFrame(LIVE_EVERY, e -> pollLive()));
    /** Highest seq shown in the thread; live updates fetch what came after it. */
    private int shown;
    private boolean polling;
    private final ExecutorService db = Executors.newSingleThreadExecutor(daemon("aibrain-chat-db"));
    /** Several turns at once: one agent can get a message while the other still works. */
    private final ExecutorService turns = Executors.newCachedThreadPool(daemon("aibrain-chat-turn"));
    private final WebView web = new WebView();
    private final WebEngine page = web.getEngine();
    private final ProjectPicker projects = new ProjectPicker();
    /** What was typed and not sent, per thread: it waits there when another project is shown. */
    private final java.util.Map<Long, String> drafts = new java.util.HashMap<>();
    /** The memory's card is read apart, so a slow database read never holds up the chat's. */
    private final ExecutorService memoryReads = Executors.newSingleThreadExecutor(daemon("aibrain-memory-card"));
    private final Timeline memoryTimer = new Timeline(new KeyFrame(Duration.seconds(4), e -> refreshMemory()));
    private final Button openProject = new Button("Deschide proiect…");
    private final Button newThread = new Button("Fir nou");
    private final Button newSession = new Button("Sesiune nouă");
    // The topic thread's branch (its own worktree): status and git actions.
    private final Label branchInfo = new Label();
    private final Button commitBtn = new Button("Commit");
    private final Button updateBtn = new Button("Aduce main");
    private final Button mergeBtn = new Button("Merge în main");
    private final HBox branchBar = new HBox(10, branchInfo, commitBtn, updateBtn, mergeBtn);
    private final UsagePanel usagePanel = new UsagePanel();
    private final ToggleButton usageToggle = new ToggleButton("Consum");
    private final Label status = new Label();
    private final TextArea input = new TextArea();
    private final Label route = new Label();
    private final Label hint = new Label();
    private final Button send = new Button();
    private final Button stop = new Button();
    private final Bridge bridge = new Bridge();   // strong reference: WebView keeps only a weak one
    private final List<Runnable> afterLoad = new ArrayList<>();
    private boolean pageReady;
    private ChatEngine engine;
    /**
     * Threads opened in this tab, by "root\ntopic": one whose agents still work stays open when another
     * project is shown, so its turn can store its answer (several projects can work at once).
     */
    private final java.util.Map<String, ChatEngine> engines = new java.util.concurrent.ConcurrentHashMap<>();
    /** Turns sent from this tab and not answered yet, per thread id. */
    private final java.util.Map<Long, Integer> sending = new java.util.HashMap<>();
    /** Whether an agent of the shown thread works (from any app), as the last poll found. */
    private volatile boolean working;
    /** Turns started from this tab and not finished yet. */
    private String warning;
    /** Shown while a message of this tab waits in the queue; it goes once nothing waits any more. */
    private static final String QUEUED_HINT = "În coadă: pleacă singur când agentul e liber.";

    static final List<String> TARGETS = List.of("claude", "codex", "both");
    private static final int MIN_ROWS = 3, MAX_ROWS = 6;

    /** Rows the message box shows: its text as wrapped at its width, between MIN_ROWS and MAX_ROWS. */
    private void growInput() {
        double width = input.getWidth() - 28;   // padding and the scroll bar
        if (width <= 0) return;
        javafx.scene.text.Text probe = new javafx.scene.text.Text("X");
        probe.setFont(input.getFont());
        double line = probe.getLayoutBounds().getHeight();
        String t = input.getText() == null ? "" : input.getText();
        probe.setText(t.isEmpty() ? "X" : t.endsWith("\n") ? t + "X" : t);
        probe.setWrappingWidth(width);
        int rows = line <= 0 ? MIN_ROWS : (int) Math.ceil(probe.getLayoutBounds().getHeight() / line - 0.01);
        int want = Math.max(MIN_ROWS, Math.min(MAX_ROWS, rows));
        if (input.getPrefRowCount() != want) input.setPrefRowCount(want);
    }
    private static final String HINT = "Începe cu @claude, @codex sau @both · Tab completează";

    ChatPane(HostServices host, PhoneAccess phone) {
        this.host = host;
        this.phone = phone;
        getStyleClass().add("chat-pane");

        projects.setPrefWidth(300);
        projects.setMinWidth(160);
        projects.onPick(t -> {
            if (engine == null || engine.threadId() != t.id()) openThread(t.root(), t.topic());
        });
        usagePanel.onIndexNow(() -> memoryReads.submit(() -> {
            String said = com.aibrain.chat.MemoryIndexer.start();
            Platform.runLater(() -> status.setText(said));
            refreshMemory();
        }));
        openProject.setOnAction(e -> chooseProject());
        newThread.setOnAction(e -> newThread());
        newThread.setDisable(true);
        newThread.setTooltip(new Tooltip("Alt fir în același proiect, pe alt subiect: Claude și Codex au acolo "
            + "sesiuni și istoric separate (memoria proiectului e comună)."));
        newSession.setOnAction(e -> newSessions());
        newSession.setTooltip(new Tooltip("Claude și Codex pornesc sesiuni noi la următorul mesaj, "
            + "cu ultimele schimburi și memoria AIBRAIN a proiectului. Firul rămâne."));
        status.getStyleClass().add("composer-hint");
        status.setMinWidth(0);
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        usageToggle.setSelected(true);
        usageToggle.setTooltip(new Tooltip("Panoul de consum: context, tokeni și limitele planului"));
        usageToggle.selectedProperty().addListener((o, a, on) -> setLeft(on ? usagePanel : null));
        setLeft(usagePanel);
        phoneToggle.setSelected(phone.onProperty().get());
        phoneToggle.setTooltip(new Tooltip("Chatul de pe telefon (prin Tailscale): pornește serverul web și arată codul QR"));
        phoneToggle.setOnAction(e -> togglePhone());
        phone.onProperty().addListener((o, a, v) -> showPhone(v));
        showPhone(phone.onProperty().get());


        qrButton.setTooltip(new Tooltip("Arată din nou codul QR pentru telefon"));
        qrButton.setOnAction(e -> { if (phone.link() != null) PhoneDialog.show(getScene().getWindow(), phone.link()); });
        HBox bar = new HBox(10, usageToggle, projects, openProject, newThread, status, spacer, phoneToggle, qrButton, routerMenu(), newSession);
        bar.setAlignment(Pos.CENTER_LEFT);
        bar.getStyleClass().add("chat-bar");
        bar.setPadding(new Insets(12, 24, 12, 24));
        branchInfo.getStyleClass().add("branch-info");
        branchInfo.setMaxWidth(Double.MAX_VALUE);
        HBox.setHgrow(branchInfo, Priority.ALWAYS);
        branchBar.getStyleClass().addAll("chat-bar", "branch-bar");
        branchBar.setAlignment(Pos.CENTER_LEFT);
        branchBar.setPadding(new Insets(6, 24, 6, 24));
        branchBar.setVisible(false);
        branchBar.setManaged(false);
        commitBtn.setOnAction(ev -> commitThread());
        updateBtn.setOnAction(ev -> gitAction(ChatEngine::update));
        mergeBtn.setOnAction(ev -> {
            Alert ask = new Alert(Alert.AlertType.CONFIRMATION, "Se face în proiectul principal. La conflict nu se schimbă nimic.",
                ButtonType.CANCEL, ButtonType.OK);
            ask.setHeaderText(mergeBtn.getText() + "?");
            ask.initOwner(getScene().getWindow());
            if (ask.showAndWait().orElse(ButtonType.CANCEL) == ButtonType.OK) gitAction(ChatEngine::merge);
        });
        setTop(new VBox(bar, branchBar));

        web.setContextMenuEnabled(true);
        web.setFontSmoothingType(FontSmoothingType.LCD);   // gray smoothing looks blurry on 1x screens
        web.setMinSize(0, 0);
        page.loadContent(ChatHtml.PAGE);
        page.getLoadWorker().stateProperty().addListener((o, a, s) -> {
            if (s == Worker.State.SUCCEEDED) {
                ((JSObject) page.executeScript("window")).setMember("app", bridge);
                pageReady = true;
                afterLoad.forEach(Runnable::run);
                afterLoad.clear();
            }
        });
        // web is put in the center together with the message box, below.
        // WebView scrolls one wheel notch by ~40 px, which feels slow with 17 px text; scroll further.
        web.addEventFilter(ScrollEvent.SCROLL, e -> {
            if (e.getDeltaY() != 0 && !e.isControlDown() && pageReady) {
                page.executeScript("window.scrollBy(0," + Math.round(-e.getDeltaY() * WHEEL_FACTOR) + ")");
                e.consume();
            }
        });

        input.setPromptText("@claude, @codex sau @both, apoi mesajul…");
        input.setWrapText(true);
        input.setPrefRowCount(MIN_ROWS);
        input.setMinHeight(0);
        // 3 lines at least, growing with the text up to 6; past that it scrolls (TASK-240).
        input.textProperty().addListener((o, a, t) -> growInput());
        input.widthProperty().addListener((o, a, w) -> growInput());
        input.addEventFilter(KeyEvent.KEY_PRESSED, k -> {
            if (k.getCode() == KeyCode.ENTER && !k.isShiftDown()) {
                k.consume();
                submit();
            } else if (k.getCode() == KeyCode.ENTER) {
                // JavaFX's TextArea binds plain Enter to a new line, not Shift+Enter: insert it here.
                k.consume();
                input.replaceSelection("\n");
            } else if (k.getCode() == KeyCode.TAB && !k.isControlDown()) {
                String done = complete(input.getText(), !k.isShiftDown());
                if (done != null) {
                    input.setText(done);
                    input.positionCaret(done.length());
                }
                k.consume();   // never a tab character or a focus jump from the message box
            }
        });
        input.textProperty().addListener((o, a, t) -> { warning = null; showRoute(t); });
        send.setGraphic(arrow());
        send.setTooltip(new Tooltip("Trimite (Enter)"));
        send.getStyleClass().add("send");
        send.setOnAction(e -> submit());
        stop.setGraphic(stopIcon());
        stop.setTooltip(new Tooltip("Oprește agenții care lucrează în acest fir (celelalte proiecte continuă)"));
        stop.getStyleClass().addAll("send", "stop");
        stop.setOnAction(e -> {
            ChatEngine en = engine;
            if (en != null) db.execute(en::stop);
        });
        stop.setVisible(false);
        stop.setManaged(false);
        HBox.setHgrow(input, Priority.ALWAYS);
        HBox box = new HBox(10, input, stop, send);
        box.setAlignment(Pos.BOTTOM_RIGHT);
        box.getStyleClass().add("composer-box");
        input.focusedProperty().addListener((o, a, f) -> {
            if (f) box.getStyleClass().add("focused"); else box.getStyleClass().remove("focused");
        });
        route.getStyleClass().add("route");
        hint.getStyleClass().add("composer-hint");
        hint.setMinWidth(0);
        Label keys = new Label("Enter trimite · Shift+Enter rând nou");
        keys.getStyleClass().add("composer-hint");
        keys.setMinWidth(Region.USE_PREF_SIZE);
        Region gap = new Region();
        HBox.setHgrow(gap, Priority.ALWAYS);
        HBox hints = new HBox(8, route, hint, gap, keys);
        hints.setAlignment(Pos.CENTER_LEFT);
        hints.setPadding(new Insets(0, 4, 0, 4));
        VBox column = new VBox(8, box, hints);
        column.setMaxWidth(900);
        HBox bottom = new HBox(column);
        HBox.setHgrow(column, Priority.ALWAYS);
        bottom.setAlignment(Pos.CENTER);
        bottom.getStyleClass().add("composer");
        bottom.setPadding(new Insets(8, 24, 18, 24));
        // The message box belongs to the thread column, so the usage panel runs the full height.
        VBox.setVgrow(web, Priority.ALWAYS);
        setCenter(new VBox(web, bottom));
        showRoute("");

        setEnabled(false);
        loadProjects(true);
        live.setCycleCount(Animation.INDEFINITE);
        live.play();
        memoryTimer.setCycleCount(Animation.INDEFINITE);
        memoryTimer.play();
        refreshMemory();
    }

    /** The memory's card, every few seconds: a run started anywhere shows its progress. */
    private void refreshMemory() {
        memoryReads.submit(() -> {
            var card = com.aibrain.chat.MemoryIndexer.card();
            Platform.runLater(() -> usagePanel.memory(card));
        });
    }

    // ---- phone (web chat) ----

    private void showPhone(boolean on) {
        phoneToggle.setSelected(on);
        phoneToggle.setText(on ? "Telefon · pornit" : "Telefon");
        if (on) { if (!phoneToggle.getStyleClass().contains("phone-on")) phoneToggle.getStyleClass().add("phone-on"); }
        else phoneToggle.getStyleClass().remove("phone-on");
        qrButton.setVisible(on);
        qrButton.setManaged(on);
    }

    private void togglePhone() {
        if (!phoneToggle.isSelected()) {
            phone.stop(true);
            status.setText("Accesul de pe telefon e oprit.");
            return;
        }
        phoneToggle.setDisable(true);
        status.setText("Pornesc accesul de pe telefon…");
        phone.start(h -> {
            phoneToggle.setDisable(false);
            status.setText(h.https() ? "Telefon: HTTPS prin Tailscale" : "Telefon: prin Tailscale");
            PhoneDialog.show(getScene().getWindow(), h);
        }, ex -> {
            phoneToggle.setDisable(false);
            phoneToggle.setSelected(false);
            status.setText("");
            Alert a = new Alert(Alert.AlertType.WARNING, ex.getMessage(), ButtonType.OK);
            a.initOwner(getScene().getWindow());
            a.setHeaderText("Accesul de pe telefon nu a pornit");
            a.showAndWait();
        });
    }

    // ---- live updates ----

    /**
     * Messages stored from elsewhere (the phone, the terminal) since the last look, and what the
     * working agents (turns of this app: this tab or the phone) have done so far. Runs every 1.5 s;
     * each entry is shown once and goes under its question (see thread.js).
     */
    private void pollLive() {
        ChatEngine e = engine;
        if (e == null || polling || !pageReady) return;
        polling = true;
        int after = shown;
        db.submit(() -> {
            try {
                // Who works first: an answer is stored before its agent counts as done (see ChatServer.thread).
                List<ChatEngine.Queued> waiting = e.queued();
                List<ChatEngine.Live> working = e.live();
                boolean busy = !e.working().isEmpty() || sending(e) > 0;
                List<Entry> fresh = e.count() > after ? e.after(after) : List.of();
                // Rendered here, off the UI thread (the steps can be long).
                List<String> items = new ArrayList<>();
                for (ChatEngine.Live w : working) items.add(item(w.agent(), w.seq(), w.elapsedMs(), w.steps()));
                List<String> queue = new ArrayList<>();
                for (ChatEngine.Queued q : waiting)
                    queue.add("{id:" + q.id() + ",html:" + ChatHtml.js(com.aibrain.chat.ThreadHtml.queued(q)) + "}");
                Platform.runLater(() -> {
                    polling = false;
                    if (engine != e) return;
                    this.working = busy;
                    for (Entry m : fresh) show(m, false);
                    script("running([" + String.join(",", items) + "])");
                    script("queued([" + String.join(",", queue) + "])");
                    if (waiting.isEmpty() && QUEUED_HINT.equals(warning)) warn(null);
                    if (stop.isVisible() != isBusy()) updateBusy();
                    if (!fresh.isEmpty()) {
                        refreshStatus();
                        if (!projects.isShowing()) loadProjects(false);
                    }
                });
            } catch (Exception ex) {
                Platform.runLater(() -> polling = false);
            }
        });
    }

    /** A working agent for the page's running()/pending(): {agent, seq, ms, n, html}. */
    private static String item(String agent, int seq, long ms, List<ChatEngine.Step> steps) {
        return "{agent:" + ChatHtml.js(agent) + ",seq:" + seq + ",ms:" + ms + ",n:" + steps.size()
            + ",html:" + ChatHtml.js(ChatHtml.pending(agent, seq, steps)) + "}";
    }

    /** Show an entry once: an answer in the slot under its question (replacing its placeholder). */
    private void show(Entry m, boolean scroll) {
        if (m.seq() <= 0) {
            add(ChatHtml.entry(m), false);
            return;
        }
        shown = Math.max(shown, m.seq());
        boolean answer = !m.isUser() && !m.isSystem() && m.replyTo() != null;
        script("upsert(" + m.seq() + "," + (answer ? m.replyTo() : "null") + "," + ChatHtml.js(m.author()) + ","
            + ChatHtml.js(ChatHtml.entry(m)) + "," + scroll + ")");
    }

    private static java.util.concurrent.ThreadFactory daemon(String name) {
        return r -> {
            Thread t = new Thread(r, name);
            t.setDaemon(true);
            return t;
        };
    }



    private static SVGPath stopIcon() {
        SVGPath p = new SVGPath();
        p.setContent("M7 7h10v10H7z");
        p.getStyleClass().add("icon-stop");
        return p;
    }

    private static SVGPath arrow() {
        SVGPath p = new SVGPath();
        p.setContent("M5 12h14M13 6l6 6-6 6");
        p.getStyleClass().add("icon");
        return p;
    }

    private static final Pattern PARTIAL = Pattern.compile("^@(\\w*)$");
    private static final Pattern PREFIX =
        Pattern.compile("^@(claude|codex|both)\\b[ \\t]?(.*)$", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    /** The recipient a message starts with ("claude", "codex", "both"), or null. */
    static String target(String text) {
        Matcher m = PREFIX.matcher(text);
        return m.matches() ? m.group(1).toLowerCase() : null;
    }

    /**
     * Tab in the message box: completes a started "@cl" to "@claude ", switches an existing
     * recipient to the next one (Shift+Tab: the previous), and puts "@claude " in front of a
     * message written without one. Null when there is nothing to complete.
     */
    static String complete(String text, boolean forward) {
        Matcher part = PARTIAL.matcher(text);
        if (part.matches()) {
            String p = part.group(1).toLowerCase();
            for (String t : TARGETS) if (t.startsWith(p)) return "@" + t + " ";
            return null;
        }
        Matcher full = PREFIX.matcher(text);
        if (full.matches()) {
            int i = TARGETS.indexOf(full.group(1).toLowerCase());
            String next = TARGETS.get((i + (forward ? 1 : TARGETS.size() - 1)) % TARGETS.size());
            return "@" + next + " " + full.group(2);
        }
        if (text.startsWith("@")) return null;
        return "@" + (forward ? "claude" : "both") + " " + text;
    }

    /** The live "→ Claude" tag and the hint under the message box. */
    private void showRoute(String text) {
        String s = text.stripLeading();
        boolean plan = s.startsWith("/plan ");
        String t = target(plan ? s.substring(6).stripLeading() : s);
        route.getStyleClass().removeAll("route-claude", "route-codex", "route-both");
        route.setVisible(t != null);
        route.setManaged(t != null);
        if (t != null) {
            route.setText((t.equals("both") ? "→ Claude + Codex, în paralel" : "→ " + ChatHtml.name(t))
                + (plan ? " · doar plan, fără modificări" : ""));
            route.getStyleClass().add("route-" + t);
        }
        hint.getStyleClass().remove("warn");
        if (warning != null) {
            hint.setText(warning);
            hint.getStyleClass().add("warn");
        } else {
            hint.setText(t == null ? HINT : "");
        }
    }

    private void warn(String text) {
        warning = text;
        showRoute(input.getText());
    }

    /** Called from the JavaScript in the page. */
    public final class Bridge {
        public void copy(String text) {
            ClipboardContent c = new ClipboardContent();
            c.putString(text);
            Clipboard.getSystemClipboard().setContent(c);
        }
        public void open(String url) {
            if (url != null && (url.startsWith("https://") || url.startsWith("http://"))) host.showDocument(url);
        }
        /** "Cere review lui …": the message goes into the box, to read or change before sending. */
        public void review(String text) {
            if (text == null) return;
            input.setText(text);
            input.positionCaret(text.length());
            input.requestFocus();
        }
        public void diff(String seq) { showDiff(Integer.parseInt(seq)); }
        public void revert(String seq) { revertTurn(Integer.parseInt(seq)); }
        public void rewind(String seq) { rewindTo(Integer.parseInt(seq)); }
        /** "✕ Scoate" on a message waiting in the queue. */
        public void unqueue(String id) {
            ChatEngine e = engine;
            if (e == null) return;
            background(() -> e.cancelQueued(Integer.parseInt(id)), removed -> {
                if (!removed) warn("Mesajul nu mai e în coadă.");
                pollLive();
            });
        }
    }

    // ---- a turn's changes in the project ----

    private void showDiff(int seq) {
        ChatEngine e = engine;
        if (e == null) return;
        background(() -> {
            Entry m = e.entry(seq);
            if (m == null || m.changes() == null) throw new IllegalStateException("răspunsul #" + seq + " nu are modificări înregistrate");
            return ChatHtml.diff(seq, e.diff(seq), m.changes());
        }, html -> script("showDiff(" + seq + "," + ChatHtml.js(html) + ")"));
    }

    /** "↺ Revino înainte de #N": the changes of every later turn are undone, newest first. */
    private void rewindTo(int seq) {
        ChatEngine e = engine;
        if (e == null) return;
        Alert ask = new Alert(Alert.AlertType.CONFIRMATION,
            "Se anulează, de la cel mai nou, modificările tuturor turelor de după #" + seq + ". "
            + "Dacă una nu se poate anula (fișierele ei s-au schimbat între timp), nu se schimbă nimic.",
            ButtonType.CANCEL, ButtonType.OK);
        ask.setHeaderText("Revii la starea proiectului de dinainte de #" + seq + "?");
        ask.initOwner(getScene().getWindow());
        if (ask.showAndWait().orElse(ButtonType.CANCEL) != ButtonType.OK) return;
        db.submit(() -> {
            try {
                ChatEngine.Rewind r = e.rewind(seq);
                Platform.runLater(() -> {
                    for (int s : r.reverted()) script("reverted(" + s + ")");
                    show(r.marker(), true);
                });
            } catch (Exception ex) {
                Platform.runLater(() -> {
                    Alert a = new Alert(Alert.AlertType.WARNING, ex.getMessage(), ButtonType.OK);
                    a.setHeaderText("Proiectul nu a revenit");
                    a.initOwner(getScene().getWindow());
                    a.showAndWait();
                });
            }
        });
    }

    private void revertTurn(int seq) {
        ChatEngine e = engine;
        if (e == null) return;
        Alert ask = new Alert(Alert.AlertType.CONFIRMATION,
            "Fișierele modificate de răspunsul #" + seq + " revin la cum erau înainte de turul lui. "
            + "Dacă între timp le-ai schimbat tu sau alt tur, nu se anulează nimic.", ButtonType.CANCEL, ButtonType.OK);
        ask.setHeaderText("Anulezi modificările turului #" + seq + "?");
        ask.initOwner(getScene().getWindow());
        if (ask.showAndWait().orElse(ButtonType.CANCEL) != ButtonType.OK) return;
        db.submit(() -> {
            try {
                Entry marker = e.revert(seq);
                Platform.runLater(() -> {
                    script("reverted(" + seq + ")");
                    show(marker, true);
                });
            } catch (Exception ex) {
                Platform.runLater(() -> {
                    Alert a = new Alert(Alert.AlertType.WARNING, ex.getMessage(), ButtonType.OK);
                    a.setHeaderText("Modificările nu au fost anulate");
                    a.initOwner(getScene().getWindow());
                    a.showAndWait();
                });
            }
        });
    }

    // ---- page helpers (FX thread) ----

    private void script(String js) {
        if (pageReady) page.executeScript(js);
        else afterLoad.add(() -> page.executeScript(js));
    }

    private void add(String html, boolean force) {
        script("add(" + ChatHtml.js(html) + "," + force + ")");
    }

    // ---- projects ----

    private void loadProjects(boolean openFirst) {
        background(ChatEngine::threads, list -> {
            ThreadInfo current = projects.value();
            // The open thread wins (a new topic is not yet the picker's value).
            long want = engine != null ? engine.threadId() : current != null ? current.id() : -1;
            projects.items(list);
            if (want >= 0) {
                for (ThreadInfo t : list) if (t.id() == want) projects.show(t);
            } else if (openFirst && !list.isEmpty()) {
                projects.show(list.get(0));   // the most recently used thread
                openThread(list.get(0).root(), list.get(0).topic());
            } else if (list.isEmpty()) {
                script("clearLog(" + ChatHtml.js("<div class=\"empty\">Deschide un proiect pentru a începe un fir.</div>") + ")");
            }
        });
    }

    private void chooseProject() {
        DirectoryChooser chooser = new DirectoryChooser();
        chooser.setTitle("Alege proiectul (repo-ul git)");
        if (engine != null) chooser.setInitialDirectory(engine.root().toFile().getParentFile());
        Window w = getScene() == null ? null : getScene().getWindow();
        File dir = chooser.showDialog(w);
        if (dir != null) open(dir.toPath());
    }

    /** A new thread of the open project, on a topic asked for here. */
    private void newThread() {
        ChatEngine e = engine;
        if (e == null || opening) return;
        TextInputDialog ask = new TextInputDialog();
        ask.setTitle("Fir nou");
        ask.setHeaderText("Fir nou în " + e.root().getFileName());
        ask.setContentText("Subiect:");
        ask.initOwner(getScene().getWindow());
        String topic = ask.showAndWait().map(String::strip).orElse("");
        if (!topic.isEmpty()) open(e.root(), topic);
    }

    private void open(Path dir) {
        open(dir, "");
    }

    /** The thread of {@code dir}'s project on {@code topic} ('' = the main one), created when missing. */
    private void open(Path dir, String topic) {
        if (opening) return;
        opening = true;
        setEnabled(false);
        status.setText("Se deschide…");
        ChatEngine previous = engine;
        if (previous != null) {
            // What was typed here waits for this thread; the next one shows its own.
            if (input.getText().isBlank()) drafts.remove(previous.threadId());
            else drafts.put(previous.threadId(), input.getText());
        }
        input.clear();
        engine = null;
        working = false;
        background(() -> {
            // The thread left stays open while its agents work: their answers are stored through it.
            if (previous != null && previous.working().isEmpty() && sending(previous) == 0) {
                engines.values().removeIf(v -> v == previous);
                previous.close();
            }
            ChatEngine e = engines.get(key(dir, topic));
            if (e == null) {
                e = ChatEngine.open(dir, topic);
                ChatEngine known = engines.putIfAbsent(key(e.root(), e.topic()), e);
                if (known != null) {
                    e.close();
                    e = known;
                }
                engines.put(key(dir, topic), e);
            }
            List<Entry> entries = e.last(INITIAL_HISTORY);
            int count = e.count();
            // Markdown for up to 200 answers: render here, off the UI thread.
            StringBuilder html = new StringBuilder();
            if (count > entries.size())
                html.append("<div class=\"marker\"><span>").append(count - entries.size())
                    .append(" mesaje mai vechi nu sunt afișate</span></div>");
            html.append(ChatHtml.thread(entries));
            if (entries.isEmpty())
                html.append("<div class=\"empty\" id=\"empty\">Fir nou pentru ").append(ChatHtml.escape(e.root().toString()
                        + (e.topic().isEmpty() ? "" : " · " + e.topic())))
                    .append(".<br>Scrie @claude, @codex sau @both și primul mesaj.</div>");
            return new Opened(e, html.toString(), count, entries);
        }, o -> {
            opening = false;
            engine = o.engine();
            shown = o.count();
            script("clearLog(" + ChatHtml.js(o.html()) + ");window.scrollTo(0,document.body.scrollHeight)");
            setEnabled(true);
            refreshStatus();
            loadProjects(false);
            String draft = drafts.remove(o.engine().threadId());
            if (draft != null && input.getText().isBlank()) {
                input.setText(draft);
                input.positionCaret(draft.length());
            }
            input.requestFocus();
            String[] next = openNext;
            openNext = null;
            if (next != null) openThread(next[0], next[1]);
        });
    }

    private record Opened(ChatEngine engine, String html, int count, List<Entry> entries) {}

    /** A thread being opened (the project list stays usable while agents work elsewhere). */
    private boolean opening;

    private static String key(Path dir, String topic) {
        return dir.toAbsolutePath().normalize() + "\n" + (topic == null ? "" : topic.strip());
    }

    /** Turns sent from this tab to {@code e}'s thread and not answered yet. */
    private synchronized int sending(ChatEngine e) {
        return sending.getOrDefault(e.threadId(), 0);
    }

    private synchronized void sending(ChatEngine e, int delta) {
        sending.merge(e.threadId(), delta, Integer::sum);
        if (sending.get(e.threadId()) <= 0) sending.remove(e.threadId());
    }

    // ---- sending ----

    /** A thread command; {@code restore}: what goes back in the empty box if it fails (null: nothing). */
    private void runCommand(String command, String restore) {
        // /check sets the project's check; !cmd runs in the thread's folder (its line comes when it ends).
        ChatEngine e = engine;
        if (e == null) return;
        db.submit(() -> {
            try {
                Entry line = e.command(command);
                Platform.runLater(() -> {
                    if (line != null) show(line, true);
                    if (engine == e) refreshStatus();   // the router's card says whether it is on
                });
            } catch (Exception ex) {
                Platform.runLater(() -> {
                    if (restore != null) giveBack(e, restore);
                    warn(ex.getMessage());
                });
            }
        });
    }

    /** The router: mode, a preview for the typed message, the thread's task and the indicators. */
    private MenuButton routerMenu() {
        MenuButton menu = new MenuButton("Router");
        MenuItem preview = new MenuItem("Ce ar alege pentru mesajul scris");
        preview.setOnAction(e -> {
            String typed = input.getText().strip();
            if (typed.isEmpty()) warn("Scrie întâi mesajul, apoi cere preview.");
            else runCommand("/router preview " + typed, null);
        });
        menu.getItems().addAll(item("Manual (mereu modelul tău)", "/router off"), item("Shadow (doar înregistrează)", "/router shadow"),
            item("Adaptiv (lucrul obișnuit pe un model mai ieftin)", "/router adaptive"), item("Stare", "/router status"),
            new SeparatorMenuItem(), preview, item("Task și buget", "/task"), item("KPI", "/kpi"));
        return menu;
    }

    private MenuItem item(String label, String command) {
        MenuItem item = new MenuItem(label);
        item.setOnAction(e -> runCommand(command, null));
        return item;
    }

    /** A message that could not go: back in its thread's box, or kept for it if another thread is shown. */
    private void giveBack(ChatEngine e, String text) {
        if (engine == e) {
            if (input.getText().isBlank()) input.setText(text);
        } else {
            drafts.putIfAbsent(e.threadId(), text);
        }
    }

    private void submit() {
        if (engine == null) return;
        String raw = input.getText().strip();
        if (raw.isEmpty()) return;
        if (ChatEngine.isCommand(raw)) {
            input.clear();
            runCommand(raw, raw);
            return;
        }
        Route r = ChatEngine.parse(raw);
        if (r == null) {
            warn(target(raw) != null ? "După destinatar scrie și mesajul."
                : "Începe mesajul cu @claude, @codex sau @both. Tab îl adaugă.");
            return;
        }
        ChatEngine e = engine;
        // A recipient still working (or with a message waiting): this one waits in the queue and goes by itself.
        ChatEngine.Claim claim;
        try {
            claim = e.claimOrQueue(r);
        } catch (ChatEngine.BusyException ex) {
            warn(ex.getMessage());
            return;
        }
        input.clear();
        if (claim.queued() > 0) {
            warn(QUEUED_HINT);
            pollLive();
            return;
        }
        sending(e, 1);
        working = true;
        updateBusy();
        script("removeId('empty')");
        turns.submit(() -> {
            try {
                // Another thread may be shown by the time these come: it gets them when opened again.
                e.send(claim, r, new ChatEngine.Listener() {
                    @Override public void sent(Entry m) {
                        Platform.runLater(() -> {
                            if (engine != e) return;
                            show(m, true);
                            for (String a : r.recipients()) script("pending(" + item(a, m.seq(), 0, List.of()) + ")");
                        });
                    }
                    @Override public void reply(Entry reply) {
                        Platform.runLater(() -> {
                            if (engine == e) show(reply, false);
                        });
                    }
                });
            } catch (ChatEngine.BusyException ex) {
                // Taken by a turn from the phone a moment ago: nothing was stored, give the text back.
                Platform.runLater(() -> {
                    giveBack(e, raw);
                    if (engine == e) warn(ex.getMessage());
                });
            } catch (Exception ex) {
                Platform.runLater(() -> {
                    if (engine == e) add("<div class=\"error\">Eroare: " + ChatHtml.escape(String.valueOf(ex.getMessage()))
                        + "</div>", true);
                });
            } finally {
                sending(e, -1);
                Platform.runLater(() -> {
                    updateBusy();
                    refreshStatus();
                    loadProjects(false);
                });
            }
        });
    }

    private void newSessions() {
        if (isBusy() || engine == null) return;
        ChatEngine e = engine;
        background(e::newSessions, marker -> {
            show(marker, true);
            refreshStatus();
        });
    }

    // ---- the topic thread's branch ----

    private interface GitAction {
        Entry run(ChatEngine e) throws Exception;
    }

    private void refreshBranch() {
        ChatEngine e = engine;
        if (e == null || e.branch() == null) {
            branchBar.setVisible(false);
            branchBar.setManaged(false);
            return;
        }
        background(e::gitStatus, s -> {
            if (engine != e) return;
            branchBar.setVisible(true);
            branchBar.setManaged(true);
            branchInfo.setText("⎇ " + s.branch() + "  ·  " + (s.dirty() > 0 ? s.dirty() + " fișiere necomise" : "tot e comis")
                + "  ·  " + s.ahead() + " commit-uri peste " + s.base() + (s.behind() > 0 ? ", " + s.behind() + " în urmă" : ""));
            updateBtn.setText("Aduce " + s.base());
            mergeBtn.setText("Merge în " + s.base());
            commitBtn.setDisable(s.dirty() == 0);
            updateBtn.setDisable(s.behind() == 0 || s.dirty() > 0);
            mergeBtn.setDisable(s.ahead() == 0 || s.dirty() > 0);
        });
    }

    private void commitThread() {
        ChatEngine e = engine;
        if (e == null) return;
        TextInputDialog ask = new TextInputDialog(e.topic());
        ask.setTitle("Commit");
        ask.setHeaderText("Commit pe " + e.branch());
        ask.setContentText("Mesaj:");
        ask.initOwner(getScene().getWindow());
        String m = ask.showAndWait().map(String::strip).orElse("");
        if (!m.isEmpty()) gitAction(x -> x.commit(m));
    }

    /** A git action of the thread: its line shows in the thread; a refusal says why. */
    private void gitAction(GitAction action) {
        ChatEngine e = engine;
        if (e == null) return;
        db.submit(() -> {
            try {
                Entry note = action.run(e);
                Platform.runLater(() -> {
                    show(note, true);
                    refreshBranch();
                });
            } catch (Exception ex) {
                Platform.runLater(() -> {
                    Alert a = new Alert(Alert.AlertType.WARNING, ex.getMessage(), ButtonType.OK);
                    a.setHeaderText("Nu s-a făcut");
                    a.initOwner(getScene().getWindow());
                    a.showAndWait();
                    refreshBranch();
                });
            }
        });
    }

    private void refreshStatus() {
        refreshBranch();
        ChatEngine e = engine;
        if (e == null) return;
        background(() -> new Snapshot(e.status(), e.usage(), e.routerCard(), e.journalCard(), e.routerState()), s -> {
            status.setText("");
            usagePanel.show(s.usage(), s.status(), s.router(), s.journal(), s.state());
        });
    }

    private record Snapshot(List<ChatEngine.AgentStatus> status, List<ChatEngine.AgentUsage> usage,
                            List<com.aibrain.chat.RouterCard.Section> router,
                            List<com.aibrain.chat.RouterCard.Section> journal,
                            com.aibrain.chat.RouterCard.State state) {}

    /**
     * While agents work (from this tab or the phone), Stop shows next to the send button; sending
     * stays open, so the agent that is free can get the next message.
     */
    private void updateBusy() {
        boolean any = isBusy();
        stop.setVisible(any);
        stop.setManaged(any);
        setEnabled(engine != null);
    }

    private void setEnabled(boolean on) {
        boolean busy = isBusy();
        input.setDisable(!on);
        send.setDisable(!on);
        newSession.setDisable(!on || busy);
        // Another project (or thread) can be opened while agents work: they go on in the background.
        openProject.setDisable(opening);
        newThread.setDisable(opening || engine == null);
    }

    /**
     * An agent of the shown thread is working (a turn from this tab, the phone or a terminal), as the
     * last poll found; no database work here, it runs on the UI thread.
     */
    boolean isBusy() {
        ChatEngine e = engine;
        return e != null && (working || sending(e) > 0);
    }

    /** Whether thread {@code id} is the one on screen. */
    boolean showing(long id) {
        ChatEngine e = engine;
        return e != null && e.threadId() == id;
    }

    /** Show the thread of {@code root} on {@code topic} (a notification was clicked). */
    void openThread(String root, String topic) {
        ChatEngine e = engine;
        if (e != null && e.root().toString().equals(root) && e.topic().equals(topic)) return;
        if (opening) {
            openNext = new String[]{root, topic};   // after the thread being opened now
            return;
        }
        open(Path.of(root), topic);
    }

    /** A thread asked for while another was opening: opened right after it. */
    private String[] openNext;

    /**
     * An agent works on a turn of this app (any thread): it stops when the app closes. Turns of the
     * phone service go on. Runs on the UI thread at close: no waiting on the database.
     */
    boolean busyHere() {
        synchronized (this) {
            if (!sending.isEmpty()) return true;
        }
        for (ChatEngine e : engines.values()) if (!e.workingHere().isEmpty()) return true;
        return false;
    }

    /** Close the thread; running agents are stopped by the chat's shutdown hook when the app exits. */
    void close() {
        live.stop();
        db.shutdownNow();
        turns.shutdownNow();
        java.util.Set<ChatEngine> all = new HashSet<>(engines.values());
        if (engine != null) all.add(engine);
        for (ChatEngine e : all) {
            try {
                e.close();
            } catch (Exception ignore) {
                // closing anyway
            }
        }
    }

    @FunctionalInterface private interface Checked<T> { T get() throws Exception; }

    private <T> void background(Checked<T> action, Consumer<T> done) {
        db.submit(() -> {
            try {
                T v = action.get();
                Platform.runLater(() -> done.accept(v));
            } catch (Exception ex) {
                Platform.runLater(() -> {
                    opening = false;
                    status.setText("Eroare: " + ex.getMessage());
                    setEnabled(engine != null);
                });
            }
        });
    }
}
