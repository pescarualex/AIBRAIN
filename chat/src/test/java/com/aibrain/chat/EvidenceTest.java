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
        Path f = file(agent);
        Files.writeString(f, before);
        long from = Execution.size(agent, id);
        Files.writeString(f, after, StandardOpenOption.APPEND);
        return Execution.check(new Router.Step(agent.equals("claude") ? "sonnet" : asked(agent), "high", false, false), true, null, null,
            Execution.ran(agent, id, from, 7)).verdict();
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
            assertTrue(Execution.ran(agent, UUID.randomUUID().toString(), 0, 7).isEmpty());
            assertTrue(Execution.ran(agent, null, 0, 7).isEmpty());
            Files.writeString(file(agent), prompt(agent, 7) + record(agent, asked(agent), "high"));
            assertFalse(Execution.ran(agent, id, 0, 7).isEmpty());
            assertTrue(Execution.ran(agent, id, 100_000, 7).isEmpty(), "altă scriere a fișierului");
            assertTrue(Execution.ran(agent, id, 0, 77).isEmpty(), "mesajul altei ture");
            assertEquals(0, Execution.size(agent, null));
        }
    }

    @Test
    void theModelOfTheLastContextDoesNotKeepAnEarlierEffort() throws Exception {
        Files.writeString(file("codex"), record("codex", asked("codex"), "high") + record("codex", asked("codex"), null));
        assertNull(Agents.codexTokens(id).effort());
    }
}
