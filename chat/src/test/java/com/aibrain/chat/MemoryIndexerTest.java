package com.aibrain.chat;

import com.aibrain.memory.ChatBridge;
import com.aibrain.memory.ChatBridge.Topic;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MemoryIndexerTest extends ChatEngineTestBase {

    @BeforeEach
    void quiet() throws Exception {
        noKnobs();
    }

    /** A Claude Code transcript under HOME, as the CLI writes it: {@code users} questions, each with its answer. */
    private static String session(String mark, int users, int chars) throws Exception {
        String id = UUID.randomUUID().toString();
        write(id, mark, users, chars);
        return id;
    }

    private static void write(String id, String mark, int users, int chars) throws Exception {
        Path dir = Path.of(env("HOME"), ".claude", "projects", "-tmp-indexer");
        Files.createDirectories(dir);
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < users; i++) {
            String ts = "2031-01-01T00:%02d:%02dZ".formatted(i / 60, i % 60);
            String q = (mark + " întrebarea " + i + " ").repeat(Math.max(1, chars / 25));
            b.append(M.writeValueAsString(M.createObjectNode().put("type", "user").put("timestamp", ts)
                .set("message", M.createObjectNode().put("role", "user").put("content", q)))).append('\n');
            b.append(M.writeValueAsString(M.createObjectNode().put("type", "assistant").put("timestamp", ts)
                .set("message", M.createObjectNode().put("role", "assistant").set("content", M.createArrayNode()
                    .add(M.createObjectNode().put("type", "text").put("text", "Răspunsul " + i + " pentru " + mark)))))).append('\n');
        }
        Files.writeString(dir.resolve(id + ".jsonl"), b);
    }

    private List<JsonNode> asked(String mark) throws Exception {
        List<JsonNode> out = new ArrayList<>();
        for (JsonNode c : calls("topics")) if (c.path("stdin").asText().contains(mark)) out.add(c);
        return out;
    }

    private static List<String> titles(String id) throws Exception {
        return ChatBridge.topics(id).stream().map(Topic::topic).toList();
    }

    @Test
    void newSessionsAreSplitAndAChangedOneIsRedoneOnlyFromWhereItChanged() throws Exception {
        String id = session("marcaj-unu", 6, 40);
        assertTrue(MemoryIndexer.run(true));
        // Messages go user, answer, user, ...: the user's are the even seqs.
        assertEquals(List.of("T0", "T2", "T4", "T6", "T8", "T10"), titles(id));
        assertEquals(1, asked("marcaj-unu").size());
        String first = asked("marcaj-unu").get(0).path("stdin").asText();
        assertTrue(first.contains("[0] ") && first.contains("→ Răspunsul 0 pentru marcaj-unu"), first);
        assertFalse(ChatBridge.pending(500).stream().anyMatch(p -> p.session().equals(id)));
        JsonNode state = MemoryIndexer.state();
        assertTrue(state.has("finished") && !state.has("error"), state.toString());

        write(id, "marcaj-unu", 8, 40);   // two more questions
        assertTrue(MemoryIndexer.run(true));
        assertEquals(List.of("T0", "T2", "T4", "T6", "T8", "T10", "T12", "T14"), titles(id));
        // The topics before the change stay; the last one may go on, so it is asked again with what is new.
        String again = asked("marcaj-unu").get(1).path("stdin").asText();
        assertTrue(again.contains("[10] ") && again.contains("[14] ") && !again.contains("[8] "), again);
    }

    @Test
    void aLongSessionGoesToTheModelInWindows() throws Exception {
        String id = session("marcaj-lung", 120, 600);
        assertTrue(MemoryIndexer.run(true));
        List<JsonNode> calls = asked("marcaj-lung");
        assertTrue(calls.size() >= 3, "ferestre: " + calls.size());
        for (JsonNode c : calls) assertTrue(c.path("stdin").asText().length() < MemoryIndexer.WINDOW + 4_000);
        List<Integer> starts = ChatBridge.topics(id).stream().map(Topic::start).toList();
        List<Integer> want = new ArrayList<>();
        for (int i = 0; i < 120; i++) want.add(2 * i);
        assertEquals(want, starts, "fiecare întrebare o dată, în ordine");
    }

    @Test
    void aModelOutOfReachLeavesTheSessionsWaitingAndTheCardSaysSo() throws Exception {
        String id = session("marcaj-eroare", 3, 40);
        knob("MOCK_TOPICS", "fail");
        assertTrue(MemoryIndexer.run(true));
        assertTrue(ChatBridge.pending(500).stream().anyMatch(p -> p.session().equals(id)));
        MemoryIndexer.Card card = MemoryIndexer.card();
        assertFalse(card.state().on());
        assertEquals("Ultima indexare a avut o problemă", card.state().title());
        noKnobs();
        assertTrue(MemoryIndexer.run(true));
        assertEquals(List.of("T0", "T2", "T4"), titles(id));
        // Other tests leave chat threads to index: the card may say some wait, but no longer the error.
        assertFalse(MemoryIndexer.state().has("error"), MemoryIndexer.state().toString());
        assertFalse(MemoryIndexer.card().state().title().contains("problemă"));
    }

    @Test
    void toolResultsAreNotTheUsersWords() {
        var msgs = List.of(new ChatBridge.Message(0, "user", "fă exportul"), new ChatBridge.Message(1, "assistant", "Citesc."),
            new ChatBridge.Message(2, "user", "[tool-result] 201 Java, picate 0"), new ChatBridge.Message(3, "assistant", "Gata, exportul merge."),
            new ChatBridge.Message(3, "assistant", "[tool:Bash] Rulează testele"),
            new ChatBridge.Message(4, "user", "mulțumesc"));
        MemoryIndexer.Window w = MemoryIndexer.window(msgs, 0);
        assertFalse(w.text().contains("tool-result") || w.text().contains("tool:Bash"), w.text());
        assertTrue(w.text().contains("[0] ") && w.text().contains("→ Gata, exportul merge.") && w.text().contains("[4] "), w.text());
        assertEquals(0, w.first());
    }

    @Test
    void theModelsAnswerIsReadInOrder() throws Exception {
        var got = MemoryIndexer.topics("Iată:\n```json\n[{\"topic\":\"A\",\"summary\":\"a\",\"start_seq\":3},"
            + "{\"topic\":\"B\",\"summary\":\"b\",\"start_seq\":0},{\"topic\":\"\",\"summary\":\"c\",\"start_seq\":9},"
            + "{\"topic\":\"C\",\"summary\":\"c\",\"start_seq\":8}]\n```", 0);
        // The first starts where the window does; one going back and one without a title are left out.
        assertEquals(List.of(new Topic("A", "a", 0), new Topic("C", "c", 8)), got);
        assertThrows(IllegalStateException.class, () -> MemoryIndexer.topics("nu știu", 0));
        assertThrows(IllegalStateException.class, () -> MemoryIndexer.topics("[]", 0));
    }

    @Test
    void oneRunAtATime() throws Exception {
        session("marcaj-doi", 2, 40);
        knob("MOCK_DELAY_TOPICS", "1");
        Thread t = new Thread(() -> {
            try {
                MemoryIndexer.run(false);
            } catch (Exception ignore) {
                // the test looks at the result
            }
        });
        t.start();
        long end = System.currentTimeMillis() + 5_000;
        while (!MemoryIndexer.running() && System.currentTimeMillis() < end) Thread.sleep(20);
        assertTrue(MemoryIndexer.running());
        assertFalse(MemoryIndexer.run(true), "a doua rulare așteaptă să se termine prima");
        assertEquals("Indexarea rulează deja.", MemoryIndexer.start());
        t.join();
        assertFalse(MemoryIndexer.running());
    }
}
