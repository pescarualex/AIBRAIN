package com.aibrain.chat;

import com.aibrain.memory.ChatBridge;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a turn ran on is read only from what that turn wrote: an earlier turn proves nothing. For both agents. */
class EvidenceTest extends ChatEngineTestBase {

    private ChatEngine adaptive(String name) throws Exception {
        ChatEngine e = open(project(name));
        e.command("/router adaptive");
        e.command("/check true");
        return e;
    }

    private static String chosen(String agent) { return agent.equals("claude") ? "sonnet" : "terra"; }

    private static Map<String, Object> turn(ChatEngine e) throws Exception {
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            return s.rows("SELECT * FROM chat_turn_metrics WHERE thread_id=? ORDER BY id DESC LIMIT 1", e.threadId()).get(0);
        }
    }

    // ---- BUG-1429, through the engine ----

    @ParameterizedTest
    @ValueSource(strings = {"claude", "codex"})
    void aResumeThatFailsProvesNothing(String agent) throws Exception {
        ChatEngine e = adaptive("failed-" + agent);
        send(e, "@" + agent + " repară exportul cu " + chosen(agent) + " high");
        assertEquals("MATCH", turn(e).get("verified"));
        knob("MOCK_FAIL_" + agent.toUpperCase(), "1");
        send(e, "@" + agent + " continuă");
        Map<String, Object> t = turn(e);
        assertEquals("ERROR", t.get("ending"));
        assertEquals("UNVERIFIED", t.get("verified"));
        assertNull(t.get("model"), "modelul turei de dinainte nu e al acesteia");
        assertNull(t.get("effort"));
        String status = e.command("/router status").text();
        assertTrue(status.contains("observat necunoscut") && status.contains("UNVERIFIED"), status);
        noKnobs();
        send(e, "@" + agent + " continuă");
        assertEquals("MATCH", turn(e).get("verified"), "următoarea are dovada ei");
    }

    @ParameterizedTest
    @ValueSource(strings = {"claude", "codex"})
    void anAnswerWithoutItsRecordIsUnverified(String agent) throws Exception {
        ChatEngine e = adaptive("silent-" + agent);
        send(e, "@" + agent + " repară exportul cu " + chosen(agent) + " high");
        knob("MOCK_SILENT_" + agent.toUpperCase(), "1");
        assertTrue(send(e, "@" + agent + " continuă").reply(agent).ok());
        assertEquals("UNVERIFIED", turn(e).get("verified"));
        assertEquals("FINAL_ANSWER", turn(e).get("ending"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"claude", "codex"})
    void aStoppedResumeProvesNothingEither(String agent) throws Exception {
        ChatEngine e = adaptive("stopped-" + agent);
        send(e, "@" + agent + " repară exportul cu " + chosen(agent) + " high");
        knob("MOCK_DELAY_" + agent.toUpperCase(), "4");
        Heard h = new Heard();
        Thread t = sendLater(e, "@" + agent + " continuă", h);
        waitWorking(e, agent);
        e.stop();
        join(t);
        assertEquals("UNVERIFIED", turn(e).get("verified"));
        assertEquals("CANCELLED", turn(e).get("ending"));
        assertNull(turn(e).get("model"));
    }

    // ---- BUG-1430: a session that changes its model ----

    private static List<Map<String, Object>> turns(ChatEngine e) throws Exception {
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            return s.rows("SELECT * FROM chat_turn_metrics WHERE thread_id=? ORDER BY id", e.threadId());
        }
    }

    @Test
    void afterAChangeOfModelStatusAndCostAreOfTheModelThatRan() throws Exception {
        ChatEngine e = adaptive("switch");
        knob("MOCK_TOTALS", "1");
        send(e, "@claude continuă cu Sonnet low");
        send(e, "@claude continuă");
        String status = e.command("/router status").text();
        assertTrue(status.contains("cerut sonnet low") && status.contains("pornit pe sonnet low, observat claude-sonnet-5-5 low (MATCH)"), status);
        send(e, "@claude revino la modelul meu");
        status = e.command("/router status").text();
        assertTrue(status.contains("cerut configurația ta") && status.contains("pornit pe opus medium, observat claude-opus-5-5 medium"), status);
        assertFalse(status.contains("claude-sonnet"), status);
        String usage;
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            usage = UsageText.line("claude", s.usage(e.threadId(), "claude"));
        }
        assertTrue(usage.contains("Claude · claude-opus-5-5 · ") && usage.contains("/ 1M"), usage);

        List<Map<String, Object>> all = turns(e);
        assertEquals(List.of("claude-sonnet-5-5", "claude-sonnet-5-5", "claude-opus-5-5"), all.stream().map(t -> t.get("model")).toList());
        assertEquals(List.of("low", "low", "medium"), all.stream().map(t -> t.get("effort")).toList());
        // Each turn's tokens at the price of the model that spent them, the helper's at the helper's.
        for (int i = 0; i < 3; i++) {
            Map<String, Object> t = all.get(i);
            assertEquals(13, ((Number) t.get("input_uncached")).intValue(), "doar tura, nu sesiunea");
            assertEquals(45, ((Number) t.get("output")).intValue());
            double read = ((Number) t.get("cache_read")).doubleValue(), p = i == 2 ? 2 : 1;
            assertEquals((3 * 2 * p + read * 0.10 * p + 40 * 10 * p + 10 * 0.1 + 5 * 0.5) / 1e6, RouterCard.cost(t)[0], 1e-12, "tura " + i);
        }
    }

    @Test
    void withoutARecordTheModelIsNotGuessedFromTheTotals() throws Exception {
        ChatEngine e = adaptive("noguess");
        knob("MOCK_TOTALS", "1");
        send(e, "@claude continuă cu Sonnet low");
        knob("MOCK_SILENT_CLAUDE", "1");
        send(e, "@claude continuă cu Opus medium");
        Map<String, Object> t = turn(e);
        assertNull(t.get("model"));
        assertEquals("UNVERIFIED", t.get("verified"));
        assertTrue(e.command("/router status").text().contains("observat necunoscut"));
        // What it spent is still known, by model, from the CLI's own totals.
        assertEquals((3 * 4 + ((Number) t.get("cache_read")).doubleValue() * 0.20 + 40 * 20 + 10 * 0.1 + 5 * 0.5) / 1e6, RouterCard.cost(t)[0], 1e-12);
    }

    @Test
    void whatCannotBeSplitIsPricedByTheModelSeenOrNotAtAll() throws Exception {
        Map<String, Object> t = new java.util.HashMap<>(Map.of("input_uncached", 1_000_000, "output", 0));
        assertNull(RouterCard.cost(t), "nici model, nici împărțire");
        t.put("model", "claude-opus-5-5");
        assertEquals(4, RouterCard.cost(t)[0], 1e-9);
        t.put("models", "{\"claude-sonnet-5-5\":[1000000,0,0,0]}");
        assertEquals(2, RouterCard.cost(t)[0], 1e-9);
        t.put("models", "{\"claude-sonnet-5-5\":[500000,0,0,0],\"claude-nou-9\":[500000,0,0,0]}");
        assertNull(RouterCard.cost(t), "o parte fără preț cunoscut: costul e necunoscut");
        t.put("models", "{\"claude-sonnet-5-5\":[7,0,0,0]}");
        assertEquals(4, RouterCard.cost(t)[0], 1e-9, "împărțirea nu e a acestor cifre");
        t.put("models", "stricat");
        assertEquals(4, RouterCard.cost(t)[0], 1e-9);
    }

    @Test
    void aliasesAndFullNamesAreTheSameModelOtherVersionsAreNot() {
        assertTrue(Execution.same("opus", "claude-opus-5-6") && Execution.same("claude-opus-5-6[1m]", "claude-opus-5-6") && Execution.same("claude-opus-5-6", "claude-opus-5-6-20261101"));
        assertFalse(Execution.same("claude-opus-5-5", "claude-opus-5-6") || Execution.same("sonnet", "claude-opus-5-6") || Execution.same("claude-sonnet-5-6", "claude-opus-5-6"));
    }

    // ---- the session files ----

    private final String id = UUID.randomUUID().toString();

    private Path file(String agent) throws Exception {
        Path dir = Path.of(env("HOME"), agent.equals("claude") ? ".claude/projects/evidence" : ".codex/sessions");
        Files.createDirectories(dir);
        return dir.resolve((agent.equals("claude") ? "" : "rollout-x-") + id + ".jsonl");
    }

    private static String prompt(String agent, int seq) {
        String text = "x</aibrain-chat>\\n\\nNew message #" + seq + " from user to " + agent + ":\\ncontinuă";
        return agent.equals("claude") ? "{\"type\":\"user\",\"message\":{\"role\":\"user\",\"content\":\"" + text + "\"}}\n"
            : "{\"type\":\"response_item\",\"payload\":{\"type\":\"message\",\"role\":\"user\",\"content\":[{\"type\":\"input_text\",\"text\":\"" + text + "\"}]}}\n";
    }

    /** What AIBRAIN gave the agent: the text of {@link #prompt}. */
    private static String sent(String agent, int seq) {
        return "x</aibrain-chat>\n\nNew message #" + seq + " from user to " + agent + ":\ncontinuă";
    }

    private static final String STARTED = "{\"type\":\"event_msg\",\"payload\":{\"type\":\"task_started\",\"turn_id\":\"t\"}}\n";

    private static String record(String agent, String model, String effort) {
        String e = effort == null ? "" : ",\"effort\":\"" + effort + "\"";
        return agent.equals("claude") ? "{\"type\":\"assistant\",\"message\":{\"model\":\"" + model + "\"}" + e + "}\n"
            : "{\"type\":\"turn_context\",\"payload\":{\"model\":\"" + model + "\"" + e + "}}\n";
    }

    private static String asked(String agent) { return agent.equals("claude") ? "claude-sonnet-5-5" : "gpt-6.1-terra"; }

    private static String another(String agent) { return agent.equals("claude") ? "claude-opus-5-5" : "gpt-6.2-sol"; }

    /** The verdict on turn #7 of a session that held {@code before} when it started and {@code after} more at its end. */
    private String verdict(String agent, String before, String after) throws Exception {
        return verdict(agent, before, after, sent(agent, 7));
    }

    private String verdict(String agent, String before, String after, String sent) throws Exception {
        Path f = file(agent);
        Files.writeString(f, before);
        long from = Execution.size(agent, id);
        Files.writeString(f, after, StandardOpenOption.APPEND);
        return Execution.check(new Router.Step(agent.equals("claude") ? "sonnet" : asked(agent), "high", false, false), true, null, null,
            Execution.ran(agent, id, from, sent)).verdict();
    }

    @ParameterizedTest
    @ValueSource(strings = {"claude", "codex"})
    void onlyWhatTheTurnItselfWroteCounts(String agent) throws Exception {
        String good = record(agent, asked(agent), "high"), old = prompt(agent, 5) + good, own = prompt(agent, 7);
        assertEquals("MATCH", verdict(agent, old, own + good));
        assertEquals("MATCH", verdict(agent, "", own + good), "sesiune nouă");
        assertEquals("UNVERIFIED", verdict(agent, old, ""), "nimic nou");
        assertEquals("UNVERIFIED", verdict(agent, old, own), "doar mesajul");
        assertEquals("UNVERIFIED", verdict(agent, old, own + good.substring(0, 27)), "o linie tăiată");
        assertEquals("UNVERIFIED", verdict(agent, old, own + record(agent, asked(agent), null)), "efortul turei de dinainte nu se împrumută");
        assertEquals("UNVERIFIED", verdict(agent, prompt(agent, 5), good), "scrisă târziu, de tura dinainte");
        assertEquals("MISMATCH", verdict(agent, old, own + record(agent, another(agent), "high")));
        assertEquals("MISMATCH", verdict(agent, old, own + record(agent, asked(agent), "low")));
        assertEquals("MATCH", verdict(agent, prompt(agent, 5) + record(agent, another(agent), "low"), own + good), "alt model înainte nu strică dovada de acum");
        assertEquals("MISMATCH", verdict(agent, old, own + record(agent, another(agent), "high") + good), "o parte a rulat pe altul");
        assertEquals("UNVERIFIED", verdict(agent, old, own + record(agent, asked(agent), null) + good), "o parte nu își spune efortul");
    }

    // ---- BUG-1429: the turn ends where the next one begins ----

    /** A whole turn as the CLI writes it: Codex names its task, Claude its prompt. */
    private static String whole(String agent, int seq, String ran) {
        return agent.equals("claude") ? prompt(agent, seq).replace("{\"type\":\"user\"", "{\"type\":\"user\",\"promptId\":\"p" + seq + "\"") + ran
            : started(seq) + ran.replace("{\"model\"", "{\"turn_id\":\"t" + seq + "\",\"model\"") + prompt(agent, seq) + ended(seq);
    }

    private static String started(int seq) { return STARTED.replace("\"t\"", "\"t" + seq + "\""); }

    private static String ended(int seq) { return started(seq).replace("task_started", "task_complete"); }

    @ParameterizedTest
    @ValueSource(strings = {"claude", "codex"})
    void whatTheNextTurnWroteIsNotThisOnes(String agent) throws Exception {
        String good = record(agent, asked(agent), "high"), other = record(agent, another(agent), "low"), own = prompt(agent, 7), before = whole(agent, 6, other);
        // Its own record is missing, the next turn has one.
        assertEquals("UNVERIFIED", verdict(agent, "", own));
        assertEquals("UNVERIFIED", verdict(agent, "", own + whole(agent, 8, good)));
        assertEquals("UNVERIFIED", verdict(agent, before, whole(agent, 7, "") + whole(agent, 8, good)));
        assertEquals("UNVERIFIED", verdict(agent, before, whole(agent, 7, "") + whole(agent, 8, "") + whole(agent, 9, good)), "nici a celei de după");
        assertEquals("UNVERIFIED", verdict(agent, before, whole(agent, 7, "") + whole(agent, 8, other)), "nici ca nepotrivire");
        if (agent.equals("claude")) assertEquals("UNVERIFIED", verdict(agent, "", own + prompt(agent, 8) + good), "fără promptId");
        // Each on its own model: every turn keeps its own.
        assertEquals("MATCH", verdict(agent, before, whole(agent, 7, good) + whole(agent, 8, other)));
        assertEquals("MISMATCH", verdict(agent, before, whole(agent, 7, other) + whole(agent, 8, good)));
        assertEquals("MISMATCH", verdict(agent, before, whole(agent, 7, record(agent, asked(agent), "low")) + whole(agent, 8, good)), "alt effort");
        assertEquals("UNVERIFIED", verdict(agent, before, whole(agent, 7, record(agent, asked(agent), null)) + whole(agent, 8, good)), "efortul celei de după nu se împrumută");
        // Late: what an earlier turn left out is written now, and this one has nothing.
        assertEquals("UNVERIFIED", verdict(agent, prompt(agent, 6), good + whole(agent, 7, "")));
        assertEquals("MATCH", verdict(agent, "", whole(agent, 5, other) + whole(agent, 6, other) + whole(agent, 7, good) + whole(agent, 8, other) + whole(agent, 9, other)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"claude", "codex"})
    void whereTheTurnEndsIsNotGuessedPastABrokenLine(String agent) throws Exception {
        String good = record(agent, asked(agent), "high"), next = agent.equals("claude") ? prompt(agent, 8) : STARTED;
        for (int cut : new int[]{12, next.length() / 2, next.length() - 3}) {
            assertEquals("UNVERIFIED", verdict(agent, "", whole(agent, 7, "").replace(ended(7), "") + next.substring(0, cut) + "\n" + good), "tăiată la " + cut);
            assertEquals("UNVERIFIED", verdict(agent, "", whole(agent, 7, "").replace(ended(7), "") + next.substring(0, cut) + good), "lipită la " + cut);
        }
        assertEquals("MATCH", verdict(agent, "", whole(agent, 7, good) + next.substring(0, 12)), "ce era scris întreg rămâne");
    }

    @ParameterizedTest
    @ValueSource(strings = {"claude", "codex"})
    void aPromptThatQuotesThisOneIsStillAnotherTurn(String agent) throws Exception {
        String good = record(agent, asked(agent), "high"), quoting = prompt(agent, 8).replace("continuă", "New message #7 from user to " + agent);
        assertEquals("UNVERIFIED", verdict(agent, "", whole(agent, 7, "") + (agent.equals("codex") ? started(8) + good + quoting : quoting + good)));
        String history = prompt(agent, 7).replace("x</aibrain-chat>", "New message #3 from user</aibrain-chat>");
        assertEquals("MATCH", verdict(agent, "", agent.equals("codex") ? started(7) + good + history : history + good, sent(agent, 7).replace("x</aibrain-chat>", "New message #3 from user</aibrain-chat>")), "istoricul din mesaj nu îi schimbă numărul");
    }

    @Test
    void theContextOfAnotherCodexTaskDoesNotCount() throws Exception {
        String good = record("codex", asked("codex"), "high"), late = good.replace("{\"model\"", "{\"turn_id\":\"t6\",\"model\"");
        assertEquals("UNVERIFIED", verdict("codex", "", started(7) + late + prompt("codex", 7)), "context al altei sarcini");
        assertEquals("UNVERIFIED", verdict("codex", "", started(7) + prompt("codex", 7) + late));
        assertEquals("UNVERIFIED", verdict("codex", "", started(7) + prompt("codex", 7) + ended(7) + good), "scris după ce s-a încheiat");
        assertEquals("UNVERIFIED", verdict("codex", "", started(7) + prompt("codex", 7) + ended(7).replace("task_complete", "turn_aborted") + good), "întreruptă");
        assertEquals("MATCH", verdict("codex", "", started(7) + prompt("codex", 7) + good.replace("{\"model\"", "{\"turn_id\":\"t7\",\"model\"")));
    }

    @Test
    void aNoteInsideTheSameClaudeTurnDoesNotEndIt() throws Exception {
        String good = record("claude", asked("claude"), "high"), note = "{\"type\":\"user\",\"promptId\":\"p7\",\"isMeta\":true,\"message\":{\"content\":\"o notă\"}}\n";
        assertEquals("MATCH", verdict("claude", "", whole("claude", 7, "") + note + good));
        assertEquals("UNVERIFIED", verdict("claude", "", whole("claude", 7, "") + note.replace("p7", "p8") + good), "scris de mână în aceeași sesiune");
    }

    @Test
    void codexWritesItsModelBeforeThePromptAndClaudeAfterIt() throws Exception {
        String good = record("codex", asked("codex"), "high"), other = record("codex", another("codex"), "low");
        assertEquals("MATCH", verdict("codex", "", STARTED + good + prompt("codex", 7)));
        assertEquals("MATCH", verdict("codex", STARTED + prompt("codex", 5), other + STARTED + good + prompt("codex", 7)), "ce a scris târziu tura dinainte nu e al acesteia");
        String claude = record("claude", asked("claude"), "high");
        assertEquals("UNVERIFIED", verdict("claude", prompt("claude", 5), claude + prompt("claude", 7)));
        // A tool's result, a subagent and an answer written by the CLI itself are not the turn's model.
        String tool = "{\"type\":\"user\",\"message\":{\"content\":[{\"type\":\"tool_result\"}]}}\n";
        assertEquals("MATCH", verdict("claude", "", prompt("claude", 7) + claude + tool + claude));
        assertEquals("MATCH", verdict("claude", "", prompt("claude", 7) + "{\"type\":\"assistant\",\"isSidechain\":true,\"message\":{\"model\":\"claude-haiku-5-5\"}}\n" + claude
            + "{\"type\":\"assistant\",\"message\":{\"model\":\"<synthetic>\"}}\n"));
    }

    @Test
    void aFileThatIsNotThereOrGotShorterProvesNothing() throws Exception {
        for (String agent : List.of("claude", "codex")) {
            assertTrue(Execution.ran(agent, UUID.randomUUID().toString(), 0, sent(agent, 7)).isEmpty());
            assertTrue(Execution.ran(agent, null, 0, sent(agent, 7)).isEmpty());
            Files.writeString(file(agent), prompt(agent, 7) + record(agent, asked(agent), "high"));
            assertFalse(Execution.ran(agent, id, 0, sent(agent, 7)).isEmpty());
            assertTrue(Execution.ran(agent, id, 100_000, sent(agent, 7)).isEmpty(), "altă scriere a fișierului");
            assertTrue(Execution.ran(agent, id, 0, sent(agent, 77)).isEmpty(), "mesajul altei ture");
            assertEquals(0, Execution.size(agent, null));
        }
    }

    @Test
    void theModelOfTheLastContextDoesNotKeepAnEarlierEffort() throws Exception {
        Files.writeString(file("codex"), record("codex", asked("codex"), "high") + record("codex", asked("codex"), null));
        assertNull(Agents.codexTokens(id).effort());
    }

    // ---- the session's file by itself: whose record is whose (found by mutation) ----

    private static java.nio.file.Path file(String agent, String session, String... lines) throws Exception {
        java.nio.file.Path home = java.nio.file.Path.of(System.getenv("HOME")), dir = home.resolve(agent.equals("claude") ? ".claude/projects/proba" : ".codex/sessions/2026/12/22");
        java.nio.file.Files.createDirectories(dir);
        return java.nio.file.Files.writeString(dir.resolve((agent.equals("claude") ? "" : "rollout-") + session + ".jsonl"), String.join("\n", lines) + "\n");
    }

    private static String ran(String agent, String session, long from) {
        StringBuilder b = new StringBuilder();
        for (Execution.Seen s : Execution.ran(agent, session, from, "New message #7 from user" + (agent.equals("claude") ? " to claude" : ""))) b.append(s.model()).append(' ').append(s.effort()).append(';');
        return b.toString();
    }

    private static String asked(int seq) {
        return "{\"type\":\"user\",\"message\":{\"role\":\"user\",\"content\":[{\"type\":\"text\",\"text\":\"New message #" + seq + " from user to claude\"}]}}";
    }

    private static String answer(String model, String effort) {
        return "{\"type\":\"assistant\",\"effort\":\"" + effort + "\",\"message\":{\"model\":\"" + model + "\"}}";
    }

    @Test
    void ofClaudesRecordsOnlyThoseAfterItsOwnPromptCount() throws Exception {
        String result = "{\"type\":\"user\",\"message\":{\"content\":[{\"type\":\"tool_result\",\"text\":\"New message #7 from \"}]}}";
        String side = "{\"type\":\"assistant\",\"isSidechain\":true,\"effort\":\"low\",\"message\":{\"model\":\"claude-haiku-5-5\"}}";
        file("claude", "s-own", asked(6), answer("claude-sonnet-5-6", "low"), asked(7), answer("claude-opus-5-6", "high"), side, answer("<synthetic>", "x"), result,
            answer("claude-opus-5-6", "high"), answer("claude-sonnet-5-6", "high"), answer("claude-opus-5-6", "high"), "{\"type\":\"assistant\",\"mess");
        assertEquals("claude-opus-5-6 high;claude-sonnet-5-6 high;claude-opus-5-6 high;", ran("claude", "s-own", 0));
        file("claude", "s-late", answer("claude-sonnet-5-6", "low"), result, answer("claude-sonnet-5-6", "low"));
        assertEquals("", ran("claude", "s-late", 0), "rezultatul unei unelte nu e mesajul turei");
        file("claude", "s-other", asked(7), answer("claude-opus-5-6", "high"), "{\"type\":\"user\",\"message\":{\"content\":\"o notă\"}}", answer("claude-opus-5-6", "low"));
        assertEquals("claude-opus-5-6 high;", ran("claude", "s-other", 0), "un alt mesaj, fără identitate: ce urmează nu se știe al cui e");
        assertEquals("", ran("claude", "s-other", 1_000_000), "un fișier mai scurt decât era nu dovedește nimic");
        assertEquals("", ran("claude", "../s-other", 0));
        assertEquals("", ran("claude", "nu-e", 0));
        assertEquals("", ran("claude", null, 0));
    }

    @Test
    void ofCodexsRecordsOnlyItsOwnTasksCount() throws Exception {
        String start = "{\"type\":\"event_msg\",\"payload\":{\"type\":\"task_started\"}}", prompt = "{\"type\":\"response_item\",\"payload\":{\"role\":\"user\",\"content\":[{\"type\":\"input_text\",\"text\":\"New message #%d from user\"}]}}";
        String on = "{\"type\":\"turn_context\",\"payload\":{\"model\":\"%s\",\"effort\":\"%s\"}}";
        file("codex", "c-own", start, on.formatted("gpt-6.1-terra", "low"), prompt.formatted(6), start, on.formatted("gpt-6.2-sol", "high"), prompt.formatted(7), on.formatted("gpt-6.2-sol", "high"), on.formatted("gpt-6.2-sol", "medium"));
        assertEquals("gpt-6.2-sol high;gpt-6.2-sol medium;", ran("codex", "c-own", 0));
        file("codex", "c-late", start, on.formatted("gpt-6.1-terra", "low"), prompt.formatted(6));
        assertEquals("", ran("codex", "c-late", 0));
    }
}
