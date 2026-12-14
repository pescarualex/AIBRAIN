package com.aibrain.desktop;

import com.aibrain.chat.ChatEngine;
import javafx.application.Platform;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.LongPredicate;

/**
 * A desktop notification when an agent finishes (TASK-296): the project, the agent and the beginning of
 * its answer, for every thread and every AIBRAIN process (the phone service too). Not for the thread on
 * screen while the window has the focus. "Deschide" brings the window up on that thread. Shown with
 * {@code notify-send}; without it, nothing is shown.
 */
final class AnswerNotifier implements AutoCloseable {

    private static final long EVERY_MS = 4000;
    /** Notifications waiting for a click at once; more are shown without the button. */
    private static final int MAX_WAITING = 12;
    private static final int SNIPPET = 220;

    private final ScheduledExecutorService tick = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "aibrain-notify");
        t.setDaemon(true);
        return t;
    });
    private final java.util.concurrent.ExecutorService waiting = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "aibrain-notify-click");
        t.setDaemon(true);
        return t;
    });
    private final AtomicInteger open = new AtomicInteger();
    private final LongPredicate onScreen;
    private final BiConsumer<String, String> openThread;
    private final String icon;
    private ChatEngine.AnswerFeed feed;

    /**
     * {@code onScreen}: whether the thread is shown in a focused window (FX thread);
     * {@code openThread}: bring the window up on (root, topic) (FX thread).
     */
    AnswerNotifier(LongPredicate onScreen, BiConsumer<String, String> openThread) {
        this.onScreen = onScreen;
        this.openThread = openThread;
        this.icon = icon();
    }

    /** Whether this desktop can show notifications. */
    static boolean available() {
        for (String d : System.getenv().getOrDefault("PATH", "/usr/bin").split(":"))
            if (!d.isBlank() && Files.isExecutable(Path.of(d, "notify-send"))) return true;
        return Files.isExecutable(Path.of("/usr/bin/notify-send"));
    }

    void start() {
        if (!available()) return;
        tick.scheduleWithFixedDelay(this::poll, EVERY_MS, EVERY_MS, TimeUnit.MILLISECONDS);
    }

    private void poll() {
        try {
            if (feed == null) feed = new ChatEngine.AnswerFeed();   // starts after what is there now
            List<ChatEngine.Answer> fresh = feed.next();
            if (fresh.isEmpty()) return;
            Platform.runLater(() -> {
                for (ChatEngine.Answer a : fresh) if (!onScreen.test(a.thread())) waiting.execute(() -> show(a));
            });
        } catch (Exception e) {
            // the database is busy: next time
        }
    }

    private void show(ChatEngine.Answer a) {
        String who = a.agent().equals("claude") ? "Claude" : "Codex";
        String title = a.label() + " · " + who + (a.ok() ? " a terminat"
            : a.text().startsWith("Întrerupt") ? ": tura s-a întrerupt" : ": a eșuat");
        List<String> cmd = new ArrayList<>(List.of("notify-send", "-a", "AIBRAIN"));
        if (icon != null) cmd.addAll(List.of("-i", icon));
        boolean button = open.incrementAndGet() <= MAX_WAITING;
        if (button) cmd.add("--action=open=Deschide");
        cmd.add(title);
        cmd.add(snippet(a.text()));
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true)
                .redirectInput(ProcessBuilder.Redirect.from(new java.io.File("/dev/null"))).start();
            // With the button, notify-send waits until it is clicked or dismissed, and prints the action.
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
            p.waitFor();
            if (out.equals("open")) Platform.runLater(() -> openThread.accept(a.root(), a.topic()));
        } catch (Exception e) {
            // no notification daemon: nothing shown
        } finally {
            open.decrementAndGet();
        }
    }

    /** The answer's beginning as plain text: no Markdown marks, one paragraph. */
    static String snippet(String text) {
        String t = text.replaceAll("(?m)^```.*$", " ").replaceAll("[*_`#>|]+", "").replaceAll("\\[([^\\]]*)]\\([^)]*\\)", "$1")
            .replaceAll("\\s+", " ").strip();
        return t.length() <= SNIPPET ? t : t.substring(0, SNIPPET - 1).strip() + "…";
    }

    /** The app icon as a file, for the notification (the bundle keeps it inside the jar). */
    private static String icon() {
        try (InputStream in = AnswerNotifier.class.getResourceAsStream("icon-64.png")) {
            if (in == null) return null;
            String runtime = System.getenv("XDG_RUNTIME_DIR");
            Path dir = runtime != null && !runtime.isBlank() ? Path.of(runtime) : Path.of(System.getProperty("java.io.tmpdir"));
            Path f = dir.resolve("aibrain-icon-64.png");
            Files.copy(in, f, StandardCopyOption.REPLACE_EXISTING);
            return f.toString();
        } catch (Exception e) {
            return null;
        }
    }

    @Override
    public void close() {
        tick.shutdownNow();
        waiting.shutdownNow();
        try {
            if (feed != null) feed.close();
        } catch (Exception ignore) {
            // closing anyway
        }
    }
}
