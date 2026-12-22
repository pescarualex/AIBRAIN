package com.aibrain.chat;

import com.aibrain.memory.ChatBridge;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Sessions the router renews by itself, from the journal AIBRAIN keeps of the thread, for both agents; and the figures of the card. */
class RenewTest extends ChatEngineTestBase {

    private static final String NOTHING = "{\"close\":[],\"add\":[]}";
    private final long was = RouterShadow.renewAt;
    private final double hard = RouterShadow.hardRenew;

    private static String line(int seq, String kind, String text) {
        return "{\"seq\":" + seq + ",\"kind\":\"" + kind + "\",\"text\":\"" + text + "\"}";
    }

    private static List<Map<String, Object>> rows(long thread, String kind) throws Exception {
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            return s.rows("SELECT * FROM chat_journal WHERE thread_id=? AND kind=? ORDER BY id", thread, kind);
        }
    }

    private static List<String> journal(long thread) throws Exception {
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            return s.rows("SELECT * FROM chat_journal WHERE thread_id=? ORDER BY id", thread).stream()
                .map(r -> "#" + r.get("seq") + " " + r.get("kind") + " " + r.get("text") + (r.get("closed") == null ? "" : " (închis #" + r.get("closed") + ")")).toList();
        }
    }

    /** The journal is written in the background: wait until it holds every answer. */
    private static void written(long thread) throws Exception {
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            for (int i = 0; i < 100 && Journal.behind(s, thread, Integer.MAX_VALUE) > 0; i++) Thread.sleep(50);
            assertEquals(0, Journal.behind(s, thread, Integer.MAX_VALUE));
        }
    }

    @BeforeEach
    void small() throws Exception {
        RouterShadow.renewAt = 1_000;          // the mocks report 9k (Claude) and 30k (Codex) after a turn
        knob("MOCK_JOURNAL", NOTHING);
    }

    @AfterEach
    void back() {
        RouterShadow.renewAt = was;
        RouterShadow.hardRenew = hard;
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
    void aLargeSessionEndsWithItsLotAndTheNewOneStartsFromTheJournalForBothAgents() throws Exception {
        for (String agent : List.of("claude", "codex")) {
            ChatEngine e = adaptive("renew-" + agent);
            lot("STANDARD", false);
            knob("MOCK_JOURNAL", "{\"close\":[],\"add\":[" + line(2, "open", "Exportul nu e început.") + ","
                + line(1, "rule", "Alex nu vrea dependențe noi.") + "," + line(2, "zgomot", "Nu intră.") + "]}");
            send(e, "@" + agent + " fă parserul fără biblioteci noi, te rog frumos");
            written(e.threadId());
            knob("MOCK_JOURNAL", NOTHING);
            String old = session(e, agent);
            ChatEngine.Entry r = send(e, "@" + agent + " continuă").reply(agent);
            assertTrue(r.ok(), r.text());
            var calls = calls(agent);
            assertEquals(2, calls.size(), "sesiunea veche nu mai e întrebată nimic");
            assertFalse(resumes(calls.get(1)), "lucrul pornește într-una nouă");
            String prompt = calls.get(1).path("stdin").asText();
            assertTrue(prompt.contains("- Exportul nu e început. (#2)") && prompt.contains("- Alex nu vrea dependențe noi. (#1)")
                && prompt.contains("<requests>\n#2 fă parserul fără biblioteci noi") && prompt.contains("AND seq=N")
                && prompt.contains(Prompts.THRIFT_HINT) && !prompt.contains("Nu intră") && !prompt.contains("The user started a new session"), prompt);
            assertNotEquals(old, session(e, agent));
            // Seen on every screen: the line, and the journal under it.
            ChatEngine.Entry stored = e.entry(r.seq());
            assertEquals(ChatEngine.SESSION, stored.steps().get(0).kind());
            String html = ThreadHtml.entry(stored);
            assertTrue(html.contains("↻ Sesiune nouă: cea veche ajunsese la ") && html.contains("Rămas deschis")
                && html.contains("Alex nu vrea dependențe noi"), html);
            assertEquals(1, html.split("Sesiune nouă", -1).length - 1, "nu apare și între pași");
            assertTrue(ThreadHtml.pending(agent, 3, stored.steps()).contains("class=\"renewed\""));
            assertEquals(List.of("Rămas deschis", "Cum vrei să se lucreze"),
                e.journalCard().stream().map(RouterCard.Section::name).toList());
        }
    }

    @Test
    void theJournalOnlyAddsLinesAndClosesOldOnes() throws Exception {
        ChatEngine e = adaptive("journal-lines");
        long t = e.threadId();
        lot("STANDARD", true);
        knob("MOCK_JOURNAL", "{\"close\":[],\"add\":[" + line(2, "open", "Exportul.") + "]}");
        send(e, "@codex fă parserul");
        written(t);
        long id;
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            id = ((Number) s.rows("SELECT id FROM chat_journal WHERE thread_id=?", t).get(0).get("id")).longValue();
        }
        // An id of another thread is left alone; a number outside the batch becomes the batch's last message.
        knob("MOCK_JOURNAL", "{\"close\":[" + id + ",999999],\"add\":[" + line(77, "done", "Exportul e gata.") + "]}");
        send(e, "@codex fă exportul");
        written(t);
        assertEquals(List.of("#2 open Exportul. (închis #5)", "#5 done Exportul e gata."), journal(t));
        var second0 = calls("journal");
        String second = second0.get(second0.size() - 1).path("stdin").asText();
        assertTrue(second.contains(id + " open Exportul.") && second.contains("#4 user:\nfă exportul") && !second.contains("#2 user"), second);
        // A decision is closed only with its new version.
        knob("MOCK_JOURNAL", "{\"close\":[],\"add\":[" + line(6, "decision", "Patru etape.") + "]}");
        send(e, "@codex planul");
        written(t);
        long plan = ((Number) rows(t, "decision").get(0).get("id")).longValue();
        knob("MOCK_JOURNAL", "{\"close\":[" + plan + "],\"add\":[" + line(8, "fact", "Taskurile sunt create.") + "]}");
        send(e, "@codex creează taskurile");
        written(t);
        assertNull(rows(t, "decision").get(0).get("closed"), "fără o decizie nouă rămâne");
        knob("MOCK_JOURNAL", "{\"close\":[" + plan + "],\"add\":[" + line(10, "decision", "Trei etape.") + "]}");
        send(e, "@codex doar trei etape");
        written(t);
        assertEquals(List.of("Patru etape. (închis #11)", "Trei etape."),
            rows(t, "decision").stream().map(r -> r.get("text") + (r.get("closed") == null ? "" : " (închis #" + r.get("closed") + ")")).toList());
        // The plan has one line at a time.
        knob("MOCK_JOURNAL", "{\"close\":[],\"add\":[],\"plan\":\"Plan în 3 etape (#12): rămân 2 și 3.\"}");
        send(e, "@codex etapa 1");
        written(t);
        knob("MOCK_JOURNAL", "{\"close\":[],\"add\":[],\"plan\":null}");
        send(e, "@codex o întrebare");
        written(t);
        knob("MOCK_JOURNAL", "{\"close\":[],\"add\":[],\"plan\":\"Plan în 3 etape (#12): rămâne 3.\"}");
        send(e, "@codex etapa 2");
        written(t);
        assertEquals(List.of("Plan în 3 etape (#12): rămân 2 și 3. (închis #17)", "Plan în 3 etape (#12): rămâne 3."),
            rows(t, "plan").stream().map(r -> r.get("text") + (r.get("closed") == null ? "" : " (închis #" + r.get("closed") + ")")).toList());
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            assertTrue(Journal.text(s, t, false).startsWith("**Planul în lucru**\n\n- Plan în 3 etape (#12): rămâne 3."), Journal.text(s, t, false));
        }
        knob("MOCK_JOURNAL", "{\"close\":[],\"add\":[],\"plan\":\"\"}");
        send(e, "@codex etapa 3");
        written(t);
        assertTrue(rows(t, "plan").stream().allMatch(r -> r.get("closed") != null), "terminat");
        var asked = calls("journal");
        e.command("/router off");
        send(e, "@codex gata");
        Thread.sleep(300);
        assertEquals(asked.size(), calls("journal").size(), "fără router adaptiv nu se ține jurnal");
    }

    @Test
    void openWorkTheTrackerHasAsDeliveredIsNotShownAsOpen() throws Exception {
        Path db = Path.of(env("HOME"), ".devtrack", "tracker.sqlite3");
        Files.createDirectories(db.getParent());
        Files.deleteIfExists(db);
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE items(id INTEGER PRIMARY KEY, kind TEXT, status TEXT)");
            st.execute("INSERT INTO items VALUES(1,'task','Resolved'),(2,'task','Needs Retest'),(3,'bug','Needs Retest'),(4,'task','Open')");
        }
        ChatEngine e = adaptive("journal-devtrack");
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            String[][] lines = {{"1", "open", "TASK-1 de terminat"}, {"1", "open", "TASK-2 de probat"}, {"1", "open", "BUG-003 pe Windows"},
                {"1", "open", "TASK-1 și TASK-4 rămân"}, {"2", "done", "TASK-2 a trecut proba"}};
            for (String[] l : lines)
                s.run("INSERT INTO chat_journal(thread_id,seq,kind,text,created_at) VALUES(?,?,?,?,'')", e.threadId(), Integer.parseInt(l[0]), l[1], l[2]);
            String text = Journal.text(s, e.threadId(), true);
            assertFalse(text.contains("TASK-1 de terminat") || text.contains("TASK-2 de probat"), text);
            assertTrue(text.contains("BUG-003 pe Windows [DevTrack: BUG-003 Needs Retest] (#1)")
                && text.contains("rămân [DevTrack: TASK-1 Resolved, TASK-4 Open]"), text);
        } finally {
            Files.delete(db);
        }
    }

    @Test
    void withoutAnUpToDateJournalTheSessionStays() throws Exception {
        RouterShadow.hardRenew = 10;                      // large, not huge: see aHugeSessionEndsAlsoWithoutItsJournal
        ChatEngine e = adaptive("renew-behind");
        lot("STANDARD", false);
        knob("MOCK_JOURNAL", "fail");
        send(e, "@claude fă parserul");
        assertTrue(send(e, "@claude continuă").reply("claude").ok());
        assertTrue(resumes(calls("claude").get(1)));
        knob("MOCK_JOURNAL", NOTHING);                    // it catches up before the turn
        send(e, "@claude continuă");
        assertFalse(resumes(calls("claude").get(2)));
    }

    @Test
    void whatNeedsTheSessionKeepsIt() throws Exception {
        RouterShadow.hardRenew = 1_000;                   // large, not huge: see aHugeSessionEndsEvenInsideItsWork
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
    void aHugeSessionEndsEvenInsideItsWork() throws Exception {
        // Above renewAt × hardRenew a "continuă" or a question no longer keeps the session: the journal carries it.
        RouterShadow.renewAt = 20_000;                    // the mock reports 30k after the first Codex turn, 40k after the second
        RouterShadow.hardRenew = 1.75;                    // 35k
        ChatEngine e = adaptive("renew-huge");
        lot("STANDARD", false);
        send(e, "@codex fă parserul");
        lot("STANDARD", true);
        send(e, "@codex continuă");                       // 30k: large, inside its work, kept
        assertTrue(resumes(calls("codex").get(1)));
        lot("EXPLORE", true);
        ChatEngine.Entry r = send(e, "@codex continuă, ce mai e de făcut?").reply("codex");   // 40k: huge
        assertTrue(r.ok(), r.text());
        assertFalse(resumes(calls("codex").get(2)), "sesiunea prea mare se încheie și în mijlocul lucrului");
        assertEquals(ChatEngine.SESSION, e.entry(r.seq()).steps().get(0).kind());
        // A correction still needs the session that made the mistake, however large.
        send(e, "@codex continuă");                       // 30k: kept
        send(e, "@codex continuă");                       // 40k: renewed
        send(e, "@codex continuă");                       // 30k: kept, the session is at 40k again
        lot("STANDARD", true);
        send(e, "@codex nu merge butonul");
        assertTrue(resumes(calls("codex").get(calls("codex").size() - 1)), "o corectură rămâne în sesiunea ei");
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
    void aTurnStoppedBeforeItDidAnythingDoesNotKeepTheSession() throws Exception {
        ChatEngine e = adaptive("renew-empty-stop");
        long t = e.threadId();
        lot("STANDARD", false);
        Map<String, Object> none = Map.of();
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            s.append(t, "user", "codex", null, "ok", "fă parserul", null);
            s.append(t, "codex", "user", 1, "ok", "gata", "s1");
            int stopped = s.append(t, "codex", "user", 1, "error", "oprit de utilizator", "s1");
            s.saveSteps(t, stopped, List.of(new ChatEngine.Step("note", "Mă uit.")));
            assertFalse(LotReader.read(s, t, 99, "codex", "fă exportul", false, none, true).unfinished(), "nu a făcut nimic");
            int worked = s.append(t, "codex", "user", 1, "error", "oprit de utilizator", "s1");
            s.saveSteps(t, worked, List.of(new ChatEngine.Step("note", "Mă uit."), new ChatEngine.Step("run", "mvn test")));
            assertTrue(LotReader.read(s, t, 99, "codex", "fă exportul", false, none, true).unfinished(), "a lucrat");
            s.append(t, "codex", "user", 1, "error", "oprit de utilizator", "s1");
            assertTrue(LotReader.read(s, t, 99, "codex", "fă exportul", false, none, true).unfinished(), "lucrul dinainte e tot acolo");
            s.append(t, "codex", "user", 1, "ok", "gata", "s1");
            assertFalse(LotReader.read(s, t, 99, "codex", "fă exportul", false, none, true).unfinished());
        }
    }

    @Test
    void oneLotInFourStaysOnTheUsersModelToCompare() throws Exception {
        ChatEngine e = adaptive("renew-control");
        e.command("/check true");
        knob("MOCK_LOT", "{\"kind\":\"STANDARD\",\"risk\":\"MEDIUM\",\"unfinished\":false,\"relation\":\"NEW\",\"why\":\"exportul\"}");
        List<Boolean> cheap = new ArrayList<>();
        String note = null;
        for (int i = 0; i < 8; i++) {
            note = send(e, "@codex repară lotul " + i).reply("codex").note();
            var calls = calls("codex");
            cheap.add(argv(calls.get(calls.size() - 1)).contains("gpt-6.1-terra"));
        }
        assertEquals(List.of(true, true, true, false, true, true, true, false), cheap);
        assertEquals("router: modelul tău, pentru comparație · exportul", note);
        var rows = e.routerCard().get(0).rows();
        assertEquals("Codex", e.routerCard().get(0).name());
        assertTrue(rows.stream().anyMatch(r -> r.label().equals("Model mai ieftin: 6 loturi")), rows.toString());
        assertTrue(rows.stream().anyMatch(r -> r.label().equals("Modelul tău, comparație: 2 loturi")), rows.toString());
        assertTrue(rows.stream().anyMatch(r -> r.label().equals("Sesiuni noi automat") && r.value().startsWith("7 · ")), rows.toString());
    }

    @Test
    void theCardComparesCosts() throws Exception {
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            String at = Instant.now().toString(), card = "card-" + System.nanoTime();   // the database outlives a run
            long thread = System.nanoTime();
            Object[][] turns = {   // seq, outcome, model, new input, cache read, output, gate, feedback, group
                {1, "ok", "gpt-6.1-terra", 100_000, 2_000_000, 20_000, "pass", "good", "cheap"},       // 0.1+0.1+0.1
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
            assertEquals("≈ $0,55 · 45% context recitit", v.get(0));
            assertEquals("routerul e oprit", v.get(1));
            assertEquals("≈ $0,30 pe lot\nteste: 1 trecut, 0 picate\nreacțiile tale: 1 bună, 0 rele", v.get(2));
            assertEquals("≈ $0,80 pe lot\nteste: 0 trecute, 1 picat\nreacțiile tale: 0 bune, 1 rea", v.get(3));
            assertEquals("−62% · încă puține loturi", v.get(4));
            assertTrue(RouterCard.of(s, "fără-tururi", Instant.now()).isEmpty());
        }
    }
}
