package com.aibrain.chat;

import com.aibrain.memory.ChatBridge;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Sessions the router renews by itself, with the note the old one leaves, for both agents; and the figures of the card. */
class RenewTest extends ChatEngineTestBase {

    private static final String NOTE = "Am terminat parserul. Urmează exportul. Alex nu vrea dependențe noi.";
    private final long was = RouterShadow.renewAt;

    @BeforeEach
    void small() throws Exception {
        RouterShadow.renewAt = 1_000;          // the mocks report 9k (Claude) and 30k (Codex) after a turn
        knob("MOCK_HANDOVER", NOTE);
    }

    @AfterEach
    void back() {
        RouterShadow.renewAt = was;
    }

    private static void lot(String kind, boolean unfinished) throws Exception {
        knob("MOCK_LOT", "{\"kind\":\"" + kind + "\",\"risk\":\"MEDIUM\",\"unfinished\":" + unfinished + ",\"why\":\"exportul\"}");
    }

    private ChatEngine adaptive(String name) throws Exception {
        ChatEngine e = open(project(name));
        e.command("/router adaptive");
        return e;
    }

    private static List<String> argv(JsonNode call) {
        List<String> out = new ArrayList<>();
        for (JsonNode a : call.path("argv")) out.add(a.asText());
        return out;
    }

    private static boolean resumes(JsonNode call) {
        return argv(call).contains("--resume") || argv(call).contains("resume");
    }

    private static String session(ChatEngine e, String agent) throws Exception {
        return e.status().stream().filter(s -> s.agent().equals(agent)).findFirst().orElseThrow().sessionId();
    }

    @Test
    void aLargeSessionEndsWithItsLotAndHandsTheWorkOverForBothAgents() throws Exception {
        for (String agent : List.of("claude", "codex")) {
            ChatEngine e = adaptive("renew-" + agent);
            lot("STANDARD", false);
            send(e, "@" + agent + " fă parserul");
            String old = session(e, agent);
            ChatEngine.Entry r = send(e, "@" + agent + " continuă").reply(agent);
            assertTrue(r.ok(), r.text());
            var calls = calls(agent);
            assertEquals(3, calls.size(), agent);
            assertTrue(resumes(calls.get(1)) && argv(calls.get(1)).contains(old), "predarea o scrie sesiunea veche");
            assertFalse(resumes(calls.get(2)), "lucrul pornește într-una nouă");
            String prompt = calls.get(2).path("stdin").asText();
            assertTrue(prompt.contains("It knew the thread up to #") && prompt.contains("<handover>\n" + NOTE + "\n</handover>") && prompt.contains("fă parserul")
                && prompt.contains(Prompts.THRIFT_HINT) && !prompt.contains("The user started a new session"), prompt);
            assertNotEquals(old, session(e, agent));
            // Seen on every screen: the line, and the note under it.
            ChatEngine.Entry stored = e.entry(r.seq());
            assertEquals(ChatEngine.SESSION, stored.steps().get(0).kind());
            String html = ThreadHtml.entry(stored);
            assertTrue(html.contains("↻ Sesiune nouă: cea veche ajunsese la ") && html.contains("Alex nu vrea dependențe noi"), html);
            assertEquals(1, html.split("Sesiune nouă", -1).length - 1, "nu apare și între pași");
            assertTrue(ThreadHtml.pending(agent, 3, stored.steps()).contains("class=\"renewed\""));
        }
    }

    @Test
    void whatNeedsTheSessionKeepsIt() throws Exception {
        ChatEngine e = adaptive("renew-not");
        lot("STANDARD", false);
        send(e, "@codex fă parserul");
        lot("STANDARD", true);
        send(e, "@codex continuă");                       // it stopped midway
        lot("GIT", false);
        send(e, "@codex fă commit");
        lot("STANDARD", false);
        send(e, "@codex Ce face README?");
        send(e, "@codex nu merge butonul");               // a correction
        knob("MOCK_LOT", "nu știu");
        send(e, "@codex continuă");                       // not read: nothing is assumed
        var calls = calls("codex");
        assertEquals(6, calls.size());
        for (JsonNode c : calls.subList(1, 6)) assertTrue(resumes(c), argv(c).toString());
        e.command("/router off");
        lot("STANDARD", false);
        send(e, "@codex continuă");
        assertTrue(resumes(calls("codex").get(6)), "doar routerul adaptiv o face");
    }

    @Test
    void afterAStoppedOrFailedTurnTheSessionStaysWhateverTheModelSays() throws Exception {
        ChatEngine e = adaptive("renew-after-fail");
        lot("STANDARD", true);
        send(e, "@codex fă parserul");
        knob("MOCK_FAIL_CODEX", "1");
        send(e, "@codex continuă");
        noKnobs();
        lot("STANDARD", false);
        send(e, "@codex scuze, continuă");
        var calls = calls("codex");
        assertEquals(3, calls.size());
        assertTrue(resumes(calls.get(2)));
    }

    @Test
    void withoutANoteTheNewSessionStartsFromTheLastMessages() throws Exception {
        ChatEngine e = adaptive("renew-nonote");
        lot("STANDARD", false);
        send(e, "@claude fă parserul");
        knob("MOCK_FAIL_HANDOVER", "1");
        ChatEngine.Entry r = send(e, "@claude continuă").reply("claude");
        assertTrue(r.ok(), r.text());
        JsonNode call = calls("claude").get(2);
        assertFalse(resumes(call));
        assertFalse(call.path("stdin").asText().contains("<handover>"));
        assertTrue(e.entry(r.seq()).steps().get(0).text().contains("fără predare scrisă"));
    }

    @Test
    void stopDuringTheNoteStartsNothingAndKeepsTheOldSession() throws Exception {
        ChatEngine e = adaptive("renew-stop");
        lot("STANDARD", false);
        send(e, "@codex fă parserul");
        String old = session(e, "codex");
        knob("MOCK_DELAY_HANDOVER", "15");
        Heard h = new Heard();
        Thread t = sendLater(e, "@codex continuă", h);
        waitWorking(e, "codex");
        assertTrue(e.live().get(0).steps().get(0).text().startsWith("Pregătesc o sesiune nouă"));
        waitFor(() -> Agents.LIVE.size() > 0, 5, "predarea nu a pornit");
        e.stop();
        join(t);
        assertEquals("oprit de utilizator", h.reply("codex").text());
        assertEquals(1, calls("codex").size(), "nici predarea, nici turul nu s-au încheiat");
        assertEquals(old, session(e, "codex"));
    }

    @Test
    void aTurnCutShortGoesOnInItsNewSession() throws Exception {
        ChatEngine e = adaptive("renew-cut");
        lot("STANDARD", false);
        send(e, "@codex fă parserul");
        String old = session(e, "codex");
        knob("MOCK_FAIL_CODEX", "1");
        assertFalse(send(e, "@codex continuă").reply("codex").ok());
        assertNotEquals(old, session(e, "codex"));
        noKnobs();
        lot("STANDARD", true);
        send(e, "@codex continuă");
        var calls = calls("codex");
        assertTrue(argv(calls.get(calls.size() - 1)).contains(session(e, "codex")));
        assertTrue(resumes(calls.get(calls.size() - 1)));
    }

    @Test
    void oneLotInFourStaysOnTheUsersModelToCompare() throws Exception {
        ChatEngine e = adaptive("renew-control");
        e.command("/check true");
        lot("STANDARD", false);
        List<Boolean> cheap = new ArrayList<>();
        String note = null;
        for (int i = 0; i < 8; i++) {
            note = send(e, "@codex super, continuă").reply("codex").note();
            var calls = calls("codex");
            cheap.add(argv(calls.get(calls.size() - 1)).contains("gpt-6.1-terra"));
        }
        assertEquals(List.of(true, true, true, false, true, true, true, false), cheap);
        assertEquals("router: modelul tău, pentru comparație · exportul", note);
        // The note is written on the model the old session ran on.
        assertTrue(argv(calls("codex").get(1)).contains("gpt-6.1-terra"));
        var rows = e.routerCard().get(0).rows();
        assertEquals("Codex", e.routerCard().get(0).name());
        assertTrue(rows.stream().anyMatch(r -> r.label().equals("Model mai ieftin: 6 loturi")), rows.toString());
        assertTrue(rows.stream().anyMatch(r -> r.label().equals("Modelul tău, comparație: 2 loturi")), rows.toString());
        assertTrue(rows.stream().anyMatch(r -> r.label().equals("Sesiuni noi automat") && r.value().startsWith("7 · ")), rows.toString());
    }

    @Test
    void theCardAddsTheNoteToItsLotAndComparesCosts() throws Exception {
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            String at = Instant.now().toString(), card = "card-" + System.nanoTime();   // the database outlives a run
            long thread = System.nanoTime();
            Object[][] turns = {   // seq, outcome, model, new input, cache read, output, gate, feedback, group
                {1, "ok", "gpt-6.1-terra", 100_000, 2_000_000, 20_000, "pass", "good", "cheap"},       // 0.1+0.1+0.1
                {1, "handover", "gpt-6.2-sol", 50_000, 0, 0, null, null, null},                        // 0.1
                {3, "ok", "gpt-6.2-sol", 100_000, 4_000_000, 20_000, "fail", "bad", "control"},        // 0.2+0.4+0.2
                {5, "ok", null, null, null, null, null, null, null}};
            for (Object[] t : turns) {
                s.run("INSERT INTO chat_turn_metrics(project,thread_id,seq,agent,started_at,outcome,model,input_uncached,cache_read,output,"
                    + "gate,feedback) VALUES(?,?,?,'codex',?,?,?,?,?,?,?,?)", card, thread, t[0], at, t[1], t[2], t[3], t[4], t[5], t[6], t[7]);
                if (t[8] != null) s.saveRoute(thread, (Integer) t[0], "codex", "test", "{\"group\":\"" + t[8] + "\"}");
            }
            var sections = RouterCard.of(s, card, Instant.now().plusSeconds(5));
            assertEquals(1, sections.size());
            var v = sections.get(0).rows().stream().map(RouterCard.Row::value).toList();
            assertEquals("≈ $0,60 · 42% context recitit", v.get(0));
            assertEquals("niciuna încă", v.get(1));
            assertEquals("≈ $0,40 pe lot\nteste: 1 trecut, 0 picate\nreacțiile tale: 1 bună, 0 rele", v.get(2));
            assertEquals("≈ $0,80 pe lot\nteste: 0 trecute, 1 picat\nreacțiile tale: 0 bune, 1 rea", v.get(3));
            assertEquals("−50% · încă puține loturi", v.get(4));
            assertTrue(RouterCard.of(s, "fără-tururi", Instant.now()).isEmpty());
        }
    }
}
