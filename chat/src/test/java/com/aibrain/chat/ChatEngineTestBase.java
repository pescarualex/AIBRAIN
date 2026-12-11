package com.aibrain.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The world of the ChatEngine tests: the environment Surefire and PIT give the JVM (pom.xml) points
 * HOME, the database and the claude/codex CLIs into target/junit. The CLIs are tests/mock_cli.py
 * behind small wrappers that read their knobs (delay, failure, edits) from a file each test writes,
 * so one JVM can run every scenario.
 *
 * <p>Tests drive only ChatEngine's public API (and its package-level constants), so they hold
 * through a refactoring of its insides.
 */
abstract class ChatEngineTestBase {

    static final ObjectMapper M = new ObjectMapper();
    static final Path KNOBS = Path.of(env("MOCK_KNOBS"));
    static final Path CALLS = Path.of(env("MOCK_LOG"));
    /** Saved diffs of a thread that is not there, one older than 90 days, laid before any engine opens. */
    static final Path OLD_TURNS = Path.of(env("HOME"), ".aibrain", "turns", "999999");

    static {
        // Each JVM (Surefire, every PIT minion) cleans old diffs once, at its first open: lay them before it.
        try {
            Files.createDirectories(OLD_TURNS);
            Files.writeString(OLD_TURNS.resolve("1.diff"), "vechi\n");
            Files.setLastModifiedTime(OLD_TURNS.resolve("1.diff"),
                java.nio.file.attribute.FileTime.from(java.time.Instant.now().minus(java.time.Duration.ofDays(91))));
            Files.writeString(OLD_TURNS.resolve("3.diff"), "nou\n");
            Files.setLastModifiedTime(OLD_TURNS.resolve("3.diff"),
                java.nio.file.attribute.FileTime.from(java.time.Instant.now().minus(java.time.Duration.ofDays(89))));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** What the engine wrote to stderr while {@code r} ran (and its background work until {@code settle}). */
    static String stderr(ThrowingRunnable r) throws Exception {
        java.io.PrintStream was = System.err;
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        System.setErr(new java.io.PrintStream(out, true, StandardCharsets.UTF_8));
        try {
            r.run();
        } finally {
            System.setErr(was);
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    @FunctionalInterface
    interface ThrowingRunnable {
        void run() throws Exception;
    }

    @TempDir
    Path tmp;

    /** Engines opened by a test, closed after it. */
    private final List<ChatEngine> open = new ArrayList<>();
    /** Lines of the CLI call log that were there before this test. */
    private int callsBefore;

    static String env(String name) {
        String v = System.getenv(name);
        if (v == null) throw new IllegalStateException(name + " lipsește: rulează testele prin Maven (pom.xml îl setează)");
        return v;
    }

    @BeforeAll
    static void world() throws IOException {
        Path bin = Path.of(env("AIBRAIN_CHAT_CLAUDE_BIN")).getParent();
        Files.createDirectories(bin);
        Files.createDirectories(Path.of(env("HOME")));
        Files.createDirectories(Path.of(env("MOCK_STATE")));
        for (String agent : List.of("claude", "codex")) {
            Path w = bin.resolve(agent);
            Files.writeString(w, "#!/bin/sh\n[ -f \"$MOCK_KNOBS\" ] && . \"$MOCK_KNOBS\"\nexec python3 \"$MOCK_SCRIPT\" "
                + agent + " \"$@\"\n");
            Files.setPosixFilePermissions(w, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
    }

    @BeforeEach
    void freshKnobs() throws IOException {
        Files.writeString(KNOBS, "");
        callsBefore = Files.exists(CALLS) ? Files.readAllLines(CALLS).size() : 0;
    }

    @AfterEach
    void settle() throws Exception {
        // Nothing of this test may run into the next one: agents, queued messages, checks.
        try {
            for (ChatEngine e : open) {
                try {
                    waitFor(() -> e.working().isEmpty() && e.queued().isEmpty(), MAX_WAIT, "agenții nu s-au oprit");
                } finally {
                    // Whatever still runs is stopped, so it cannot spill into the next test.
                    if (!e.working().isEmpty() || !e.queued().isEmpty()) {
                        ChatEngine.cancel();
                        waitFor(() -> e.working().isEmpty(), 5, "agenții opriți");
                    }
                }
                e.awaitChecks();
            }
        } finally {
            Files.writeString(KNOBS, "");
            for (ChatEngine e : open) e.close();
            open.clear();
        }
    }

    // ---------------------------------------------------------------- knobs

    /** A knob for the simulated CLIs, e.g. knob("MOCK_DELAY_CLAUDE", "2"). */
    static void knob(String name, String value) throws IOException {
        Files.writeString(KNOBS, "export " + name + "='" + value.replace("'", "'\\''") + "'\n", StandardCharsets.UTF_8,
            java.nio.file.StandardOpenOption.APPEND);
    }

    static void noKnobs() throws IOException {
        Files.writeString(KNOBS, "");
    }

    // ---------------------------------------------------------------- projects

    /** A git project with one commit (README.md), as the chat expects. */
    Path project(String name) throws Exception {
        Path p = tmp.resolve(name);
        Files.createDirectories(p.resolve("src"));
        Files.writeString(p.resolve("README.md"), "proiect\n");
        git(p, "init", "-q", "-b", "main");
        git(p, "add", "-A");
        git(p, "commit", "-qm", "start");
        return p.toRealPath();
    }

    /** A folder that is not a git project. */
    Path plain(String name) throws IOException {
        Path p = tmp.resolve(name);
        Files.createDirectories(p);
        return p.toRealPath();
    }

    static String git(Path dir, String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        Collections.addAll(cmd, args);
        Process p = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!p.waitFor(60, TimeUnit.SECONDS) || p.exitValue() != 0) fail("git " + String.join(" ", args) + ": " + out);
        return out.strip();
    }

    ChatEngine open(Path dir) throws Exception {
        return open(dir, "");
    }

    ChatEngine open(Path dir, String topic) throws Exception {
        ChatEngine e = ChatEngine.open(dir, topic);
        open.add(e);
        return e;
    }

    // ---------------------------------------------------------------- turns

    /** What a listener heard: the stored message, then the answers. */
    static final class Heard implements ChatEngine.Listener {
        final List<ChatEngine.Entry> sent = new CopyOnWriteArrayList<>();
        final List<ChatEngine.Entry> replies = new CopyOnWriteArrayList<>();
        final List<String> order = new CopyOnWriteArrayList<>();

        @Override public void sent(ChatEngine.Entry m) { sent.add(m); order.add("sent"); }
        @Override public void reply(ChatEngine.Entry r) { replies.add(r); order.add("reply:" + r.author()); }

        ChatEngine.Entry reply(String agent) {
            return replies.stream().filter(r -> r.author().equals(agent)).findFirst()
                .orElseThrow(() -> new AssertionError("niciun răspuns de la " + agent + ": " + replies));
        }
    }

    /** Send {@code input} ("@claude …") and wait for every answer. */
    static Heard send(ChatEngine e, String input) throws Exception {
        ChatEngine.Route r = ChatEngine.parse(input);
        if (r == null) throw new AssertionError("nu e un mesaj valid: " + input);
        Heard h = new Heard();
        e.send(r, h);
        return h;
    }

    /** Send in the background (for busy and queue scenarios); returns the thread. */
    static Thread sendLater(ChatEngine e, String input, Heard h) {
        Thread t = new Thread(() -> {
            try {
                e.send(ChatEngine.parse(input), h);
            } catch (Exception ex) {
                h.order.add("error:" + ex.getMessage());
            }
        });
        t.setDaemon(true);
        t.start();
        return t;
    }

    /** The longest any wait of a test lasts, in seconds. */
    static final int MAX_WAIT = 20;

    /** Wait for a background send, at most {@link #MAX_WAIT}. */
    static void join(Thread t) throws InterruptedException {
        t.join(MAX_WAIT * 1000L);
    }

    static void waitFor(BooleanSupplier ok, int seconds, String what) throws InterruptedException {
        // Everything here ends in a few seconds; a hang (a mutant, a bug) fails fast instead of waiting long.
        long end = System.currentTimeMillis() + Math.min(seconds, MAX_WAIT) * 1000L;
        while (!ok.getAsBoolean()) {
            if (System.currentTimeMillis() > end) fail("timp expirat: " + what);
            Thread.sleep(50);
        }
    }

    /** Until the agent works on a stored message (its turn shows as live). */
    static void waitWorking(ChatEngine e, String agent) throws InterruptedException {
        // Its first step, not only its stored message: by then the CLI has started and read its knobs,
        // so a test may change them (noKnobs) without the turn missing them on a slow machine.
        waitFor(() -> e.live().stream().anyMatch(l -> l.agent().equals(agent) && !l.steps().isEmpty()), 30,
            agent + " nu a pornit");
    }

    // ---------------------------------------------------------------- the CLI call log

    /** The CLI calls made since this test started. */
    List<JsonNode> calls() throws IOException {
        List<JsonNode> out = new ArrayList<>();
        if (!Files.exists(CALLS)) return out;
        List<String> lines = Files.readAllLines(CALLS);
        for (String l : lines.subList(Math.min(callsBefore, lines.size()), lines.size())) out.add(M.readTree(l));
        return out;
    }

    List<JsonNode> calls(String agent) throws IOException {
        return calls().stream().filter(c -> c.path("agent").asText().equals(agent)).toList();
    }

    // ---------------------------------------------------------------- thread

    static List<String> authors(List<ChatEngine.Entry> entries) {
        return entries.stream().map(ChatEngine.Entry::author).toList();
    }

    static ChatEngine.Entry last(ChatEngine e) throws Exception {
        List<ChatEngine.Entry> l = e.last(1);
        assertEquals(1, l.size());
        return l.get(0);
    }

    static String read(Path p) throws IOException {
        return Files.readString(p, StandardCharsets.UTF_8);
    }
}
