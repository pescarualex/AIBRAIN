package com.aibrain.chat;

import com.aibrain.memory.ChatBridge;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Adaptive execution through the engine, with the mock CLIs: what each call actually gets. */
class AdaptiveTest extends ChatEngineTestBase {

    private List<String> argv(String agent) throws Exception {
        var mine = calls(agent);
        List<String> out = new ArrayList<>();
        for (JsonNode a : mine.get(mine.size() - 1).path("argv")) out.add(a.asText());
        return out;
    }

    private String prompt(String agent) throws Exception {
        var mine = calls(agent);
        return mine.get(mine.size() - 1).path("stdin").asText();
    }

    private static String after(List<String> args, String flag) {
        int i = args.indexOf(flag);
        return i < 0 ? null : args.get(i + 1);
    }

    /** The model the last turn of this agent was started on; null = the user's own. */
    private String model(String agent) throws Exception {
        return after(argv(agent), agent.equals("codex") ? "-m" : "--model");
    }

    /** What the small model answers when the router asks it about the next messages. */
    private static void lot(String kind, String risk, String why) throws Exception {
        knob("MOCK_LOT", "{\"kind\":\"" + kind + "\",\"risk\":\"" + risk + "\",\"why\":\"" + why + "\"}");
    }

    private static void lot(String kind, String risk, String why, String relation) throws Exception {
        knob("MOCK_LOT", "{\"kind\":\"" + kind + "\",\"risk\":\"" + risk + "\",\"why\":\"" + why + "\",\"relation\":\"" + relation + "\"}");
    }

    private ChatEngine adaptive(String name) throws Exception {
        ChatEngine e = open(project(name));
        e.command("/router adaptive");
        return e;
    }

    private static final String TERRA = "gpt-6.1-terra";
    /** The user's Codex model (no config.toml in the tests: Codex's default). A resumed Codex session keeps the model of
     *  its last turn, so leaving one the router chose names this one. */
    private static final String OWN = "gpt-6.2-sol";

    // ---- nothing but the message from the user ----

    @Test
    void ordinaryWorkGoesDownByItselfAndRunsTheProjectsTests() throws Exception {
        var dir = project("auto-work");
        java.nio.file.Files.writeString(dir.resolve("gradlew"), "#!/bin/sh\nexit 0\n");
        dir.resolve("gradlew").toFile().setExecutable(true);
        ChatEngine e = open(dir);
        e.command("/router adaptive");
        lot("STANDARD", "MEDIUM", "reparații la editor");
        knob("MOCK_EDIT_CODEX", "src/nou.txt");
        Heard h = send(e, "@codex super! continua");
        e.awaitChecks();
        assertEquals(TERRA, model("codex"));
        assertEquals("router: gpt-6.1-terra medium · reparații la editor", e.entry(h.reply("codex").seq()).note());
        assertTrue(last(e).text().contains("✅ trece") && last(e).text().contains("./gradlew test"), last(e).text());
        // Subagents and the user's MCP servers stay.
        assertFalse(argv("codex").contains("--disable"), argv("codex").toString());
        assertFalse(argv("codex").stream().anyMatch(a -> a.startsWith("mcp_servers.")), argv("codex").toString());
    }

    @Test
    void workStaysOnTheUsersModelWithoutTestsOrWithCheckOff() throws Exception {
        ChatEngine e = adaptive("auto-notests");
        lot("STANDARD", "LOW", "reparații");
        send(e, "@codex continuă");
        assertNull(model("codex"));
        java.nio.file.Files.writeString(e.root().resolve("gradlew"), "#!/bin/sh\n");
        e.command("/check off");
        send(e, "@codex continuă");
        assertNull(model("codex"));
    }

    @Test
    void theRiskStaysWithTheWorkAndNotWithTheNextOne() throws Exception {
        ChatEngine e = adaptive("auto-risk");
        e.command("/check true");
        lot("CRITICAL", "HIGH", "schimbă autentificarea");
        send(e, "@codex schimbă autentificarea");
        assertNull(model("codex"));
        lot("STANDARD", "MEDIUM", "reparații");
        send(e, "@codex super, continuă");
        assertNull(model("codex"), "aceeași lucrare: un „continuă” nu îi scade riscul");
        send(e, "@codex continuă cu bugurile din autentificare");
        assertNull(model("codex"), "citit mai ușor, dar tot lucrarea aceea");
        lot("STANDARD", "MEDIUM", "reparații", "NEW");
        send(e, "@codex acum corectează exportul din raport");
        assertEquals(TERRA, model("codex"), "altă lucrare: riscul celei vechi nu trece la ea");
    }

    @Test
    void aWordDoesNotMakeTheWorkCriticalButADestructiveCommandDoes() throws Exception {
        ChatEngine e = adaptive("auto-words");
        e.command("/check true");
        lot("STANDARD", "MEDIUM", "repară suita");
        send(e, "@codex vezi de ce a fost blocată suita de securitate și repar-o");
        assertEquals(TERRA, model("codex"));
        send(e, "@codex git reset --hard te rog");
        assertEquals(OWN, model("codex"), "sesiunea era pe terra: modelul tău e numit");
    }

    @Test
    void aRunningSessionKeepsItsModelForQuestionsCommitsAndReviews() throws Exception {
        ChatEngine e = adaptive("auto-cache");
        e.command("/check true");
        lot("REVIEW", "MEDIUM", "caută buguri");
        send(e, "@codex sapă peste tot");
        assertNull(model("codex"), "un audit nou rămâne pe modelul tău");
        lot("GIT", "LOW", "commit");
        send(e, "@codex fă commit");
        assertNull(model("codex"), "pentru un commit nu se reconstruiește cache-ul");
        lot("STANDARD", "MEDIUM", "repară bugurile");
        send(e, "@codex repară-le");
        assertEquals(TERRA, model("codex"));
        for (String[] light : new String[][]{{"GIT", "LOW"}, {"EXPLORE", "LOW"}, {"REVIEW", "MEDIUM"}}) {
            lot(light[0], light[1], "x");
            send(e, "@codex mai departe");
            assertEquals(TERRA, model("codex"), light[0]);
        }
    }

    @Test
    void aRoutersQuestionModelIsNotKeptForWork() throws Exception {
        ChatEngine e = adaptive("auto-read");
        send(e, "@both Ce face README?");
        assertTrue(calls("router").isEmpty(), "o întrebare clară nu cere alt apel");
        assertEquals("haiku", model("claude"));
        assertEquals("low", after(argv("claude"), "--effort"));
        assertEquals(TERRA, model("codex"));
        for (String agent : List.of("claude", "codex")) assertTrue(prompt(agent).contains(Prompts.ROUTED_HINT + "</aibrain-chat>"), agent);
        lot("REVIEW", "MEDIUM", "audit");
        send(e, "@codex fă un audit");
        assertEquals(OWN, model("codex"));
        assertFalse(prompt("codex").contains(Prompts.ROUTED_HINT));
        lot("COMPLEX_DEBUG", "MEDIUM", "eșec neclar");
        send(e, "@claude vezi de ce pică");          // Claude resumes on its session's model: a new session
        assertNull(model("claude"));
        assertFalse(argv("claude").contains("--resume"));
    }

    // ---- what brings the work back up ----

    @Test
    void aFailedCheckMovesTheNextTurnUpOnceAndTheNextLotStartsAgain() throws Exception {
        ChatEngine e = adaptive("auto-gate");
        e.command("/check false");
        lot("STANDARD", "MEDIUM", "reparații");
        knob("MOCK_EDIT_CODEX", "src/nou.txt");
        send(e, "@codex continuă");
        e.awaitChecks();
        assertEquals(TERRA, model("codex"));
        assertEquals(1, calls("codex").size(), "turul nu se reia singur");
        int asked = calls("router").size();
        noKnobs();
        e.command("/check true");
        send(e, "@codex continuă");
        assertEquals(OWN, model("codex"), "treapta următoare e modelul tău");
        assertEquals(asked, calls("router").size(), "nu mai e nimic de citit");
        send(e, "@codex super, continuă");
        assertNull(model("codex"), "treapta urcată rămâne cât lucrarea");
        lot("STANDARD", "MEDIUM", "alt lot", "NEW");
        send(e, "@codex repară acum exportul");
        assertEquals(TERRA, model("codex"));
    }

    @Test
    void claudeGoesUpInsideItsChainAndCountsTheEscalation() throws Exception {
        ChatEngine e = adaptive("auto-gate-claude");
        e.command("/check false");
        lot("STANDARD", "LOW", "reparații");
        knob("MOCK_EDIT_CLAUDE", "src/nou.txt");
        send(e, "@claude începe");
        e.awaitChecks();
        assertEquals("medium", after(argv("claude"), "--effort"));
        noKnobs();
        send(e, "@claude încă o dată");
        e.awaitChecks();
        assertEquals("sonnet", model("claude"));
        assertEquals("high", after(argv("claude"), "--effort"));
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            var rows = s.rows("SELECT escalations FROM chat_turn_metrics WHERE project=? ORDER BY id", e.project());
            assertEquals(List.of(0, 1), rows.stream().map((Map<String, Object> r) -> ((Number) r.get("escalations")).intValue()).toList());
        }
    }

    @Test
    void anUnhappyAnswerMovesUpAndBothVerdictsAreRecorded() throws Exception {
        ChatEngine e = adaptive("auto-verdict");
        e.command("/check true");
        lot("STANDARD", "MEDIUM", "reparații");
        send(e, "@codex repară");
        send(e, "@codex super! continuă");
        assertEquals(TERRA, model("codex"));
        send(e, "@codex tot nu merge butonul");
        assertEquals(OWN, model("codex"));
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            var rows = s.rows("SELECT feedback FROM chat_turn_metrics WHERE project=? ORDER BY id", e.project());
            assertEquals("good", rows.get(0).get("feedback"));
            assertEquals("bad", rows.get(1).get("feedback"));
            assertNull(rows.get(2).get("feedback"));
        }
        String kpi = e.command("/kpi").text();
        assertTrue(kpi.contains("Pe fel de lucru și model") && kpi.contains("standard · "), kpi);
    }

    @Test
    void aCodexSessionLeftOnTheRoutersModelGoesBackEvenWithTheRouterOff() throws Exception {
        // Codex resumes on the model of the session's last turn: without -m a session the router put on terra stays there.
        ChatEngine e = adaptive("auto-back");
        e.command("/check true");
        lot("STANDARD", "MEDIUM", "reparații");
        send(e, "@codex repară");
        assertEquals(TERRA, model("codex"));
        e.command("/router off");
        Heard h = send(e, "@codex continuă");
        assertEquals(OWN, model("codex"));
        assertTrue(argv("codex").contains("resume"), "aceeași sesiune, alt model");
        assertEquals("router: înapoi pe modelul tău", h.reply("codex").note());
        assertFalse(prompt("codex").contains(Prompts.ROUTED_HINT), "nu e o tură rutată");
        send(e, "@codex continuă");
        assertNull(model("codex"), "de acum sesiunea e pe modelul tău");
    }

    // ---- a dearer model only when named ----

    @Test
    void hardWorkStaysOnTheUsersModelAndProposesTheDearerOne() throws Exception {
        ChatEngine e = adaptive("auto-hard");
        lot("ARCHITECTURE", "MEDIUM", "subsistem nou");
        Heard h = send(e, "@codex construiește subsistemul");
        assertNull(model("codex"));
        String note = h.reply("codex").note();
        assertTrue(note.startsWith("router: modelul tău · subsistem nou") && note.contains("„continuă cu astra”"), note);
        send(e, "@codex continuă cu astra");
        assertEquals("gpt-6.2-astra", model("codex"));
        send(e, "@codex continuă");
        assertEquals("gpt-6.2-astra", model("codex"), "modelul numit ține cât lucrarea");
        Heard back = send(e, "@codex revino la selecția automată a modelului");
        assertEquals(OWN, model("codex"));
        assertEquals("medium", after(argv("codex"), "-c").replaceAll(".*\"(.*)\"", "$1"));
        assertTrue(back.reply("codex").note().startsWith("router: înapoi pe modelul tău"), back.reply("codex").note());
        send(e, "@codex continuă");
        assertNull(model("codex"), "sesiunea e deja pe modelul tău");
    }

    // ---- when the reading fails, and Stop ----

    @Test
    void whenTheMessageCannotBeReadTheUsersModelStays() throws Exception {
        ChatEngine e = adaptive("auto-unread");
        e.command("/check true");
        send(e, "@codex continuă");                       // MOCK_LOT missing: the call fails
        assertNull(model("codex"));
        knob("MOCK_LOT", "nu știu");
        send(e, "@codex continuă");
        assertNull(model("codex"));
        knob("MOCK_LOT", "{\"kind\":\"ALTCEVA\",\"risk\":\"LOW\"}");
        Heard h = send(e, "@codex continuă");
        assertNull(model("codex"));
        assertTrue(h.reply("codex").ok());
    }

    @Test
    void stopWhileTheMessageIsReadStartsNoTurn() throws Exception {
        ChatEngine e = adaptive("auto-stop");
        lot("STANDARD", "LOW", "x");
        knob("MOCK_DELAY_ROUTER", "10");
        Heard h = new Heard();
        Thread t = sendLater(e, "@codex continuă", h);
        waitFor(() -> !h.sent.isEmpty(), 5, "mesajul nu apare înainte de citire");
        waitFor(() -> Agents.LIVE.size() > 0, 5, "citirea nu a pornit");
        e.stop();
        join(t);
        assertFalse(h.reply("codex").ok());
        assertTrue(h.reply("codex").text().contains("oprit de utilizator"), h.reply("codex").text());
        assertTrue(calls("codex").isEmpty());
    }

    // ---- /task, the modes, the preview ----

    @Test
    void aRiskDeclaredWithTaskCountsAtOnce() throws Exception {
        ChatEngine e = adaptive("auto-task");
        e.command("/check true");
        lot("STANDARD", "MEDIUM", "butonul");
        e.command("/task TASK-99901 risc=high implementeaza butonul");
        send(e, "@codex începe");
        assertNull(model("codex"));
        e.command("/task TASK-99901");
        send(e, "@codex începe");
        assertEquals(TERRA, model("codex"));
    }

    @Test
    void theRouterNoteStaysWithTheAnswerForEveryScreen() throws Exception {
        ChatEngine e = adaptive("audit-note");
        int reply = send(e, "@claude Ce face README?").reply("claude").seq();
        assertEquals("router: haiku low", e.entry(reply).note());          // read back, as web and desktop do
        send(e, "@claude da");
        assertEquals("router: sesiune nouă, pe modelul tău", e.after(reply).get(e.after(reply).size() - 1).note());
    }

    @Test
    void leavingTheRoutersModelStartsANewClaudeSessionAndResumesCodex() throws Exception {
        ChatEngine e = adaptive("audit-leave");
        send(e, "@both Ce face README?");
        send(e, "@both da");                       // Claude would resume on haiku: a new session instead
        assertFalse(argv("claude").contains("--resume"), argv("claude").toString());
        assertNull(model("claude"));
        assertTrue(argv("codex").contains("resume"));       // Codex takes the configured model again
        lot("STANDARD", "LOW", "x");
        e.command("/check true");
        send(e, "@claude continuă");                        // the user's own session is kept from now on
        assertTrue(argv("claude").contains("--resume"));
        assertNull(model("claude"));
    }

    @Test
    void switchingTheRouterOffOrToShadowLeavesItsClaudeSession() throws Exception {
        for (String mode : List.of("off", "shadow")) {
            ChatEngine e = adaptive("audit-" + mode);
            send(e, "@claude Ce face README?");
            e.command("/router " + mode);
            send(e, "@claude Unde e folosit?");
            assertFalse(argv("claude").contains("--resume"), mode + " " + argv("claude"));
            assertNull(model("claude"));
            send(e, "@claude Și altceva?");
            assertTrue(argv("claude").contains("--resume"), mode);
        }
    }

    @Test
    void shadowAsksNothingAndChangesNoCall() throws Exception {
        ChatEngine e = open(project("adaptive-mid"));
        e.command("/router shadow");
        e.command("/check true");
        lot("STANDARD", "LOW", "x");
        send(e, "@both continuă");
        assertNull(model("claude"));
        assertNull(model("codex"));
        assertTrue(calls("router").isEmpty());
        e.command("/router adaptive");
        send(e, "@claude continuă");
        assertNull(model("claude"), "sesiunea Claude a pornit pe modelul tău");
    }

    @Test
    void thePreviewSaysWhatWouldRunAndChangesNothing() throws Exception {
        ChatEngine e = open(project("adaptive-preview"));
        String read = e.command("/router preview @claude Ce face README?").text();
        assertTrue(read.contains("claude: haiku low") && !read.contains("codex:"), read);
        lot("STANDARD", "MEDIUM", "repară total");
        String work = e.command("/router preview Repară funcția total").text();
        assertTrue(work.contains("codex: modelul tău (repară total; tip standard, risc medium)") && work.contains("/check"), work);
        e.command("/check true");
        work = e.command("/router preview Repară funcția total").text();
        assertTrue(work.contains("claude: sonnet medium") && work.contains("codex: gpt-6.1-terra medium"), work);
        assertEquals("off", e.routerMode());
        assertTrue(calls("claude").isEmpty() && calls("codex").isEmpty() && e.shadowRoutes().isEmpty());
    }
}
