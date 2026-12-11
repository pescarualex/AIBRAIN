package com.aibrain.chat;

import com.aibrain.memory.ChatBridge;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The details mutation testing showed no test held: each test names what it pins down. */
class ChatEngineDetailTest extends ChatEngineTestBase {

    private static final List<ChatEngine.Step> CLAUDE_STEPS = List.of(
        new ChatEngine.Step("think", "Citesc întâi README-ul proiectului."),
        new ChatEngine.Step("read", "README.md"),
        new ChatEngine.Step("run", "mvn -q test"));
    private static final List<ChatEngine.Step> CODEX_STEPS = List.of(
        new ChatEngine.Step("think", "Verific structura proiectului"),
        new ChatEngine.Step("run", "rg -n cache src"),
        new ChatEngine.Step("edit", "src/Cache.java"));

    @Test
    void theStepsOfATurnWithoutTheAnswerRepeatedAtTheirEnd() throws Exception {
        ChatEngine e = open(project("Pași"));
        String longText = "lung ".repeat(80).strip();          // its note is clipped, ending in "…"
        assertEquals(CLAUDE_STEPS, send(e, "@claude scurt").reply("claude").steps());
        assertEquals(CODEX_STEPS, send(e, "@codex scurt").reply("codex").steps());
        assertEquals(CLAUDE_STEPS, send(e, "@claude " + longText).reply("claude").steps());
        assertEquals(CODEX_STEPS, send(e, "@codex " + longText).reply("codex").steps());
        // Read back through every path: one entry, a page, the newest.
        assertEquals(CLAUDE_STEPS, e.entry(2).steps());
        List<ChatEngine.Entry> all = e.after(0);
        assertEquals(CODEX_STEPS, all.get(3).steps());
        assertEquals(CLAUDE_STEPS, e.before(7, 2).get(1).steps());
        assertEquals(CODEX_STEPS, e.last(1).get(0).steps());
        assertEquals(List.of(), all.get(0).steps());
        // A failed turn keeps all its steps.
        knob("MOCK_FAIL_CLAUDE", "1");
        assertEquals(CLAUDE_STEPS, send(e, "@claude x").reply("claude").steps());
    }

    @Test
    void anAnswerIsStoredAsOkAndAFailureAsAnErrorWithoutARetry() throws Exception {
        ChatEngine e = open(project("Stare"));
        send(e, "@claude bine");
        assertTrue(e.entry(2).ok());
        assertTrue(e.after(0).get(1).ok());
        knob("MOCK_FAIL_CLAUDE", "1");
        String err = stderr(() -> {
            ChatEngine.Entry r = send(e, "@claude rău").reply("claude");
            assertFalse(r.ok());
            assertNull(r.note());                                // no "new session" retry for a plain failure
        });
        assertEquals(2, calls("claude").size());
        assertFalse(e.entry(4).ok());
        assertEquals("", err, "nimic de raportat la un tur eșuat obișnuit");
    }

    @Test
    void anAgentIsFreeAsSoonAsItsAnswerIsShown() throws Exception {
        ChatEngine e = open(project("Liber"));
        knob("MOCK_DELAY_CODEX", "3");
        Heard h = new Heard();
        Thread t = sendLater(e, "@both amândoi", h);
        waitFor(() -> h.replies.stream().anyMatch(r -> r.author().equals("claude")), MAX_WAIT, "răspunsul lui Claude");
        assertEquals(List.of("codex"), e.working());
        assertNull(e.busyMessage(List.of("claude")));
        noKnobs();
        assertTrue(send(e, "@claude între timp").reply("claude").ok());
        assertEquals(List.of("codex"), e.working());
        join(t);
        assertTrue(e.working().isEmpty());
    }

    @Test
    void aTopicTellsTheAgentsItsFolder() throws Exception {
        Path p = project("Folder");
        ChatEngine t = open(p, "separat"), main = open(p);
        send(t, "@claude unde sunt?");
        send(main, "@claude și aici?");
        String inTopic = calls("claude").get(0).path("stdin").asText();
        String inMain = calls("claude").get(1).path("stdin").asText();
        assertTrue(inTopic.contains(t.workdir().toString()), inTopic);
        assertFalse(inMain.contains(".aibrain/worktrees"), inMain);
        assertFalse(inMain.contains("worktree"), inMain);
    }

    @Test
    void theAgentsSessionsAreKeptOutOfTheMemoryImport() throws Exception {
        ChatEngine e = open(project("Import"));
        send(e, "@both salut");
        String claude = e.status().get(0).sessionId(), codex = e.status().get(1).sessionId();
        List<String> excluded = new ArrayList<>();
        try (Connection c = ChatBridge.open(); Statement s = c.createStatement();
             ResultSet r = s.executeQuery("SELECT value FROM import_exclusions WHERE kind='session'")) {
            while (r.next()) excluded.add(r.getString(1));
        }
        assertTrue(excluded.contains(claude), excluded.toString());
        assertTrue(excluded.contains("codex:" + codex), excluded.toString());
        assertFalse(excluded.contains(codex));
        assertFalse(excluded.contains("codex:" + claude));
    }

    @Test
    void aBrokenFinishedHookIsReported() throws Exception {
        ChatEngine e = open(project("Raport"));
        String err;
        try (AutoCloseable bad = ChatEngine.onFinished((eng, r) -> { throw new IllegalStateException("cârlig stricat"); })) {
            err = stderr(() -> send(e, "@claude x"));
        }
        assertTrue(err.contains("aibrain-chat: java.lang.IllegalStateException: cârlig stricat"), err);
    }

    @Test
    void aClosedEngineNoLongerReads() throws Exception {
        ChatEngine e = ChatEngine.open(project("Închis"));
        e.close();
        assertThrows(Exception.class, e::count);
    }

    @Test
    void aTopicsWorktreeIsRemembered() throws Exception {
        Path p = project("Amintit");
        ChatEngine t = open(p, "ține minte");
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            assertArrayEquals(new String[]{t.workdir().toString(), t.branch()}, s.worktree(t.threadId()));
        }
        assertEquals(t.workdir(), open(p, "ține minte").workdir());
        assertEquals(t.branch(), open(p, "ține minte").branch());
    }

    @Test
    void theSavedDiffIsReadBeforeGit() throws Exception {
        Path p = project("Salvat");
        ChatEngine e = open(p);
        knob("MOCK_EDIT_CLAUDE", "README.md");
        send(e, "@claude schimbă");
        String diff = e.diff(2);
        String after = e.entry(2).changes().after();
        Files.delete(p.resolve(".git/aibrain-objects").resolve(after.substring(0, 2)).resolve(after.substring(2)));
        assertEquals(diff, e.diff(2));                           // from the saved file, git not needed
        e.revert(2);
        assertEquals("proiect\n", read(p.resolve("README.md")));
    }

    @Test
    void aCommandsOutputFileIsNamedByTimeAndNumber() throws Exception {
        ChatEngine e = open(project("Nume"));
        e.command("!echo a");
        e.awaitChecks();
        String t = e.last(1).get(0).text();
        String file = Path.of(t.split("ieșirea: ")[1].split("\n")[0]).getFileName().toString();
        assertTrue(file.matches("cmd-\\d+-\\d+\\.check"), file);
    }

    @Test
    void awaitChecksWaitsForEveryRunningCommand() throws Exception {
        ChatEngine e = open(project("Toate"));
        e.command("!sleep 0.2");
        e.command("!sleep 1.5");
        e.awaitChecks();
        assertTrue(e.live().isEmpty());
        assertEquals(2, e.count());
    }

    @Test
    void aMessageKeepsItsPlaceWhenTheOtherAgentFrees() throws Exception {
        ChatEngine e = open(project("Loc"));
        knob("MOCK_DELAY_CLAUDE", "4");
        knob("MOCK_DELAY_CODEX", "1");
        Thread t = sendLater(e, "@both lucrați", new Heard());
        waitWorking(e, "claude");
        waitWorking(e, "codex");
        noKnobs();
        assertTrue(e.claimOrQueue(ChatEngine.parse("@both împreună")).queued() > 0);
        assertTrue(e.claimOrQueue(ChatEngine.parse("@codex după")).queued() > 0);
        // Codex frees first: "după" still waits behind "împreună", which waits for Claude.
        waitFor(() -> e.working().equals(List.of("claude")), MAX_WAIT, "codex liber");
        Thread.sleep(500);
        assertEquals(2, e.queued().size());
        assertEquals(List.of("claude"), e.working());
        join(t);
        waitFor(() -> e.queued().isEmpty() && e.working().isEmpty(), MAX_WAIT, "coada");
        List<String> texts = e.after(0).stream().filter(ChatEngine.Entry::isUser).map(ChatEngine.Entry::text).toList();
        assertEquals(List.of("lucrați", "împreună", "după"), texts);
    }

    @Test
    void aTakenAgentShowsAsLiveOnlyOnceItsMessageIsStored() throws Exception {
        ChatEngine e = open(project("Rezervat"));
        ChatEngine.Route r = ChatEngine.parse("@claude acum");
        ChatEngine.Claim c = e.claimOrQueue(r);
        assertEquals(List.of("claude"), e.working());
        assertEquals(List.of(), e.live());
        e.send(c, r, new Heard());
    }

    @Test
    void aRunningCommandShowsHowLongItHasRun() throws Exception {
        ChatEngine e = open(project("Durată"));
        e.command("!sleep 1");
        Thread.sleep(300);
        long ms = e.live().get(0).elapsedMs();
        assertTrue(ms >= 250 && ms < 5_000, "durata: " + ms);
        e.awaitChecks();
    }

    @Test
    void claudeMayNotLeaveAWakeupBehind() throws Exception {
        ChatEngine e = open(project("Trezire"));
        send(e, "@claude x");
        send(e, "/plan @claude y");
        for (var call : calls("claude")) {
            List<String> argv = new ArrayList<>();
            call.path("argv").forEach(a -> argv.add(a.asText()));
            int i = argv.indexOf("--disallowedTools");
            assertTrue(i >= 0, argv.toString());
            assertEquals("ScheduleWakeup,CronCreate", argv.get(i + 1));
            assertTrue(argv.get(i + 2).startsWith("--"), "lista se încheie înaintea altei opțiuni: " + argv);
        }
    }
}
