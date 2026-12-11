package com.aibrain.chat;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Opening threads, one turn and its answer, sessions, plan mode, steps, the finished hook, reading. */
class ChatEngineTurnTest extends ChatEngineTestBase {

    // ---------------------------------------------------------------- opening

    @Test
    void opensTheProjectAroundASubfolder() throws Exception {
        Path p = project("Simbo");
        ChatEngine e = open(p);
        ChatEngine sub = open(p.resolve("src"));
        assertEquals(p, e.root());
        assertEquals(p, sub.root());
        assertEquals(e.threadId(), sub.threadId());
        assertEquals(p, e.workdir());
        assertNull(e.branch());
        assertEquals("", e.topic());
        assertEquals(com.aibrain.memory.ChatBridge.projectKey(p.toString()), e.project());
        assertEquals(0, e.count());
        assertEquals(p, ChatEngine.projectRoot(p.resolve("src")));
    }

    @Test
    void aFolderOutsideGitIsItsOwnProject() throws Exception {
        Path d = plain("liber");
        Files.createDirectories(d.resolve("a/b"));
        assertEquals(d.resolve("a/b"), ChatEngine.projectRoot(d.resolve("a/b")));
        ChatEngine e = open(d, "subiect");
        assertEquals(d, e.root());
        assertEquals(d, e.workdir());     // no worktree without git
        assertNull(e.branch());
        assertEquals("subiect", e.topic());
    }

    @Test
    void openingAMissingFolderFails() {
        assertThrows(java.nio.file.NoSuchFileException.class, () -> ChatEngine.open(tmp.resolve("nu-exista")));
    }

    @Test
    void threadsAreListedAndTheDatabaseIsTheConfiguredOne() throws Exception {
        Path p = project("Lista");
        ChatEngine e = open(p, "  un   subiect  ");
        assertEquals("un subiect", e.topic());
        open(p);
        List<ChatEngine.ThreadInfo> mine = ChatEngine.threads().stream().filter(t -> t.root().equals(p.toString())).toList();
        assertEquals(List.of("", "un subiect"), mine.stream().map(ChatEngine.ThreadInfo::topic).sorted().toList());
        assertEquals(Path.of(env("AIBRAIN_DB")), ChatEngine.migrate());
        // The same topic again is the same thread.
        assertEquals(e.threadId(), open(p, "un subiect").threadId());
    }

    @Test
    void aTopicWhoseWorktreeCannotBeMadeDoesNotOpen() throws Exception {
        Path p = project("FărăWorktree");
        ChatEngine e = ChatEngine.open(p, "blocat");
        Path wt = e.workdir();
        e.close();
        git(p, "worktree", "remove", "--force", wt.toString());
        Files.writeString(wt, "un fișier unde ar fi folderul\n");
        try {
            IllegalStateException x = assertThrows(IllegalStateException.class, () -> ChatEngine.open(p, "blocat"));
            assertTrue(x.getMessage().startsWith("nu am putut crea worktree-ul firului: "), x.getMessage());
        } finally {
            Files.delete(wt);
        }
        assertEquals(wt, open(p, "blocat").workdir());           // made again once the way is clear
    }

    // ---------------------------------------------------------------- one turn

    @Test
    void oneAgentAnswers() throws Exception {
        Path p = project("Unu");
        ChatEngine e = open(p);
        List<ChatEngine.Entry> finished = new CopyOnWriteArrayList<>();
        try (AutoCloseable w = ChatEngine.onFinished((eng, r) -> { if (eng == e) finished.add(r); })) {
            Heard h = send(e, "@claude salut");
            assertEquals(List.of("sent", "reply:claude"), h.order);
            ChatEngine.Entry m = h.sent.get(0);
            assertEquals(1, m.seq());
            assertEquals("user", m.author());
            assertEquals("claude", m.recipients());
            assertEquals("salut", m.text());
            assertTrue(m.ok());
            assertNull(m.note());
            assertNull(m.replyTo());
            ChatEngine.Entry r = h.reply("claude");
            assertEquals(2, r.seq());
            assertEquals("claude", r.author());
            assertEquals("user", r.recipients());
            assertEquals(1, r.replyTo());
            assertTrue(r.ok());
            assertEquals("claude răspunde la: salut", r.text());
            assertNull(r.note());
            assertFalse(r.steps().isEmpty());
            assertEquals("think", r.steps().get(0).kind());
            assertTrue(r.steps().stream().anyMatch(s -> s.kind().equals("read") && s.text().contains("README.md")));
            assertTrue(r.steps().stream().anyMatch(s -> s.kind().equals("run") && s.text().contains("mvn -q test")));
            // The hook saw the same answer.
            waitFor(() -> finished.size() == 1, 10, "hook");
            assertEquals(r, finished.get(0));
        }
        assertEquals(2, e.count());
        assertEquals(List.of("user", "claude"), authors(e.last(10)));
        ChatEngine.Entry stored = e.entry(2);
        assertEquals("claude răspunde la: salut", stored.text());
        assertEquals(1, stored.replyTo());
        assertFalse(stored.steps().isEmpty());
        // Who has a session and how far the history went.
        List<ChatEngine.AgentStatus> st = e.status();
        assertEquals("claude", st.get(0).agent());
        assertNotNull(st.get(0).sessionId());
        assertEquals(1, st.get(0).deliveredSeq());
        assertEquals("codex", st.get(1).agent());
        assertNull(st.get(1).sessionId());
        assertEquals(0, st.get(1).deliveredSeq());
        // Usage of the turn.
        List<ChatEngine.AgentUsage> u = e.usage();
        assertEquals(2, u.size());
        assertNotNull(u.get(0));
        assertEquals("claude", u.get(0).agent());
        assertEquals(st.get(0).sessionId(), u.get(0).sessionId());
        assertEquals(1, u.get(0).sessionTurns());
        assertNull(u.get(1));
        // The CLI ran once, in the project, with the message in its prompt.
        List<JsonNode> calls = calls("claude");
        assertEquals(1, calls.size());
        assertEquals(p.toString(), calls.get(0).path("cwd").asText());
        assertTrue(calls.get(0).path("stdin").asText().contains("salut"));
        assertTrue(e.working().isEmpty());
        assertTrue(e.live().isEmpty());
        assertTrue(calls("codex").isEmpty());
    }

    @Test
    void theNextTurnResumesTheSessionWithOnlyTheNewMessages() throws Exception {
        ChatEngine e = open(project("Doi"));
        send(e, "@claude primul");
        String sid = e.status().get(0).sessionId();
        send(e, "@codex între timp");
        Heard h = send(e, "@claude al doilea");
        assertEquals("claude răspunde la: al doilea", h.reply("claude").text());
        List<JsonNode> calls = calls("claude");
        assertEquals(2, calls.size());
        String argv = calls.get(1).path("argv").toString();
        assertTrue(argv.contains("--resume") && argv.contains(sid), argv);
        String prompt = calls.get(1).path("stdin").asText();
        assertTrue(prompt.contains("între timp"), prompt);        // what happened meanwhile is delivered
        assertFalse(prompt.contains("primul"), prompt);           // the session has it already
        assertEquals(sid, e.status().get(0).sessionId());
        assertEquals(5, e.status().get(0).deliveredSeq());
        assertEquals(2, e.usage().get(0).sessionTurns());
    }

    @Test
    void bothAgentsAnswerTheSameMessageInParallel() throws Exception {
        knob("MOCK_DELAY_CLAUDE", "1");
        knob("MOCK_DELAY_CODEX", "1");
        ChatEngine e = open(project("Ambii"));
        long t0 = System.currentTimeMillis();
        Heard h = send(e, "@both ce ziceți?");
        long took = System.currentTimeMillis() - t0;
        assertEquals("claude,codex", h.sent.get(0).recipients());
        assertTrue(h.sent.get(0).isBoth());
        assertEquals(2, h.replies.size());
        assertEquals("claude răspunde la: ce ziceți?", h.reply("claude").text());
        assertEquals("codex răspunde la: ce ziceți?", h.reply("codex").text());
        assertEquals(1, h.reply("claude").replyTo());
        assertEquals(1, h.reply("codex").replyTo());
        assertTrue(took < 1900, "în paralel, nu unul după altul: " + took + " ms");
        assertEquals(List.of(2, 3), h.replies.stream().map(ChatEngine.Entry::seq).sorted().toList());
        assertEquals(3, e.count());
        assertEquals(1, e.status().get(0).deliveredSeq());
        assertEquals(1, e.status().get(1).deliveredSeq());
        // Each agent was told the other one gets the message too, with the same history.
        assertTrue(calls("claude").get(0).path("stdin").asText().contains("ce ziceți?"));
        assertTrue(calls("codex").get(0).path("stdin").asText().contains("ce ziceți?"));
    }

    @Test
    void aFailedTurnKeepsTheHistoryForTheNextOne() throws Exception {
        ChatEngine e = open(project("Eșec"));
        knob("MOCK_FAIL_CLAUDE", "1");
        Heard h = send(e, "@claude rupe-te");
        ChatEngine.Entry r = h.reply("claude");
        assertFalse(r.ok());
        assertTrue(r.text().contains("simulated Claude failure"), r.text());
        assertEquals(1, r.replyTo());
        assertNull(e.status().get(0).sessionId());
        assertEquals(0, e.status().get(0).deliveredSeq());
        assertNull(e.usage().get(0));
        assertFalse(e.entry(2).ok());
        noKnobs();
        send(e, "@claude acum merge?");
        String prompt = calls("claude").get(1).path("stdin").asText();
        assertTrue(prompt.contains("rupe-te"), "mesajul fără răspuns bun ajunge în istoric: " + prompt);
        assertEquals(3, e.status().get(0).deliveredSeq());
    }

    @Test
    void aFailedCodexTurnToo() throws Exception {
        ChatEngine e = open(project("EșecCodex"));
        knob("MOCK_FAIL_CODEX", "1");
        ChatEngine.Entry r = send(e, "@codex rupe-te").reply("codex");
        assertFalse(r.ok());
        assertTrue(r.text().contains("simulated Codex failure"), r.text());
    }

    @Test
    void aLostSessionStartsANewOneWithTheRecentHistory() throws Exception {
        ChatEngine e = open(project("Pierdut"));
        send(e, "@claude întâi");
        String sid = e.status().get(0).sessionId();
        Files.delete(Path.of(env("MOCK_STATE"), "claude", sid));
        Heard h = send(e, "@claude din nou");
        ChatEngine.Entry r = h.reply("claude");
        assertTrue(r.ok());
        assertEquals("sesiune nouă (cea veche nu mai există)", r.note());
        assertEquals("claude răspunde la: din nou", r.text());
        List<JsonNode> calls = calls("claude");
        assertEquals(3, calls.size());
        assertEquals("missing", calls.get(1).path("result").asText());
        assertFalse(calls.get(2).path("argv").toString().contains("--resume"));
        assertTrue(calls.get(2).path("stdin").asText().contains("întâi"));   // the recent history comes with it
        assertNotEquals(sid, e.status().get(0).sessionId());
        // A lost Codex session too.
        send(e, "@codex unu");
        String csid = e.status().get(1).sessionId();
        Files.delete(Path.of(env("MOCK_STATE"), "codex", csid));
        assertEquals("sesiune nouă (cea veche nu mai există)", send(e, "@codex doi").reply("codex").note());
    }

    @Test
    void anEmptyAnswerIsAnAnswer() throws Exception {
        ChatEngine e = open(project("Gol"));
        knob("MOCK_EMPTY_CLAUDE", "1");
        ChatEngine.Entry r = send(e, "@claude zi nimic").reply("claude");
        assertTrue(r.ok());
        assertEquals("(răspuns gol)", r.text());   // said so, not a blank bubble
        assertEquals(1, e.status().get(0).deliveredSeq());
    }

    @Test
    void planMode() throws Exception {
        ChatEngine e = open(project("Plan"));
        Heard h = send(e, "/plan @claude cum facem?");
        assertEquals(ChatEngine.PLAN, h.sent.get(0).note());
        ChatEngine.Entry r = h.reply("claude");
        assertEquals(ChatEngine.PLAN, r.note());
        JsonNode call = calls("claude").get(0);
        assertTrue(call.path("stdin").asText().contains(ChatEngine.PLAN_NOTE + "cum facem?"));
        assertTrue(call.path("argv").toString().contains("\"plan\""), call.path("argv").toString());
        // Read back: the message and its answer are marked; a later normal message is not.
        assertEquals(ChatEngine.PLAN, e.entry(1).note());
        assertEquals(ChatEngine.PLAN, e.entry(2).note());
        Heard n = send(e, "@claude acum fă");
        assertNull(n.sent.get(0).note());
        assertNull(n.reply("claude").note());
        assertNull(e.entry(3).note());
        assertNull(e.entry(4).note());
        assertFalse(calls("claude").get(1).path("stdin").asText().contains("[PLAN MODE]"));
        // A plan whose session was lost carries both notes.
        Files.delete(Path.of(env("MOCK_STATE"), "claude", e.status().get(0).sessionId()));
        assertEquals("plan · sesiune nouă (cea veche nu mai există)", send(e, "/plan @claude iar").reply("claude").note());
        // Codex in plan mode runs read-only.
        send(e, "/plan @codex și tu");
        assertTrue(calls("codex").get(0).path("argv").toString().contains("read-only"));
    }

    @Test
    void longTurnsKeepTheFirstStepsAndCountTheRest() throws Exception {
        ChatEngine e = open(project("Lung"));
        knob("MOCK_STEPS_CLAUDE", "450");
        ChatEngine.Entry r = send(e, "@claude mult").reply("claude");
        assertEquals(ChatEngine.MAX_STEPS + 1, r.steps().size());
        ChatEngine.Step lastStep = r.steps().get(r.steps().size() - 1);
        assertEquals("note", lastStep.kind());
        assertTrue(lastStep.text().matches("încă \\d+ pași, neafișați"), lastStep.text());
        int dropped = Integer.parseInt(lastStep.text().replaceAll("\\D", ""));
        assertTrue(dropped >= 50 && dropped < 60, lastStep.text());
        assertEquals(r.steps(), e.entry(2).steps());
        // Under the limit: no count.
        noKnobs();
        ChatEngine.Entry s = send(e, "@claude puțin").reply("claude");
        assertTrue(s.steps().size() < 20);
        assertFalse(s.steps().stream().anyMatch(x -> x.text().startsWith("încă ")));
    }

    @Test
    void theAnswerIsNotRepeatedAsItsLastStep() throws Exception {
        ChatEngine e = open(project("Note"));
        ChatEngine.Entry r = send(e, "@claude spune ceva lung").reply("claude");
        for (ChatEngine.Step s : r.steps())
            assertFalse(s.kind().equals("note") && r.text().startsWith(s.text().replace("…", "").strip()),
                "pas care repetă răspunsul: " + s);
    }

    @Test
    void whileAnAgentWorksItShowsAsLive() throws Exception {
        ChatEngine e = open(project("Viu"));
        knob("MOCK_DELAY_CLAUDE", "2");
        Heard h = new Heard();
        Thread t = sendLater(e, "@claude lucrează", h);
        waitWorking(e, "claude");
        assertEquals(List.of("claude"), e.working());
        ChatEngine.Live l = e.live().get(0);
        assertEquals("claude", l.agent());
        assertEquals(1, l.seq());
        assertTrue(l.elapsedMs() >= 0 && l.elapsedMs() < 10_000);
        waitFor(() -> !e.live().isEmpty() && !e.live().get(0).steps().isEmpty(), 10, "pașii în curs");
        assertEquals("think", e.live().get(0).steps().get(0).kind());
        t.join(30_000);
        assertTrue(e.working().isEmpty());
        assertTrue(e.live().isEmpty());
        assertEquals(List.of("sent", "reply:claude"), h.order);
    }

    @Test
    void aListenerThatThrowsStillFreesTheAgent() throws Exception {
        ChatEngine e = open(project("Arunc"));
        ChatEngine.Route r = ChatEngine.parse("@claude x");
        RuntimeException boom = new RuntimeException("ecran închis");
        RuntimeException got = assertThrows(RuntimeException.class, () -> e.send(r, new ChatEngine.Listener() {
            @Override public void reply(ChatEngine.Entry reply) { throw boom; }
        }));
        assertSame(boom, got);
        assertTrue(e.working().isEmpty());
        assertEquals(2, e.count());                       // the answer was stored before it was shown
        assertTrue(send(e, "@claude din nou").reply("claude").ok());   // and takes the next message
    }

    @Test
    void theFinishedHookIsGuardedAndCanBeRemoved() throws Exception {
        ChatEngine e = open(project("Cârlig"));
        List<Integer> seen = new CopyOnWriteArrayList<>();
        AutoCloseable bad = ChatEngine.onFinished((eng, r) -> { throw new IllegalStateException("cârlig stricat"); });
        AutoCloseable good = ChatEngine.onFinished((eng, r) -> { if (eng == e) seen.add(r.seq()); });
        try {
            Heard h = send(e, "@both doi");
            assertEquals(2, h.replies.size());               // a broken hook does not stop the turn
            waitFor(() -> seen.size() == 2, 10, "ambele răspunsuri văzute");
        } finally {
            bad.close();
        }
        good.close();
        send(e, "@claude după");
        Thread.sleep(200);
        assertEquals(2, seen.size());
    }

    // ---------------------------------------------------------------- /new

    @Test
    void newSessions() throws Exception {
        ChatEngine e = open(project("Nou"));
        send(e, "@both salut");
        ChatEngine.Entry marker = e.newSessions();
        assertEquals(4, marker.seq());
        assertEquals(ChatStore.SYSTEM, marker.author());
        assertTrue(marker.isSystem());
        assertEquals("— sesiune nouă —", marker.text());
        assertNull(marker.note());
        for (ChatEngine.AgentStatus s : e.status()) {
            assertNull(s.sessionId());
            assertTrue(s.deliveredSeq() > 0);
        }
        send(e, "@claude iar");
        assertFalse(calls("claude").get(1).path("argv").toString().contains("--resume"));
        assertTrue(calls("claude").get(1).path("stdin").asText().contains("salut"));   // recent history comes along
    }

    @Test
    void newSessionsWaitForTheAgents() throws Exception {
        ChatEngine e = open(project("NouOcupat"));
        knob("MOCK_DELAY_CODEX", "2");
        Thread t = sendLater(e, "@codex lent", new Heard());
        waitWorking(e, "codex");
        ChatEngine.BusyException b = assertThrows(ChatEngine.BusyException.class, e::newSessions);
        assertEquals("Așteaptă să termine agenții înainte de o sesiune nouă (sau apasă Stop).", b.getMessage());
        t.join(30_000);
        assertEquals(3, e.newSessions().seq());
    }

    // ---------------------------------------------------------------- reading the thread

    @Test
    void pagesOfTheThread() throws Exception {
        ChatEngine e = open(project("Pagini"));
        for (int i = 1; i <= 3; i++) send(e, "@claude m" + i);
        assertEquals(6, e.count());
        assertEquals(List.of(5, 6), e.last(2).stream().map(ChatEngine.Entry::seq).toList());
        assertEquals(List.of(1, 2, 3, 4, 5, 6), e.last(100).stream().map(ChatEngine.Entry::seq).toList());
        assertEquals(List.of(5, 6), e.after(4).stream().map(ChatEngine.Entry::seq).toList());
        assertEquals(List.of(), e.after(6));
        assertEquals(List.of(1, 2, 3, 4, 5, 6), e.after(0).stream().map(ChatEngine.Entry::seq).toList());
        assertEquals(List.of(3, 4), e.before(5, 2).stream().map(ChatEngine.Entry::seq).toList());
        assertEquals(List.of(1, 2), e.before(3, 10).stream().map(ChatEngine.Entry::seq).toList());
        assertEquals(List.of(), e.before(1, 5));
        assertEquals(3, e.entry(3).seq());
        assertEquals("m2", e.entry(3).text());
        assertNull(e.entry(0));
        assertNull(e.entry(7));
        assertEquals(List.of(), e.last(0));
        // Answers come with their steps, messages without.
        assertTrue(e.entry(3).steps().isEmpty());
        assertFalse(e.entry(4).steps().isEmpty());
        assertNull(e.entry(4).changes());
    }

    @Test
    void anotherEngineOnTheSameThreadSeesEverything() throws Exception {
        Path p = project("Două");
        ChatEngine a = open(p), b = open(p);
        send(a, "@claude din a");
        assertEquals(2, b.count());
        assertEquals("claude răspunde la: din a", b.entry(2).text());
        assertEquals(a.status(), b.status());
        List<String> texts = new ArrayList<>();
        for (ChatEngine.Entry x : b.after(0)) texts.add(x.text());
        assertEquals(List.of("din a", "claude răspunde la: din a"), texts);
    }
}
