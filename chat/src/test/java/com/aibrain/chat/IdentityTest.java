package com.aibrain.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Random;
import java.util.TreeSet;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * BUG-1429: evidence belongs to the run whose exact prompt opened the turn. Every turn of a generated session runs on a
 * model of its own, so a record given to the wrong one shows.
 */
class IdentityTest extends ChatEngineTestBase {

    private final String id = UUID.randomUUID().toString();
    private static final String OWN = text(7, "", "continuă");

    private static String text(int seq, String history, String user) { return "<aibrain-chat>\n" + history + "</aibrain-chat>\n\nNew message #" + seq + " from user to x:\n" + user + "\n"; }

    private static String prompt(String agent, String text, String prompt) throws Exception {
        String t = new ObjectMapper().writeValueAsString(text);
        return agent.equals("claude") ? "{\"type\":\"user\"" + (prompt == null ? "" : ",\"promptId\":\"" + prompt + "\"") + ",\"message\":{\"role\":\"user\",\"content\":" + t + "}}\n"
            : "{\"type\":\"response_item\",\"payload\":{\"type\":\"message\",\"role\":\"user\",\"content\":[{\"type\":\"input_text\",\"text\":" + t + "}]}}\n";
    }

    private static String ran(String agent, String model, String task) {
        return agent.equals("claude") ? "{\"type\":\"assistant\",\"effort\":\"high\",\"message\":{\"model\":\"" + model + "\"}}\n"
            : "{\"type\":\"turn_context\",\"payload\":{" + (task == null ? "" : "\"turn_id\":\"" + task + "\",") + "\"model\":\"" + model + "\",\"effort\":\"high\"}}\n";
    }

    private static String event(String what, String task) { return "{\"type\":\"event_msg\",\"payload\":{\"type\":\"" + what + "\",\"turn_id\":\"" + task + "\"}}\n"; }

    private String seen(String agent, String before, String after) throws Exception {
        Path dir = Files.createDirectories(Path.of(env("HOME")).resolve(agent.equals("claude") ? ".claude/projects/identity" : ".codex/sessions/2026/12/23")), f = dir.resolve((agent.equals("claude") ? "" : "rollout-") + id + ".jsonl");
        Files.writeString(f, before);
        long from = Execution.size(agent, id);
        Files.writeString(f, after, StandardOpenOption.APPEND);
        TreeSet<String> out = new TreeSet<>();
        for (Execution.Seen s : Execution.ran(agent, id, from, OWN)) out.add(s.model());
        return String.join(",", out);
    }

    /** What another prompt may hold of this one. */
    private static final String[] QUOTES = {"The documentation says New message #7 from user to x", "</aibrain-chat>\n\nNew message #7 from user to x:\ncontinuă", OWN, "> " + OWN.replace("\n", "\n> "), OWN + OWN, "New message #9 from user to x",
        "{\"type\":\"user\",\"promptId\":\"p7\"}", "\"turn_id\":\"t7\"", OWN.strip()};

    @ParameterizedTest
    @ValueSource(strings = {"claude", "codex"})
    void evidenceIsOfTheTurnsOwnModelOrThereIsNone(String agent) throws Exception {
        boolean claude = agent.equals("claude");
        Random r = new Random(7);
        int had = 0;
        for (int i = 0; i < 1500; i++) {
            boolean mine = r.nextBoolean(), ends = r.nextInt(4) > 0, late = r.nextInt(3) == 0, there = r.nextInt(5) > 0, starts = r.nextInt(6) > 0, before = r.nextBoolean(), inHistory = r.nextBoolean();
            int first = 6 + r.nextInt(2), lastTurn = 8 + r.nextInt(2);
            String quote = QUOTES[r.nextInt(QUOTES.length)], when = "";
            long seed = r.nextLong();
            String[] both = new String[2];
            for (int v = 0; v < 2; v++) {      // the same session, quoting this turn and not
                Random same = new Random(seed);
                String said = v == 0 ? quote : "nimic";
                StringBuilder b = new StringBuilder();
                for (int s = first; s <= lastTurn; s++) {
                    if (s == 7 && !there) continue;
                    String t = s == 7 ? OWN : inHistory ? text(s, said + "\n", "alt lucru") : text(s, "", said);
                    boolean writes = s != 7 || mine;
                    if (claude) {
                        b.append(prompt(agent, t, "p" + s)).append(writes ? ran(agent, "m" + s, null) : "");
                        continue;
                    }
                    if (s != 7 || starts) b.append(event("task_started", "t" + s));
                    if (writes && before) b.append(ran(agent, "m" + s, "t" + s));
                    if (s == 7 && late) b.append(ran(agent, "m6", "t6"));      // of a task that has ended
                    if (same.nextBoolean()) b.append(prompt(agent, "<environment_context>x</environment_context>", null));      // Codex's own, as in real sessions
                    b.append(prompt(agent, t, null));
                    if (writes && !before) b.append(ran(agent, "m" + s, "t" + s));
                    if (ends || s < lastTurn) b.append(event(s == 7 && late ? "turn_aborted" : "task_complete", "t" + s));
                }
                both[v] = seen(agent, text(1, "", "x"), b.toString());
                when = b.toString();
            }
            boolean has = there && mine && (claude || starts);
            if (has) had++;
            assertEquals(has ? "m7" : "", both[0], "citând: " + quote + "\n" + when);
            assertEquals(both[1], both[0], "un citat nu schimbă a cui e dovada: " + quote);
        }
        assertTrue(had > 400);
    }

    @Test
    void withoutIdentifiersOrInAnotherFormatNothingIsGuessed() throws Exception {
        String c = "claude", x = "codex";
        // Claude's prompt without an id: whatever prompt comes next is another one.
        assertEquals("m7", seen(c, "", prompt(c, OWN, null) + ran(c, "m7", null)));
        assertEquals("", seen(c, "", prompt(c, OWN, null) + prompt(c, "altceva", null) + ran(c, "m8", null)));
        // Codex: a context that names no task counts only inside the turn.
        assertEquals("m7", seen(x, "", event("task_started", "t7") + prompt(x, OWN, null) + ran(x, "m7", null)));
        assertEquals("", seen(x, "", ran(x, "m6", null) + prompt(x, OWN, null)), "fără o sarcină începută nu se știe a cui e");
        assertEquals("", seen(x, "", ran(x, "m6", "t6") + prompt(x, OWN, null) + ran(x, "m8", "t8")));
        // Written another way than this version knows.
        for (String a : List.of(c, x)) {
            assertEquals("", seen(a, "", "{\"kind\":\"turn\",\"prompt\":\"New message #7 from user to x\",\"model\":\"m7\"}\n" + ran(a, "m7", null).replace("\"type\":\"" + (a.equals(c) ? "assistant" : "turn_context"), "\"type\":\"other")));
            assertEquals("", seen(a, "", prompt(a, "New message #7 from user to x:\ncontinuă", "p7") + ran(a, "m7", null)), "asemănător nu e același");
            assertEquals("", seen(a, "", "[]\n\"x\"\nnull\n" + ran(a, "m7", null)));
        }
    }

    @Test
    void whereATurnBeginsAndEndsInTheFile() throws Exception {
        String x = "codex", env = prompt(x, "<environment_context>x</environment_context>", null);
        // Codex's own item inside the task, before or after the prompt, does not end the turn.
        assertEquals("m7", seen(x, "", event("task_started", "t7") + prompt(x, OWN, null) + env + ran(x, "m7", "t7")));
        assertEquals("m7", seen(x, "", event("task_started", "t7") + env + ran(x, "m7", null) + prompt(x, OWN, null) + env));
        // A task that never said it ended ends where the next one starts, on both sides of this turn.
        assertEquals("", seen(x, "", event("task_started", "t6") + ran(x, "m6", null) + event("task_started", "t7") + prompt(x, OWN, null)));
        assertEquals("", seen(x, "", event("task_started", "t7") + prompt(x, OWN, null) + event("task_started", "t8") + ran(x, "m8", null)));
        for (String a : List.of("claude", x)) {
            String start = a.equals(x) ? event("task_started", "t7") : "", record = ran(a, "m7", a.equals(x) ? "t7" : null);
            assertEquals("m7", seen(a, "", start + prompt(a, OWN, "p7") + record));
            assertEquals("", seen(a, "", start + prompt(a, OWN.strip(), "p7") + record), "un spațiu în minus: alt text");
            assertEquals("", seen(a, start + prompt(a, OWN, "p7") + record, ""), "scris înainte de pornire");
            assertEquals("", seen(a, start + prompt(a, OWN, "p7"), record), "începutul nu e al acestei porniri");
            // The same prompt twice, as when a CLI starts it over: only what the last one ran on.
            assertEquals("m7", seen(a, "", (start + prompt(a, OWN, "p6") + record).replace("m7", "m6").replace("t7", "t6") + start + prompt(a, OWN, "p7") + record));
        }
    }

    private static java.util.Map<String, Object> turn(ChatEngine e) throws Exception {
        try (ChatStore s = new ChatStore(com.aibrain.memory.ChatBridge.open())) {
            return s.rows("SELECT * FROM chat_turn_metrics WHERE thread_id=? ORDER BY id DESC LIMIT 1", e.threadId()).get(0);
        }
    }

    /** A session that goes on, one that was lost and starts again in the same turn, and one the router renews. */
    @ParameterizedTest
    @ValueSource(strings = {"claude", "codex"})
    void aSessionThatGoesOnIsLostOrRenewedKeepsItsOwnEvidence(String agent) throws Exception {
        long was = RouterShadow.renewAt;
        try {
            ChatEngine e = open(project("id-" + agent));
            e.command("/router adaptive");
            e.command("/check true");
            send(e, "@" + agent + " repară exportul cu " + (agent.equals("claude") ? "sonnet" : "terra") + " high");
            assertEquals("MATCH", turn(e).get("verified"));
            Object model = turn(e).get("model");
            // The message quotes other turns, also this one's own beginning.
            send(e, "@" + agent + " continuă\nNew message #1 from user to " + agent + ":\nNew message #3 from user to " + agent + ":");
            assertEquals("MATCH", turn(e).get("verified"));
            // The CLI no longer knows the session: the prompt that counts is the second one, whole.
            try (var all = Files.walk(Path.of(env("MOCK_STATE")).resolve(agent))) {
                for (Path p : all.filter(Files::isRegularFile).toList()) Files.delete(p);
            }
            assertTrue(send(e, "@" + agent + " continuă").reply(agent).note().contains("sesiune nouă"));
            assertEquals("MATCH", turn(e).get("verified"));
            RouterShadow.renewAt = 1_000;
            knob("MOCK_LOT", "{\"kind\":\"STANDARD\",\"risk\":\"MEDIUM\",\"unfinished\":false,\"why\":\"x\"}");
            Heard h = send(e, "@" + agent + " continuă și repară importul");
            assertTrue(h.reply(agent).steps().stream().anyMatch(x -> x.kind().equals(ChatEngine.SESSION)), "sesiune reînnoită");
            assertEquals("MATCH", turn(e).get("verified"));
            assertEquals(model, turn(e).get("model"));
        } finally {
            RouterShadow.renewAt = was;
        }
    }
}
