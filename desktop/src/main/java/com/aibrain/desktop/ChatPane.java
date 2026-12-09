package com.aibrain.desktop;

import com.aibrain.chat.ChatEngine;
import com.aibrain.chat.ChatEngine.Entry;
import com.aibrain.chat.ChatEngine.Route;
import com.aibrain.chat.ChatEngine.ThreadInfo;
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
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.scene.web.WebEngine;
import javafx.scene.web.WebView;
import javafx.stage.DirectoryChooser;
import javafx.stage.Window;
import javafx.util.Duration;
import netscape.javascript.JSObject;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * The Chat tab: the same project threads as the terminal `dual-cli`, through {@link ChatEngine}.
 * Native controls for project, routing and input; a WebView for the thread, so answers render as
 * Markdown (tables, code) and can be selected and copied.
 */
final class ChatPane extends BorderPane {

    private static final int INITIAL_HISTORY = 200;

    private final HostServices host;
    private final ExecutorService db = Executors.newSingleThreadExecutor(daemon("aibrain-chat-db"));
    private final ExecutorService turns = Executors.newSingleThreadExecutor(daemon("aibrain-chat-turn"));
    private final WebView web = new WebView();
    private final WebEngine page = web.getEngine();
    private final ComboBox<ThreadInfo> projects = new ComboBox<>();
    private final Button openProject = new Button("Deschide proiect…");
    private final Button newSession = new Button("Sesiune nouă");
    private final Label status = new Label();
    private final Label working = new Label();
    private final TextArea input = new TextArea();
    private final ToggleGroup target = new ToggleGroup();
    private final ToggleButton toClaude = new ToggleButton("Claude"), toCodex = new ToggleButton("Codex"),
        toBoth = new ToggleButton("Ambii");
    private final Button send = new Button("Trimite");
    private final Bridge bridge = new Bridge();   // strong reference: WebView keeps only a weak one
    private final List<Runnable> afterLoad = new ArrayList<>();
    private boolean pageReady;
    private ChatEngine engine;
    private boolean busy;
    private Timeline clock;

    ChatPane(HostServices host) {
        this.host = host;
        getStyleClass().add("chat-pane");

        projects.setPromptText("Alege un proiect");
        projects.setPrefWidth(420);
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
        status.getStyleClass().add("stats");
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        HBox bar = new HBox(10, projects, openProject, newSession, spacer, status);
        bar.setAlignment(Pos.CENTER_LEFT);
        bar.getStyleClass().add("topbar");
        bar.setPadding(new Insets(10, 14, 10, 16));
        setTop(bar);

        web.setContextMenuEnabled(true);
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

        for (ToggleButton b : List.of(toClaude, toCodex, toBoth)) {
            b.setToggleGroup(target);
            b.getStyleClass().add("target");
        }
        toClaude.getStyleClass().add("target-claude");
        toCodex.getStyleClass().add("target-codex");
        toBoth.getStyleClass().add("target-both");
        toClaude.setSelected(true);
        // Keep one target selected at all times.
        target.selectedToggleProperty().addListener((o, a, b) -> { if (b == null) a.setSelected(true); });

        input.setPromptText("Scrie mesajul… Enter trimite, Shift+Enter rând nou. "
            + "Poți începe și cu @claude, @codex sau @both.");
        input.setWrapText(true);
        input.setPrefRowCount(3);
        input.setOnKeyPressed(k -> {
            if (k.getCode() == KeyCode.ENTER && !k.isShiftDown()) {
                k.consume();
                submit();
            }
        });
        send.setDefaultButton(false);
        send.getStyleClass().add("send");
        send.setOnAction(e -> submit());
        working.getStyleClass().add("stats");
        HBox targets = new HBox(6, new Label("Către:"), toClaude, toCodex, toBoth, working);
        targets.setAlignment(Pos.CENTER_LEFT);
        HBox.setHgrow(input, Priority.ALWAYS);
        HBox row = new HBox(10, input, send);
        row.setAlignment(Pos.BOTTOM_RIGHT);
        VBox bottom = new VBox(8, targets, row);
        bottom.getStyleClass().add("composer");
        bottom.setPadding(new Insets(10, 14, 12, 16));
        setBottom(bottom);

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
                setText(empty || t == null ? null
                    : Path.of(t.root()).getFileName() + "  ·  " + t.messages() + " mesaje  ·  " + t.root());
            }
        };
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
            return new Opened(e, e.last(INITIAL_HISTORY), e.count());
        }, o -> {
            engine = o.engine();
            StringBuilder html = new StringBuilder();
            if (o.count() > o.entries().size())
                html.append("<div class=\"marker\">").append(o.count() - o.entries().size())
                    .append(" mesaje mai vechi nu sunt afișate</div>");
            for (Entry e : o.entries()) html.append(ChatHtml.entry(e));
            if (o.entries().isEmpty())
                html.append("<div class=\"empty\" id=\"empty\">Fir nou pentru ").append(ChatHtml.escape(o.engine().root().toString()))
                    .append(". Alege destinatarul și scrie primul mesaj.</div>");
            script("clearLog(" + ChatHtml.js(html.toString()) + ");window.scrollTo(0,document.body.scrollHeight)");
            setEnabled(true);
            refreshStatus();
            loadProjects(false);
            input.requestFocus();
        });
    }

    private record Opened(ChatEngine engine, List<Entry> entries, int count) {}

    // ---- sending ----

    private void submit() {
        if (busy || engine == null) return;
        String raw = input.getText().strip();
        if (raw.isEmpty()) return;
        Route route = raw.startsWith("@") ? ChatEngine.parse(raw) : null;
        if (raw.startsWith("@") && route == null) {
            status.setText("După @claude, @codex sau @both trebuie să urmeze mesajul.");
            return;
        }
        if (route == null) {
            Toggle t = target.getSelectedToggle();
            route = Route.to(t == toBoth ? "both" : t == toCodex ? "codex" : "claude", raw);
        }
        input.clear();
        ChatEngine e = engine;
        Route r = route;
        setBusy(true, r.recipients());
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
                    setBusy(false, List.of());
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
            List<String> parts = new ArrayList<>();
            for (ChatEngine.AgentStatus s : list) {
                String name = ChatHtml.name(s.agent());
                parts.add(s.sessionId() != null ? name + ": sesiune activă"
                    : s.deliveredSeq() > 0 ? name + ": sesiune nouă la următorul mesaj" : name + ": fără sesiune");
            }
            status.setText(String.join("  ·  ", parts));
            status.setTooltip(new Tooltip(String.join("\n", list.stream().map(ChatEngine.AgentStatus::describe).toList())));
        });
    }

    private void setBusy(boolean on, List<String> agents) {
        busy = on;
        setEnabled(!on);
        if (clock != null) clock.stop();
        if (!on) {
            working.setText("");
            return;
        }
        long start = System.currentTimeMillis();
        String who = String.join(" și ", agents.stream().map(ChatHtml::name).toList());
        clock = new Timeline(new KeyFrame(Duration.seconds(1), ev -> {
            long s = (System.currentTimeMillis() - start) / 1000;
            working.setText(who + " lucrează… " + s / 60 + ":" + String.format("%02d", s % 60));
        }));
        clock.setCycleCount(Timeline.INDEFINITE);
        working.setText(who + " lucrează… 0:00");
        clock.play();
    }

    private void setEnabled(boolean on) {
        input.setDisable(!on);
        send.setDisable(!on);
        newSession.setDisable(!on);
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
