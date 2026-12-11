package com.aibrain.chat;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** One turn per agent at a time, the messages that wait for a busy agent, Stop. */
class ChatEngineQueueTest extends ChatEngineTestBase {

    private static final String WAIT_SINGLE = " încă la mesajul anterior: așteaptă răspunsul sau apasă Stop.";

    @Test
    void aBusyAgentRefusesAnotherMessageAndNothingIsStored() throws Exception {
        ChatEngine e = open(project("Ocupat"));
        knob("MOCK_DELAY_CLAUDE", "2");
        Thread t = sendLater(e, "@claude lent", new Heard());
        waitWorking(e, "claude");
        ChatEngine.BusyException b = assertThrows(ChatEngine.BusyException.class, () -> send(e, "@claude încă unul"));
        assertEquals("Claude lucrează" + WAIT_SINGLE, b.getMessage());
        b = assertThrows(ChatEngine.BusyException.class, () -> send(e, "@both amândoi"));
        assertEquals("Claude lucrează încă la mesajul anterior: trimite acum doar @codex, sau așteaptă.", b.getMessage());
        assertEquals(1, e.count());                         // neither was stored
        assertEquals("Claude lucrează" + WAIT_SINGLE, e.busyMessage(List.of("claude")));
        assertEquals("Claude lucrează încă la mesajul anterior: trimite acum doar @codex, sau așteaptă.",
            e.busyMessage(List.of("claude", "codex")));
        assertNull(e.busyMessage(List.of("codex")));
        // The other agent takes a message meanwhile.
        Heard c = send(e, "@codex eu sunt liber");
        assertEquals("codex răspunde la: eu sunt liber", c.reply("codex").text());
        assertEquals(List.of("claude"), e.working());
        t.join(30_000);
        assertNull(e.busyMessage(List.of("claude", "codex")));
    }

    @Test
    void busyMessagesForCodexAndForBoth() throws Exception {
        ChatEngine e = open(project("OcupațiAmândoi"));
        knob("MOCK_DELAY_CLAUDE", "2");
        knob("MOCK_DELAY_CODEX", "2");
        Thread t = sendLater(e, "@codex lent", new Heard());
        waitWorking(e, "codex");
        assertEquals("Codex lucrează" + WAIT_SINGLE, e.busyMessage(List.of("codex")));
        assertEquals("Codex lucrează încă la mesajul anterior: trimite acum doar @claude, sau așteaptă.",
            e.busyMessage(List.of("claude", "codex")));
        Thread u = sendLater(e, "@claude și eu", new Heard());
        waitWorking(e, "claude");
        assertEquals(List.of("claude", "codex"), e.working());
        assertEquals("Claude și Codex lucrează" + WAIT_SINGLE, e.busyMessage(List.of("claude", "codex")));
        ChatEngine.BusyException b = assertThrows(ChatEngine.BusyException.class, () -> send(e, "@both iar"));
        assertEquals("Claude și Codex lucrează" + WAIT_SINGLE, b.getMessage());
        t.join(30_000);
        u.join(30_000);
    }

    @Test
    void busyIsPerThread() throws Exception {
        Path p = project("Fire");
        ChatEngine main = open(p), other = open(p, "altceva");
        knob("MOCK_DELAY_CLAUDE", "2");
        Thread t = sendLater(main, "@claude lent", new Heard());
        waitWorking(main, "claude");
        noKnobs();
        assertNull(other.busyMessage(List.of("claude")));
        assertTrue(send(other, "@claude pe alt fir").reply("claude").ok());
        assertTrue(other.working().isEmpty());
        t.join(30_000);
    }

    @Test
    void aFreeRecipientIsTakenAtOnce() throws Exception {
        ChatEngine e = open(project("Liber"));
        ChatEngine.Route r = ChatEngine.parse("@claude acum");
        ChatEngine.Claim c = e.claimOrQueue(r);
        assertEquals(0, c.queued());
        assertEquals(List.of("claude"), e.working());      // taken, before anything is stored
        assertEquals("Claude lucrează" + WAIT_SINGLE, e.busyMessage(List.of("claude")));
        Heard h = new Heard();
        e.send(c, r, h);
        assertEquals("claude răspunde la: acum", h.reply("claude").text());
        assertTrue(e.working().isEmpty());
        assertTrue(e.queued().isEmpty());
    }

    @Test
    void aMessageToABusyAgentWaitsAndGoesByItself() throws Exception {
        ChatEngine e = open(project("Coadă"));
        knob("MOCK_DELAY_CLAUDE", "2");
        Thread t = sendLater(e, "@claude primul", new Heard());
        waitWorking(e, "claude");
        noKnobs();
        ChatEngine.Route second = ChatEngine.parse("@claude al doilea");
        ChatEngine.Claim c = e.claimOrQueue(second);
        assertTrue(c.queued() > 0);
        IllegalStateException ise = assertThrows(IllegalStateException.class, () -> e.send(c, second, new Heard()));
        assertEquals("mesajul e în coadă", ise.getMessage());
        ChatEngine.Claim c3 = e.claimOrQueue(ChatEngine.parse("@claude al treilea"));
        assertTrue(c3.queued() > c.queued());
        List<ChatEngine.Queued> q = e.queued();
        assertEquals(2, q.size());
        assertEquals(new ChatEngine.Queued(c.queued(), List.of("claude"), "al doilea", false), q.get(0));
        assertEquals(new ChatEngine.Queued(c3.queued(), List.of("claude"), "al treilea", false), q.get(1));
        assertEquals(1, e.count());                          // waiting messages are not in the thread yet
        t.join(30_000);
        // Each goes when Claude is free, in the order they were written.
        waitFor(() -> safeCount(e) == 6, 60, "mesajele din coadă");
        waitFor(() -> e.queued().isEmpty() && e.working().isEmpty(), 30, "coada goală");
        List<ChatEngine.Entry> all = e.after(0);
        assertEquals(List.of("primul", "claude răspunde la: primul", "al doilea", "claude răspunde la: al doilea",
            "al treilea", "claude răspunde la: al treilea"), all.stream().map(ChatEngine.Entry::text).toList());
        assertEquals(List.of(1, 3, 5), all.stream().filter(x -> !x.isUser()).map(ChatEngine.Entry::replyTo).toList());
    }

    @Test
    void aMessageWaitsBehindAnEarlierOneForTheSameAgent() throws Exception {
        ChatEngine e = open(project("Ordine"));
        knob("MOCK_DELAY_CLAUDE", "2");
        Thread t = sendLater(e, "@claude lung", new Heard());
        waitWorking(e, "claude");
        noKnobs();
        // @both waits for Claude; a later @codex waits behind it, though Codex is free.
        ChatEngine.Claim both = e.claimOrQueue(ChatEngine.parse("@both împreună"));
        ChatEngine.Claim codex = e.claimOrQueue(ChatEngine.parse("@codex după"));
        assertTrue(both.queued() > 0);
        assertTrue(codex.queued() > 0);
        assertTrue(e.working().equals(List.of("claude")));
        // An unrelated agent with nothing waiting would go at once: here none is left (both have waits).
        t.join(30_000);
        waitFor(() -> e.queued().isEmpty() && e.working().isEmpty() && safeCount(e) == 7, 60, "coada");
        List<ChatEngine.Entry> all = e.after(0);
        int bothSeq = all.stream().filter(x -> x.text().equals("împreună")).findFirst().orElseThrow().seq();
        int codexSeq = all.stream().filter(x -> x.text().equals("după")).findFirst().orElseThrow().seq();
        assertTrue(bothSeq < codexSeq, "ordinea scrisă se păstrează: " + bothSeq + " < " + codexSeq);
    }

    @Test
    void takingAMessageOutOfTheQueueLetsTheNextOneGo() throws Exception {
        ChatEngine e = open(project("Scoate"));
        knob("MOCK_DELAY_CLAUDE", "3");
        Thread t = sendLater(e, "@claude lung", new Heard());
        waitWorking(e, "claude");
        noKnobs();
        ChatEngine.Claim both = e.claimOrQueue(ChatEngine.parse("@both împreună"));
        ChatEngine.Claim codex = e.claimOrQueue(ChatEngine.parse("@codex singur"));
        assertFalse(e.cancelQueued(987654));                 // not in the queue
        assertTrue(e.cancelQueued(both.queued()));
        assertFalse(e.cancelQueued(both.queued()));          // already out
        // Codex waited only behind the removed message: it goes now, while Claude still works.
        waitFor(() -> texts(e).contains("codex răspunde la: singur"), 30, "codex");
        assertEquals(List.of("claude"), e.working());
        assertTrue(e.queued().isEmpty());
        t.join(30_000);
        assertFalse(e.after(0).stream().anyMatch(x -> x.text().equals("împreună")));
        assertTrue(codex.queued() > 0);
    }

    @Test
    void stopEndsTheTurnsAndDropsWhatWaited() throws Exception {
        ChatEngine e = open(project("Stop"));
        knob("MOCK_DELAY_CLAUDE", "20");
        knob("MOCK_DELAY_CODEX", "20");
        Heard h = new Heard();
        long t0 = System.currentTimeMillis();
        Thread t = sendLater(e, "@both lucrați mult", h);
        waitWorking(e, "claude");
        waitWorking(e, "codex");
        e.claimOrQueue(ChatEngine.parse("@claude apoi asta"));
        assertEquals(1, e.queued().size());
        ChatEngine.cancel();
        t.join(30_000);
        assertTrue(System.currentTimeMillis() - t0 < 15_000, "oprit, nu așteptat");
        assertEquals(2, h.replies.size());
        assertFalse(h.reply("claude").ok());
        assertFalse(h.reply("codex").ok());
        assertTrue(e.queued().isEmpty());
        assertTrue(e.working().isEmpty());
        noKnobs();
        Thread.sleep(300);
        assertEquals(3, e.count());                          // the waiting message never went
        assertEquals(0, e.status().get(0).deliveredSeq());   // a stopped turn does not count as delivered
        assertTrue(send(e, "@claude din nou").reply("claude").ok());
    }

    @Test
    void aQueuedMessageGoesEvenIfItsEngineWasClosed() throws Exception {
        Path p = project("Închis");
        ChatEngine e = ChatEngine.open(p);
        ChatEngine watcher = open(p);
        knob("MOCK_DELAY_CLAUDE", "2");
        Thread t = sendLater(e, "@claude întâi", new Heard());
        waitWorking(e, "claude");
        noKnobs();
        assertTrue(e.claimOrQueue(ChatEngine.parse("@claude apoi")).queued() > 0);
        t.join(30_000);
        e.close();
        waitFor(() -> safeCount(watcher) == 4, 60, "mesajul din coadă");
        assertEquals("claude răspunde la: apoi", watcher.entry(4).text());
    }

    @Test
    void aFreeAgentGoesPastMessagesWaitingForTheOther() throws Exception {
        ChatEngine e = open(project("Trece"));
        knob("MOCK_DELAY_CLAUDE", "2");
        Thread t = sendLater(e, "@claude lung", new Heard());
        waitWorking(e, "claude");
        noKnobs();
        assertTrue(e.claimOrQueue(ChatEngine.parse("@claude apoi")).queued() > 0);
        ChatEngine.Route r = ChatEngine.parse("@codex acum");
        ChatEngine.Claim c = e.claimOrQueue(r);
        assertEquals(0, c.queued());
        Heard h = new Heard();
        e.send(c, r, h);
        assertEquals("codex răspunde la: acum", h.reply("codex").text());
        assertEquals(1, e.queued().size());
        t.join(30_000);
    }

    @Test
    void stopAlsoStopsARunningCommand() throws Exception {
        ChatEngine e = open(project("StopComandă"));
        e.command("!sleep 30");
        waitFor(() -> !e.live().isEmpty(), 5, "comanda pornită");
        Thread.sleep(300);
        long t0 = System.currentTimeMillis();
        ChatEngine.cancel();
        e.awaitChecks();
        assertTrue(System.currentTimeMillis() - t0 < 10_000);
        String text = e.last(1).get(0).text();
        assertTrue(text.startsWith("Comanda sleep 30: ❌ oprită (oprit de utilizator) · "), text);
    }

    private static List<String> texts(ChatEngine e) {
        try {
            return e.after(0).stream().map(ChatEngine.Entry::text).toList();
        } catch (Exception ex) {
            return List.of();
        }
    }

    private static int safeCount(ChatEngine e) {
        try {
            return e.count();
        } catch (Exception ex) {
            return -1;
        }
    }
}
