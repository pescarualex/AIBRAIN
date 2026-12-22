package com.aibrain.chat;

import com.aibrain.memory.ChatBridge;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The same scenarios for Claude Code and Codex, through the engine, with the mock CLIs: what each call really gets. */
class ParityTest extends ChatEngineTestBase {

    enum P {
        CLAUDE("claude", "opus", "Opus", "opus", "sonnet", "fable"), CODEX("codex", "gpt-6.2-sol", "Sol", "sol", "gpt-6.1-terra", "gpt-6.2-astra");

        final String agent, own, name, word, cheap, dear;

        P(String agent, String own, String name, String word, String cheap, String dear) {
            this.agent = agent;
            this.own = own;
            this.name = name;
            this.word = word;
            this.cheap = cheap;
            this.dear = dear;
        }

        P other() { return this == CLAUDE ? CODEX : CLAUDE; }
    }

    private final long renewAt = RouterShadow.renewAt;

    @AfterEach
    void back() throws Exception {
        RouterShadow.renewAt = renewAt;
        Files.deleteIfExists(Path.of(env("HOME"), ".claude.json"));
        Files.deleteIfExists(Path.of(env("HOME"), ".codex", "config.toml"));
        Files.deleteIfExists(Path.of(env("HOME"), ".claude", "settings.json"));
    }

    private static List<String> argv(JsonNode call) {
        List<String> out = new ArrayList<>();
        for (JsonNode a : call.path("argv")) out.add(a.asText());
        return out;
    }

    private JsonNode last(P p) throws Exception {
        var c = calls(p.agent);
        return c.get(c.size() - 1);
    }

    /** "model effort" as the last call was told; "" when it was told nothing. */
    private String ran(P p) throws Exception {
        return ran(p, last(p));
    }

    private static String ran(P p, JsonNode call) {
        List<String> a = argv(call);
        if (p == P.CLAUDE) return a.contains("--model") ? a.get(a.indexOf("--model") + 1) + " " + a.get(a.indexOf("--effort") + 1) : "";
        return a.contains("-m") ? a.get(a.indexOf("-m") + 1) + " " + a.get(a.indexOf("-m") + 3).split("\"")[1] : "";
    }

    private static boolean resumes(JsonNode call) {
        return argv(call).contains("--resume") || argv(call).contains("resume");
    }

    private static void lot(String kind, String risk, String relation) throws Exception {
        knob("MOCK_LOT", "{\"kind\":\"" + kind + "\",\"risk\":\"" + risk + "\",\"unfinished\":false,\"why\":\"lucru\""
            + (relation == null ? "" : ",\"relation\":\"" + relation + "\"") + "}");
    }

    private ChatEngine adaptive(String name) throws Exception {
        ChatEngine e = open(project(name));
        e.command("/router adaptive");
        e.command("/check true");
        return e;
    }

    private static Assignment work(ChatEngine e, P p) throws Exception {
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            return Assignment.current(s, e.threadId(), p.agent);
        }
    }

    private static List<Map<String, Object>> metrics(ChatEngine e, P p) throws Exception {
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            return s.rows("SELECT * FROM chat_turn_metrics WHERE thread_id=? AND agent=? ORDER BY id", e.threadId(), p.agent);
        }
    }

    // ---- scenarios 1-3, 8-11 ----

    @ParameterizedTest
    @EnumSource(P.class)
    void theModelAskedForHoldsForTheWholeWork(P p) throws Exception {
        ChatEngine e = adaptive("whole-" + p.agent);
        lot("STANDARD", "MEDIUM", null);
        Heard h = send(e, "@" + p.agent + " Folosește modelul " + p.name + " cu reasoning High pentru întreaga remediere BUG-10 și BUG-11.");
        assertEquals(p.own + " high", ran(p));
        assertTrue(calls("router").isEmpty(), "alegerea nu depinde de clasificare");
        assertTrue(h.reply(p.agent).note().contains("cerut de tine pentru lucrare"), h.reply(p.agent).note());
        for (String m : new String[]{"ok, continua", "super, continuă", "vezi și testele", "fă commit"}) {
            send(e, "@" + p.agent + " " + m);
            assertEquals(p.own + " high", ran(p), m);
            assertTrue(resumes(last(p)), "aceeași sesiune");
        }
        // A question neither ends nor replaces it.
        send(e, "@" + p.agent + " Ce mai e de făcut?");
        send(e, "@" + p.agent + " continuă");
        assertEquals(p.own + " high", ran(p));
        for (var r : metrics(e, p)) assertEquals("MATCH", r.get("verified"), r.toString());
    }

    @ParameterizedTest
    @EnumSource(P.class)
    void itSurvivesARestart(P p) throws Exception {
        Path dir = project("restart-" + p.agent);
        try (ChatEngine e = ChatEngine.open(dir, "")) {
            e.command("/router adaptive");
            send(e, "@" + p.agent + " continuă cu " + p.word + " high");
        }
        ChatEngine e = open(dir);
        send(e, "@" + p.agent + " ok, continua");
        assertEquals(p.own + " high", ran(p));
    }

    @ParameterizedTest
    @EnumSource(P.class)
    void onlyTheEffortChanges(P p) throws Exception {
        ChatEngine e = adaptive("effort-" + p.agent);
        lot("ARCHITECTURE", "MEDIUM", null);
        send(e, "@" + p.agent + " construiește subsistemul");
        assertEquals("", ran(p), "pe modelul tău, fără opțiuni");
        send(e, "@" + p.agent + " folosește reasoning high");
        assertEquals(p.own + " high", ran(p));
        assertTrue(resumes(last(p)), "sesiunea reluată primește și ea efortul");
        assertEquals("high", metrics(e, p).get(1).get("effort"));
        send(e, "@" + p.agent + " reduce reasoning la medium");
        assertEquals(p.own + " medium", ran(p));
        send(e, "@" + p.agent + " mărește reasoning effort");
        assertEquals(p.own + " high", ran(p));
    }

    @ParameterizedTest
    @EnumSource(P.class)
    void whatIsReadAsHighRiskIsNotHighEffort(P p) throws Exception {
        ChatEngine e = adaptive("risk-" + p.agent);
        lot("CRITICAL", "HIGH", null);
        send(e, "@" + p.agent + " schimbă autentificarea");
        assertEquals("", ran(p), "modelul și efortul tău, nu unul mai mare");
    }

    @ParameterizedTest
    @EnumSource(P.class)
    void backToAutomaticAndToTheConfiguration(P p) throws Exception {
        ChatEngine e = adaptive("auto-" + p.agent);
        lot("STANDARD", "MEDIUM", null);
        send(e, "@" + p.agent + " repară exportul");
        assertEquals(p.cheap + " medium", ran(p), "rutarea obișnuită");
        send(e, "@" + p.agent + " continuă cu " + p.word + " high");
        assertEquals(p.own + " high", ran(p));
        send(e, "@" + p.agent + " revino la selecția automată a modelului");
        assertEquals(p.cheap + " medium", ran(p));
        Heard h = send(e, "@" + p.agent + " revino la modelul meu");
        assertEquals(p.own + " medium", ran(p), "numit, ca sesiunea să plece de pe cel ieftin");
        assertTrue(resumes(last(p)), "lucrarea rămâne în sesiunea ei");
        assertTrue(h.reply(p.agent).note().contains("modelul tău, cerut de tine"), h.reply(p.agent).note());
        send(e, "@" + p.agent + " continuă");
        assertEquals("", ran(p), "acum e deja pe el");
    }

    @ParameterizedTest
    @EnumSource(P.class)
    void anUnrelatedSmallFixAfterCriticalWorkMayBeCheap(P p) throws Exception {
        ChatEngine e = adaptive("unrelated-" + p.agent);
        lot("CRITICAL", "HIGH", null);
        knob("MOCK_SAY_" + p.agent.toUpperCase(), "Gata.\\nAIBRAIN-STATUS: {\"status\":\"COMPLETED\",\"checks\":\"pass\"}||ok");
        send(e, "@" + p.agent + " schimbă autentificarea, continuă cu " + p.word + " high");
        assertEquals(Assignment.COMPLETED, work(e, p).status);
        lot("SMALL_CHANGE", "LOW", "NEW");
        send(e, "@" + p.agent + " corectează o greșeală de tipar din ghidul de instalare");
        assertEquals(p.cheap + " medium", ran(p), "nici riscul, nici modelul cerut nu trec la altă lucrare");
        assertNull(work(e, p).preference());
        assertEquals(Router.Risk.LOW, work(e, p).risk);
    }

    @ParameterizedTest
    @EnumSource(P.class)
    void forTheSessionItPassesToTheNextWorkUntilNew(P p) throws Exception {
        ChatEngine e = adaptive("session-" + p.agent);
        send(e, "@" + p.agent + " folosește " + p.word + " high pentru toată sesiunea");
        lot("STANDARD", "MEDIUM", "NEW");
        send(e, "@" + p.agent + " repară exportul din raport");
        assertEquals(p.own + " high", ran(p));
        e.newSessions();
        send(e, "@" + p.agent + " repară exportul din raport");
        assertEquals(p.cheap + " medium", ran(p));
    }

    @ParameterizedTest
    @EnumSource(P.class)
    void forOneTurnItIsGoneAtTheNext(P p) throws Exception {
        ChatEngine e = adaptive("turn-" + p.agent);
        lot("ARCHITECTURE", "MEDIUM", null);
        send(e, "@" + p.agent + " construiește subsistemul");
        send(e, "@" + p.agent + " folosește " + p.word + " high doar pentru mesajul ăsta");
        assertEquals(p.own + " high", ran(p));
        send(e, "@" + p.agent + " continuă");
        assertEquals(p.own + " medium", ran(p), "înapoi la configurația ta");
    }

    @ParameterizedTest
    @EnumSource(P.class)
    void theComparisonNeverTouchesWorkUnderWayOrAModelAskedFor(P p) throws Exception {
        ChatEngine e = adaptive("control-" + p.agent);
        lot("STANDARD", "MEDIUM", "NEW");
        for (int i = 0; i < 3; i++) send(e, "@" + p.agent + " repară lotul " + i);
        assertEquals(p.cheap + " medium", ran(p));
        for (int i = 0; i < 2; i++) {                             // the comparison is due
            send(e, "@" + p.agent + " continuă");
            assertEquals(p.cheap + " medium", ran(p), "o lucrare începută nu schimbă modelul pentru comparație");
        }
        send(e, "@" + p.agent + " repară lotul nou cu " + p.dear.replaceAll(".*-", "") + " high");
        assertEquals(p.dear + " high", ran(p));
    }

    @ParameterizedTest
    @EnumSource(P.class)
    void complexWorkIsNotJudgedAgainByAShortMessage(P p) throws Exception {
        ChatEngine e = adaptive("short-" + p.agent);
        lot("COMPLEX_DEBUG", "MEDIUM", null);
        send(e, "@" + p.agent + " vezi de ce pică sincronizarea");
        int asked = calls("router").size();
        lot("EXPLORE", "LOW", "NEW");                              // what the small model has answered to a bare "continuă"
        send(e, "@" + p.agent + " ok, continua");
        assertEquals("", ran(p));
        assertEquals(asked, calls("router").size(), "se știe deja ce este: niciun apel în plus");
        assertEquals(Router.Kind.COMPLEX_DEBUG, work(e, p).kind);
    }

    @ParameterizedTest
    @EnumSource(P.class)
    void manyItemsStayOnTheUsersModel(P p) throws Exception {
        ChatEngine e = adaptive("large-" + p.agent);
        lot("STANDARD", "MEDIUM", null);
        send(e, "@" + p.agent + " remediază BUG-10–BUG-14");
        assertEquals("", ran(p));
        send(e, "@" + p.agent + " continuă");
        assertEquals("", ran(p));
    }

    // ---- what cannot be had ----

    @ParameterizedTest
    @EnumSource(P.class)
    void whatTheProviderDoesNotHaveDoesNotStart(P p) throws Exception {
        ChatEngine e = adaptive("refuse-" + p.agent);
        for (String m : new String[]{"continuă cu " + p.other().word + " high", p == P.CLAUDE ? "folosește opus ultra" : "folosește GPT-9 Sol"}) {
            Heard h = send(e, "@" + p.agent + " " + m);
            assertFalse(h.reply(p.agent).ok(), m);
            assertTrue(h.reply(p.agent).text().contains("Mesajul nu a pornit"), h.reply(p.agent).text());
        }
        assertTrue(calls(p.agent).isEmpty() && calls(p.other().agent).isEmpty());
    }

    @ParameterizedTest
    @CsvSource({"haiku,claude", "sonnet,claude", "opus,claude", "fable,claude", "luna,codex", "terra,codex", "sol,codex", "astra,codex"})
    void everyModelOfTheProviderCanBeAskedFor(String word, String agent) throws Exception {
        P p = agent.equals("claude") ? P.CLAUDE : P.CODEX;
        ChatEngine e = adaptive("each-" + word);
        for (String effort : new String[]{"low", "high", "max"}) {
            send(e, "@" + agent + " continuă cu modelul " + word + " " + effort);
            assertTrue(ran(p).endsWith(word + " " + effort), ran(p));
        }
        var last = metrics(e, p);
        assertEquals("MATCH", last.get(last.size() - 1).get("verified"));
        assertTrue(calls(p.other().agent).isEmpty());
    }

    // ---- every path ----

    @ParameterizedTest
    @EnumSource(P.class)
    void withTheRouterOffWhatTheUserAsksForStillHolds(P p) throws Exception {
        for (String mode : List.of("off", "shadow")) {
            ChatEngine e = open(project("mode-" + mode + "-" + p.agent));
            e.command("/router " + mode);
            send(e, "@" + p.agent + " începe");
            send(e, "@" + p.agent + " continuă cu " + p.word + " high");
            assertEquals(p.own + " high", ran(p), mode);
            send(e, "@" + p.agent + " continuă");
            assertEquals(p.own + " high", ran(p), mode);
            send(e, "@" + p.agent + " revino la modelul meu");
            assertEquals(p.own + " medium", ran(p), mode);
            send(e, "@" + p.agent + " continuă");
            assertEquals("", ran(p), mode);
        }
        assertTrue(calls("router").isEmpty());
    }

    @ParameterizedTest
    @EnumSource(P.class)
    void afterAFailedTurnTheSessionIsStillTakenBack(P p) throws Exception {
        ChatEngine e = adaptive("failed-" + p.agent);
        lot("STANDARD", "MEDIUM", null);
        send(e, "@" + p.agent + " repară exportul");
        assertEquals(p.cheap + " medium", ran(p));
        knob("MOCK_FAIL_" + p.agent.toUpperCase(), "1");
        send(e, "@" + p.agent + " continuă");
        noKnobs();
        e.command("/router off");
        send(e, "@" + p.agent + " continuă");
        assertEquals(p.own + " medium", ran(p));
    }

    @ParameterizedTest
    @EnumSource(P.class)
    void whenTheRouterBreaksTheChoiceStillHolds(P p) throws Exception {
        ChatEngine e = adaptive("broken-" + p.agent);
        lot("STANDARD", "MEDIUM", null);
        send(e, "@" + p.agent + " repară exportul");
        String was = "UPDATE chat_route_sessions SET json='stricat' WHERE thread_id=?";
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            s.run(was, e.threadId());
        }
        Heard h = send(e, "@" + p.agent + " continuă");
        assertEquals(p.own + " medium", ran(p), "sesiunea era pe modelul ieftin");
        assertTrue(h.reply(p.agent).note().contains("nu a putut decide"), h.reply(p.agent).note());
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            s.run("DELETE FROM chat_route_sessions WHERE thread_id=?", e.threadId());
        }
        send(e, "@" + p.agent + " continuă cu " + p.word + " high");
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            s.run(was, e.threadId());
        }
        send(e, "@" + p.agent + " continuă");
        assertEquals(p.own + " high", ran(p));
    }

    @ParameterizedTest
    @EnumSource(P.class)
    void theConfiguredEffortIsReadAndGivenBack(P p) throws Exception {
        Path home = Path.of(env("HOME")), file = p == P.CLAUDE ? home.resolve(".claude/settings.json") : home.resolve(".codex/config.toml");
        Files.createDirectories(file.getParent());
        Files.writeString(file, p == P.CLAUDE ? "{\"model\":\"opus\",\"effortLevel\":\"high\"}" : "model = \"gpt-6.2-sol\"\nmodel_reasoning_effort = \"high\"\n");
        ChatEngine e = adaptive("configured-" + p.agent);
        send(e, "@" + p.agent + " continuă cu " + p.word + " low");
        assertEquals(p.own + " low", ran(p));
        send(e, "@" + p.agent + " revino la modelul meu");
        assertEquals(p.own + " high", ran(p), "același model, alt efort: tot trebuie numit");
    }

    @ParameterizedTest
    @EnumSource(P.class)
    void aModelThatRanInPlaceOfTheOneAskedForIsShown(P p) throws Exception {
        ChatEngine e = adaptive("mismatch-" + p.agent);
        knob("MOCK_RAN_" + p.agent.toUpperCase(), p == P.CLAUDE ? "claude-haiku-5-5 low" : "gpt-6.1-terra low");
        Heard h = send(e, "@" + p.agent + " continuă cu " + p.word + " high");
        assertEquals("MISMATCH", metrics(e, p).get(0).get("verified"));
        assertTrue(h.reply(p.agent).note().contains("⚠ a rulat pe"), h.reply(p.agent).note());
        String status = e.command("/router status").text();
        assertTrue(status.contains("cerut " + p.own + " high") && status.contains("MISMATCH"), status);
    }

    // ---- scenario 7 ----

    @ParameterizedTest
    @EnumSource(P.class)
    void aRenewedSessionTakesTheWorkItsModelAndWhatIsLeft(P p) throws Exception {
        for (String how : List.of("model", "risc")) {
            ChatEngine e = adaptive("renew-" + how + "-" + p.agent);
            knob("MOCK_JOURNAL", "{\"close\":[],\"add\":[]}");
            knob("MOCK_SAY_" + p.agent.toUpperCase(), "Am reparat parserul.\\nAIBRAIN-STATUS: {\"status\":\"BLOCKED\",\"remaining\":\"exportul\",\"needs\":\"cheia de test\",\"checks\":\"pending\"}||ok");
            if (how.equals("risc")) e.command("/task TASK-99901 risc=high repară parserul");
            send(e, "@" + p.agent + " repară parserul și exportul" + (how.equals("model") ? " cu " + p.word + " high" : ""));
            try (ChatStore s = new ChatStore(ChatBridge.open())) {
                for (int i = 0; i < 100 && Journal.behind(s, e.threadId(), Integer.MAX_VALUE) > 0; i++) Thread.sleep(50);
            }
            RouterShadow.renewAt = 1000;                          // now it is far over the threshold
            send(e, "@" + p.agent + " continuă");
            assertFalse(resumes(last(p)), how + ": sesiune nouă, fără să depindă de citirea mesajului");
            assertEquals(how.equals("model") ? p.own + " high" : "", ran(p));
            String prompt = last(p).path("stdin").asText();
            assertTrue(prompt.contains("<assignment>") && prompt.contains("repară parserul și exportul") && prompt.contains("left, as the agent said: exportul")
                && prompt.contains("needs: cheia de test") && prompt.contains("Checks: PENDING (still required)"), prompt);
            RouterShadow.renewAt = renewAt;
        }
    }

    @ParameterizedTest
    @EnumSource(P.class)
    void aHugeSessionEndsAlsoWithoutItsJournalAndSaysSo(P p) throws Exception {
        ChatEngine e = adaptive("stale-" + p.agent);
        knob("MOCK_JOURNAL", "fail");
        lot("STANDARD", "MEDIUM", null);
        send(e, "@" + p.agent + " repară parserul");
        RouterShadow.renewAt = 1000;
        send(e, "@" + p.agent + " continuă");
        assertFalse(resumes(last(p)));
        assertTrue(last(p).path("stdin").asText().contains("The journal below is 1 answer(s) behind"), last(p).path("stdin").asText());
    }

    // ---- scenario 12: DevTrack and its machines in every mode ----

    @ParameterizedTest
    @EnumSource(P.class)
    void devtrackIsThereInEveryModeAndAClosedServerIsNamed(P p) throws Exception {
        Path home = Path.of(env("HOME"));
        Files.createDirectories(home.resolve(".codex"));
        Files.writeString(home.resolve(".claude.json"), "{\"mcpServers\":{\"devtrack\":{},\"virtual-lab\":{}}}");
        Files.writeString(home.resolve(".codex/config.toml"), "[mcp_servers.devtrack]\ncommand = \"x\"\n[mcp_servers.virtual-lab]\ncommand = \"x\"\n");
        for (String mode : List.of("off", "shadow", "adaptive", "ales")) {
            ChatEngine e = open(project("lab-" + mode + "-" + p.agent));
            e.command("/router " + (mode.equals("ales") ? "adaptive" : mode));
            e.command("/check true");
            lot("STANDARD", "MEDIUM", null);
            Heard h = send(e, "@" + p.agent + (mode.equals("ales") ? " repară exportul cu " + p.word + " high" : " repară exportul"));
            String argv = argv(last(p)).toString();
            assertFalse(argv.contains("devtrack"), mode + ": serverul devtrack nu e atins " + argv);
            boolean chosen = mode.equals("adaptive") || mode.equals("ales");
            assertEquals(chosen, argv.contains("virtual-lab"), mode);
            assertEquals(chosen, String.valueOf(h.reply(p.agent).note()).contains("fără virtual-lab"), mode + ": " + h.reply(p.agent).note());
        }
    }

    // ---- both at once ----

    @Test
    void bothKeepTheirOwnModelStateAndBudget() throws Exception {
        ChatEngine e = adaptive("both");
        lot("STANDARD", "MEDIUM", null);
        send(e, "@both repară exportul");
        assertEquals("sonnet medium", ran(P.CLAUDE));
        assertEquals("gpt-6.1-terra medium", ran(P.CODEX));
        // A choice for one, in a message to both: the other is neither moved nor refused.
        Heard h = send(e, "@both continuă cu opus high");
        assertEquals("opus high", ran(P.CLAUDE));
        assertEquals("gpt-6.1-terra medium", ran(P.CODEX));
        assertTrue(h.reply("codex").ok());
        assertNotEquals(work(e, P.CLAUDE).id, work(e, P.CODEX).id);
        assertNotNull(work(e, P.CLAUDE).preference());
        assertNull(work(e, P.CODEX).preference());
        // One is moved up by an unhappy word to it alone; the other stays where it was.
        send(e, "@codex nu merge butonul");
        assertEquals("gpt-6.2-sol medium", ran(P.CODEX));
        send(e, "@both continuă");
        assertEquals("opus high", ran(P.CLAUDE));
        // Each to its own provider.
        for (JsonNode c : calls("claude")) assertFalse(argv(c).toString().contains("gpt-"));
        for (JsonNode c : calls("codex")) assertFalse(argv(c).toString().matches(".*(opus|sonnet|haiku|fable).*"));
    }

    @Test
    void aReviewByOneDoesNotTouchTheWorkOfTheOther() throws Exception {
        ChatEngine e = adaptive("review");
        send(e, "@claude continuă cu fable high");
        long id = work(e, P.CLAUDE).id;
        lot("REVIEW", "MEDIUM", null);
        send(e, "@codex Fă review la răspunsul #2 al lui Claude");
        send(e, "@claude continuă");
        assertEquals("fable high", ran(P.CLAUDE));
        assertEquals(id, work(e, P.CLAUDE).id);
        assertNull(work(e, P.CODEX).preference());
    }

    // ---- found by changing the code: rules no other test watched ----

    @ParameterizedTest
    @EnumSource(P.class)
    void aRenewalInsideTheWorkIsNotAChanceToCompare(P p) throws Exception {
        ChatEngine e = adaptive("control-renew-" + p.agent);
        knob("MOCK_JOURNAL", "{\"close\":[],\"add\":[]}");
        lot("STANDARD", "MEDIUM", "NEW");
        for (int i = 0; i < 3; i++) send(e, "@" + p.agent + " repară lotul " + i);
        journaled(e);
        RouterShadow.renewAt = 1000;
        send(e, "@" + p.agent + " continuă");
        assertFalse(resumes(last(p)));
        assertEquals(p.cheap + " medium", ran(p), "aceeași lucrare, același model, și în sesiunea nouă");
    }

    @ParameterizedTest
    @EnumSource(P.class)
    void aCorrectionRenewsOnlyAVeryLargeSession(P p) throws Exception {
        ChatEngine e = adaptive("corrected-" + p.agent);
        knob("MOCK_JOURNAL", "{\"close\":[],\"add\":[]}");
        lot("STANDARD", "MEDIUM", null);
        send(e, "@" + p.agent + " repară exportul");
        journaled(e);
        long size;
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            size = s.usage(e.threadId(), p.agent).last().contextUsed();
        }
        RouterShadow.renewAt = size * 10 / 18;                     // 1.8 times the threshold: huge, but the correction stays with what it corrects
        send(e, "@" + p.agent + " nu merge butonul");
        assertTrue(p == P.CLAUDE || resumes(last(p)));             // Claude leaves the router's model in a new session anyway
        journaled(e);
        RouterShadow.renewAt = size / 3;
        send(e, "@" + p.agent + " tot nu merge");
        assertFalse(resumes(last(p)), "mult peste prag: se reînnoiește și o corecție");
    }

    private static void journaled(ChatEngine e) throws Exception {
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            for (int i = 0; i < 100 && Journal.behind(s, e.threadId(), Integer.MAX_VALUE) > 0; i++) Thread.sleep(50);
        }
    }

    @ParameterizedTest
    @EnumSource(P.class)
    void afterAStoppedTurnToo(P p) throws Exception {
        ChatEngine e = adaptive("stopped-" + p.agent);
        lot("STANDARD", "MEDIUM", null);
        send(e, "@" + p.agent + " repară exportul");
        knob("MOCK_DELAY_" + p.agent.toUpperCase(), "5");
        Heard h = new Heard();
        Thread t = sendLater(e, "@" + p.agent + " continuă", h);
        waitWorking(e, p.agent);
        Thread.sleep(500);
        e.stop();
        join(t);
        noKnobs();
        assertEquals("CANCELLED", metrics(e, p).get(1).get("ending"));
        e.command("/router off");
        send(e, "@" + p.agent + " gata, fă altceva");
        // The stopped work is closed: Claude starts a new session on the user's configuration, Codex goes on in its own, told the model.
        if (p == P.CLAUDE) assertFalse(resumes(last(p)));
        assertEquals(p == P.CLAUDE ? "" : p.own + " medium", ran(p), last(p).path("argv").toString());
    }

    @ParameterizedTest
    @EnumSource(P.class)
    void aLostSessionStartsAgainOnTheModelAskedFor(P p) throws Exception {
        ChatEngine e = adaptive("lost-" + p.agent);
        send(e, "@" + p.agent + " continuă cu " + p.word + " high");
        String id = e.status().stream().filter(s -> s.agent().equals(p.agent)).findFirst().orElseThrow().sessionId();
        Path state = Path.of(env("MOCK_STATE")), one = state.resolve(p.agent).resolve(id);
        Files.delete(Files.exists(one) ? one : state.resolve(id));
        Heard h = send(e, "@" + p.agent + " continuă");
        assertTrue(h.reply(p.agent).ok() && h.reply(p.agent).note().contains("sesiune nouă"), h.reply(p.agent).note());
        assertFalse(resumes(last(p)));
        assertEquals(p.own + " high", ran(p));
        assertEquals("MATCH", metrics(e, p).get(1).get("verified"));
    }
}
