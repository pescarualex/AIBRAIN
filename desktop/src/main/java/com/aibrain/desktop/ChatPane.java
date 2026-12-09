package com.aibrain.desktop;

import com.aibrain.chat.ChatEngine;
import com.aibrain.chat.ChatEngine.Entry;
import com.aibrain.chat.ChatEngine.Route;
import com.aibrain.chat.ChatEngine.ThreadInfo;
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
import javafx.scene.paint.Color;
import javafx.scene.shape.Circle;
import javafx.scene.shape.SVGPath;
import javafx.scene.text.FontSmoothingType;
import javafx.scene.web.WebEngine;
import javafx.scene.web.WebView;
import javafx.stage.DirectoryChooser;
import javafx.stage.Window;
import netscape.javascript.JSObject;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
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
    private static final double WHEEL_FACTOR = 2.5;

    private final HostServices host;
    private final ExecutorService db = Executors.newSingleThreadExecutor(daemon("aibrain-chat-db"));
    private final ExecutorService turns = Executors.newSingleThreadExecutor(daemon("aibrain-chat-turn"));
    private final WebView web = new WebView();
    private final WebEngine page = web.getEngine();
    private final ComboBox<ThreadInfo> projects = new ComboBox<>();
    private final Button openProject = new Button("Deschide proiect…");
    private final Button newSession = new Button("Sesiune nouă");
    private final Label status = new Label();
    private final Label claudeChip = chip("#E0656F"), codexChip = chip("#5B8EF0");
    private final TextArea input = new TextArea();
    private final Label route = new Label();
    private final Label hint = new Label();
    private final Button send = new Button();
    private final Bridge bridge = new Bridge();   // strong reference: WebView keeps only a weak one
    private final List<Runnable> afterLoad = new ArrayList<>();
    private boolean pageReady;
    private ChatEngine engine;
    private boolean busy;
    private String warning;

    static final List<String> TARGETS = List.of("claude", "codex", "both");
    private static final String HINT = "Începe cu @claude, @codex sau @both · Tab completează";

    ChatPane(HostServices host) {
        this.host = host;
        getStyleClass().add("chat-pane");

        projects.setPromptText("Alege un proiect");
        projects.setPrefWidth(300);
        projects.setMinWidth(160);
        projects.setButtonCell(projectCell());
        projects.setCellFactory(lv -> projectCell());
        projects.setOnAction(e -> {
            ThreadInfo t = projects.getValue();
            if (t != null && (engine == null || !engine.root().toString().equals(t.root()))) open(Path.of(t.root()));
        });
        openProject.setOnAction(e -> chooseProject());
        newSession.setOnAction(e -> newSessions());
        newSession.setTooltip(new Tooltip("Claude și Codex pornesc sesiuni noi la următorul mesaj, "
            + "cu ultimele schimburi și memoria AIBRAIN a proiectului. Firul rămâne."));
        status.getStyleClass().add("composer-hint");
        status.setMinWidth(0);
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        HBox bar = new HBox(10, projects, openProject, status, spacer, claudeChip, codexChip, newSession);
        bar.setAlignment(Pos.CENTER_LEFT);
        bar.getStyleClass().add("chat-bar");
        bar.setPadding(new Insets(12, 24, 12, 24));
        setTop(bar);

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
        setCenter(web);
        // WebView scrolls one wheel notch by ~40 px, which feels slow with 17 px text; scroll further.
        web.addEventFilter(ScrollEvent.SCROLL, e -> {
            if (e.getDeltaY() != 0 && !e.isControlDown() && pageReady) {
                page.executeScript("window.scrollBy(0," + Math.round(-e.getDeltaY() * WHEEL_FACTOR) + ")");
                e.consume();
            }
        });

        input.setPromptText("@claude, @codex sau @both, apoi mesajul…");
        input.setWrapText(true);
        input.setPrefRowCount(2);
        input.setMinHeight(0);
        input.addEventFilter(KeyEvent.KEY_PRESSED, k -> {
            if (k.getCode() == KeyCode.ENTER && !k.isShiftDown()) {
                k.consume();
                submit();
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
        send.setOnAction(e -> {
            if (busy) ChatEngine.cancel(); else submit();
        });
        HBox.setHgrow(input, Priority.ALWAYS);
        HBox box = new HBox(10, input, send);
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
        setBottom(bottom);
        showRoute("");

        setEnabled(false);
        loadProjects(true);
    }

    private static java.util.concurrent.ThreadFactory daemon(String name) {
        return r -> {
            Thread t = new Thread(r, name);
            t.setDaemon(true);
            return t;
        };
    }

    private static ListCell<ThreadInfo> projectCell() {
        return new ListCell<>() {
            @Override protected void updateItem(ThreadInfo t, boolean empty) {
                super.updateItem(t, empty);
                setText(empty || t == null ? null : Path.of(t.root()).getFileName() + "  ·  " + t.messages() + " mesaje");
                setTooltip(empty || t == null ? null : new Tooltip(t.root()));
            }
        };
    }

    private static Label chip(String color) {
        Label l = new Label();
        l.getStyleClass().add("agent-chip");
        l.setGraphic(new Circle(4, Color.web(color)));
        l.setMinWidth(Region.USE_PREF_SIZE);
        return l;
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
        String t = target(text.stripLeading());
        route.getStyleClass().removeAll("route-claude", "route-codex", "route-both");
        route.setVisible(t != null);
        route.setManaged(t != null);
        if (t != null) {
            route.setText(t.equals("both") ? "→ Claude + Codex, în paralel" : "→ " + ChatHtml.name(t));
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
            ThreadInfo current = projects.getValue();
            projects.getItems().setAll(list);
            if (current != null) {
                for (ThreadInfo t : list) if (t.root().equals(current.root())) projects.setValue(t);
            } else if (openFirst && !list.isEmpty()) {
                projects.setValue(list.get(0));   // the most recently used thread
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

    private void open(Path dir) {
        if (busy) return;
        setEnabled(false);
        status.setText("Se deschide…");
        ChatEngine previous = engine;
        engine = null;
        background(() -> {
            if (previous != null) previous.close();
            ChatEngine e = ChatEngine.open(dir);
            List<Entry> entries = e.last(INITIAL_HISTORY);
            int count = e.count();
            // Markdown for up to 200 answers: render here, off the UI thread.
            StringBuilder html = new StringBuilder();
            if (count > entries.size())
                html.append("<div class=\"marker\"><span>").append(count - entries.size())
                    .append(" mesaje mai vechi nu sunt afișate</span></div>");
            for (Entry m : entries) html.append(ChatHtml.entry(m));
            if (entries.isEmpty())
                html.append("<div class=\"empty\" id=\"empty\">Fir nou pentru ").append(ChatHtml.escape(e.root().toString()))
                    .append(".<br>Scrie @claude, @codex sau @both și primul mesaj.</div>");
            return new Opened(e, html.toString());
        }, o -> {
            engine = o.engine();
            script("clearLog(" + ChatHtml.js(o.html()) + ");window.scrollTo(0,document.body.scrollHeight)");
            setEnabled(true);
            refreshStatus();
            loadProjects(false);
            input.requestFocus();
        });
    }

    private record Opened(ChatEngine engine, String html) {}

    // ---- sending ----

    private void submit() {
        if (engine == null) return;
        if (busy) {
            warn("Agenții lucrează încă. Mesajul rămâne aici; îl poți trimite după răspuns sau după Oprește.");
            return;
        }
        String raw = input.getText().strip();
        if (raw.isEmpty()) return;
        Route r = ChatEngine.parse(raw);
        if (r == null) {
            warn(target(raw) != null ? "După destinatar scrie și mesajul."
                : "Începe mesajul cu @claude, @codex sau @both. Tab îl adaugă.");
            return;
        }
        input.clear();
        ChatEngine e = engine;
        setBusy(true);
        script("removeId('empty')");
        turns.submit(() -> {
            try {
                e.send(r, new ChatEngine.Listener() {
                    @Override public void sent(Entry m) {
                        Platform.runLater(() -> {
                            StringBuilder html = new StringBuilder(ChatHtml.entry(m));
                            for (String a : r.recipients()) html.append(ChatHtml.pending(a, m.seq()));
                            add(html.toString(), true);
                        });
                    }
                    @Override public void reply(Entry reply) {
                        Platform.runLater(() -> {
                            script("replaceId('p-" + reply.author() + "-" + reply.replyTo() + "',"
                                + ChatHtml.js(ChatHtml.entry(reply)) + ")");
                        });
                    }
                });
            } catch (Exception ex) {
                Platform.runLater(() -> add("<div class=\"error\">Eroare: " + ChatHtml.escape(String.valueOf(ex.getMessage()))
                    + "</div>", true));
            } finally {
                Platform.runLater(() -> {
                    setBusy(false);
                    refreshStatus();
                    loadProjects(false);
                });
            }
        });
    }

    private void newSessions() {
        if (busy || engine == null) return;
        ChatEngine e = engine;
        background(e::newSessions, marker -> {
            add(ChatHtml.entry(marker), true);
            refreshStatus();
        });
    }

    private void refreshStatus() {
        ChatEngine e = engine;
        if (e == null) return;
        background(e::status, list -> {
            status.setText("");
            for (ChatEngine.AgentStatus s : list) {
                Label chip = s.agent().equals("claude") ? claudeChip : codexChip;
                String name = ChatHtml.name(s.agent());
                chip.setText(s.sessionId() != null ? name + " · sesiune activă"
                    : s.deliveredSeq() > 0 ? name + " · sesiune nouă la următorul mesaj" : name + " · fără sesiune");
                chip.setTooltip(new Tooltip(s.describe()));
            }
        });
    }

    /** While agents work, the send button stops them and the box stays open for the next message. */
    private void setBusy(boolean on) {
        busy = on;
        send.setGraphic(on ? stopIcon() : arrow());
        send.setTooltip(new Tooltip(on ? "Oprește agenții" : "Trimite (Enter)"));
        if (on) send.getStyleClass().add("stop"); else send.getStyleClass().remove("stop");
        setEnabled(engine != null);
    }

    private void setEnabled(boolean on) {
        input.setDisable(!on);
        send.setDisable(!on);
        newSession.setDisable(!on || busy);
        projects.setDisable(busy);
        openProject.setDisable(busy);
    }

    boolean isBusy() { return busy; }

    /** Close the thread; running agents are stopped by the chat's shutdown hook when the app exits. */
    void close() {
        db.shutdownNow();
        turns.shutdownNow();
        try {
            if (engine != null) engine.close();
        } catch (Exception ignore) {
            // closing anyway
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
                    status.setText("Eroare: " + ex.getMessage());
                    setEnabled(engine != null && !busy);
                });
            }
        });
    }
}
