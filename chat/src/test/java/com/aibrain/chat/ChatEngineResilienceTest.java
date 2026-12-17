package com.aibrain.chat;

import com.aibrain.memory.ChatBridge;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What survives the end of a process, and what Stop reaches: one thread's Stop leaves the other
 * projects working (BUG-360); a turn in progress is saved while it runs, and when its process is gone
 * the next one shows it as cut short, with its steps and its session kept; a turn of another process
 * counts as working here and gets this process's Stop.
 */
class ChatEngineResilienceTest extends ChatEngineTestBase {

    @Test
    void stopInOneProjectLeavesTheOtherWorking() throws Exception {
        ChatEngine a = open(project("StopA"));
        ChatEngine b = open(project("StopB"));
        knob("MOCK_DELAY_CLAUDE", "20");
        knob("MOCK_DELAY_CODEX", "3");
        Heard ha = new Heard(), hb = new Heard();
        Thread ta = sendLater(a, "@claude lucrează mult", ha);
        Thread tb = sendLater(b, "@codex lucrează puțin", hb);
        waitWorking(a, "claude");
        waitWorking(b, "codex");
        long t0 = System.currentTimeMillis();
        a.stop();
        join(ta);
        assertTrue(System.currentTimeMillis() - t0 < 10_000, "oprit, nu așteptat");
        assertFalse(ha.reply("claude").ok());
        assertEquals("oprit de utilizator", ha.reply("claude").text());
        join(tb);
        assertTrue(hb.reply("codex").ok(), "celălalt proiect a lucrat până la capăt");
        assertEquals("codex răspunde la: lucrează puțin", hb.reply("codex").text());
    }

    @Test
    void stopOfOneAgentLeavesTheOtherAgentOfTheThread() throws Exception {
        ChatEngine e = open(project("StopUnul"));
        knob("MOCK_DELAY_CLAUDE", "20");
        knob("MOCK_DELAY_CODEX", "3");
        Heard h = new Heard();
        Thread t = sendLater(e, "@both lucrați", h);
        waitWorking(e, "claude");
        waitWorking(e, "codex");
        e.stop("claude");
        join(t);
        assertFalse(h.reply("claude").ok());
        assertTrue(h.reply("codex").ok());
    }

    @Test
    void aTurnInProgressIsSavedWhileTheAgentWorks() throws Exception {
        ChatEngine e = open(project("Salvat"));
        knob("MOCK_STEPS_CLAUDE", "3");
        knob("MOCK_DELAY_CLAUDE", "8");
        Thread t = sendLater(e, "@claude lucrează", new Heard());
        waitWorking(e, "claude");
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            waitFor(() -> {
                try {
                    List<ChatStore.Running> r = s.running(e.threadId());
                    return r.size() == 1 && r.get(0).sessionId() != null && r.get(0).steps().size() >= 3;
                } catch (Exception ex) {
                    return false;
                }
            }, 7, "progresul salvat în timpul turei");
            ChatStore.Running r = s.running(e.threadId()).get(0);
            assertEquals("claude", r.agent());
            assertEquals(1, r.seq());
            assertEquals(TurnProgress.ME, r.owner());
            assertNotNull(r.cli(), "procesul CLI e cunoscut");
            e.stop();
            join(t);
            assertTrue(s.running(e.threadId()).isEmpty(), "rândul dispare odată cu răspunsul");
        }
    }

    @Test
    void aTurnWhoseProcessIsGoneShowsAsCutShortWithItsStepsAndSession() throws Exception {
        ChatEngine e = open(project("Întrerupt"));
        assertTrue(send(e, "@claude început").reply("claude").ok());
        String sid = e.status().get(0).sessionId();
        assertNotNull(sid);
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            // The question of the turn cut short, then its row, as a process that died would leave them.
            int q = s.append(e.threadId(), "user", "claude", null, "ok", "lucrează toată noaptea", null);
            s.startRunning(e.threadId(), "claude", q, "999999999@1");
            s.saveRunning(e.threadId(), "claude", "999999999@1", null, sid,
                List.of(new ChatEngine.Step("run", "make test"), new ChatEngine.Step("note", "Repar testul care pica")));
        }
        assertEquals(List.of(), e.working(), "procesul nu mai trăiește: nimeni nu lucrează");
        ChatEngine.Entry cut = last(e);
        assertEquals("claude", cut.author());
        assertFalse(cut.ok());
        assertEquals(3, cut.replyTo());
        assertTrue(cut.text().startsWith("Întrerupt: procesul AIBRAIN care rula tura s-a oprit"), cut.text());
        assertTrue(cut.text().contains("Sesiunea agentului e păstrată"), cut.text());
        assertEquals(List.of(new ChatEngine.Step("run", "make test"), new ChatEngine.Step("note", "Repar testul care pica")),
            cut.steps());
        assertEquals(3, e.status().get(0).deliveredSeq(), "sesiunea a primit întrebarea întreruptă");
        assertEquals(sid, e.status().get(0).sessionId());
        // A second look (another process) does not answer it twice.
        try (ChatEngine again = ChatEngine.open(e.root())) {
            assertEquals(4, again.count());
        }
        // The agent goes on in the same session.
        assertTrue(send(e, "@claude continuă").reply("claude").ok());
        assertEquals(sid, e.status().get(0).sessionId());
    }

    /** Message #368 of DevTrack: the turn deleted a 15 GB cache, its diff did not fit in an array and the answer was lost. */
    @Test
    void aDiffTooBigToKeepDoesNotLoseTheAnswer() throws Exception {
        ChatEngine e = open(project("DiffMare"));
        knob("MOCK_EDIT_CODEX", "src/nou.txt");
        int was = TurnFiles.maxDiff;
        TurnFiles.maxDiff = 20;
        try {
            ChatEngine.Entry r = send(e, "@codex curăță").reply("codex");
            assertTrue(r.ok(), r.text());
            assertEquals("codex răspunde la: curăță", e.entry(r.seq()).text());
            assertEquals(1, r.changes().files());
            assertEquals(null, r.changes().file(), "diff-ul nu se păstrează");
            assertTrue(e.diff(r.seq()).contains("nou.txt"), "dar se citește din git");
        } finally {
            TurnFiles.maxDiff = was;
        }
    }

    @Test
    void anErrorAfterTheAgentAnsweredKeepsItsAnswer() throws Exception {
        ChatEngine e = open(project("EroareDupă"));
        knob("MOCK_EDIT_CODEX", "src/nou.txt");
        int was = TurnFiles.maxDiff;
        TurnFiles.maxDiff = TurnFiles.FAIL;        // an Error where the answer was lost
        try {
            ChatEngine.Entry r = send(e, "@codex lucrează").reply("codex");
            assertTrue(r.ok(), r.text());
            assertEquals("codex răspunde la: lucrează", e.entry(r.seq()).text());
            assertEquals(ChatEngine.RECOVERED, e.entry(r.seq()).note());
        } finally {
            TurnFiles.maxDiff = was;
        }
        assertEquals(List.of(), e.working());
        noKnobs();
        assertTrue(send(e, "@codex continuă").reply("codex").ok());
        assertTrue(calls("codex").get(1).path("argv").toString().contains("resume"), "aceeași sesiune");
    }

    @Test
    void anAnswerGivenBeforeTheProcessDiedIsRecovered() throws Exception {
        ChatEngine e = open(project("RăspunsPăstrat"));
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            int q = s.append(e.threadId(), "user", "codex", null, "ok", "organizează", null);
            s.startRunning(e.threadId(), "codex", q, "999999999@1");
            s.saveAnswer(e.threadId(), "codex", "999999999@1", "sid-1", "Am organizat proiectul.");
        }
        e.working();
        ChatEngine.Entry r = last(e);
        assertTrue(r.ok());
        assertEquals("Am organizat proiectul.", r.text());
        assertEquals(ChatEngine.RECOVERED, r.note());
    }

    @Test
    void aTurnOfAnotherLivingProcessCountsAsWorkingAndGetsTheStop() throws Exception {
        ChatEngine e = open(project("Altundeva"));
        String other = TurnProgress.identity(ProcessHandle.of(1).orElseThrow());
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            int q = s.append(e.threadId(), "user", "codex", null, "ok", "de pe telefon", null);
            s.startRunning(e.threadId(), "codex", q, other);
            s.saveRunning(e.threadId(), "codex", other, null, null, List.of(new ChatEngine.Step("read", "README.md")));
            try {
                assertEquals(List.of("codex"), e.working());
                assertEquals(List.of(), e.workingHere());
                ChatEngine.Live l = e.live().get(0);
                assertEquals("codex", l.agent());
                assertEquals(q, l.seq());
                assertEquals(List.of(new ChatEngine.Step("read", "README.md")), l.steps());
                ChatEngine.BusyException busy = assertThrows(ChatEngine.BusyException.class,
                    () -> e.claimOrQueue(ChatEngine.parse("@codex și asta")));
                assertTrue(busy.getMessage().startsWith("Codex lucrează la acest fir din altă aplicație AIBRAIN"), busy.getMessage());
                // Claude is free: it can take a message meanwhile.
                assertTrue(send(e, "@claude tu ești liber").reply("claude").ok());
                e.stop();
                assertTrue(s.running(e.threadId()).get(0).stop(), "Stop ajunge la procesul care rulează tura");
            } finally {
                s.endRunning(e.threadId(), "codex", other);
            }
        }
        assertEquals(List.of(), e.working());
    }
}
