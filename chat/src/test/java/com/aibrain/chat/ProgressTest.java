package com.aibrain.chat;

import com.aibrain.memory.ChatBridge;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** BUG-1434. Progress is something found, tested or changed, never another way to say the same. For both agents. */
class ProgressTest extends ChatEngineTestBase {

    private ChatEngine adaptive(String name) throws Exception {
        ChatEngine e = open(project(name));
        e.command("/router adaptive");
        e.command("/check true");
        knob("MOCK_LOT", "{\"kind\":\"STANDARD\",\"risk\":\"MEDIUM\",\"unfinished\":true,\"why\":\"x\"}");
        return e;
    }

    private static String left(String text, String remaining) {
        return text + "\\nAIBRAIN-STATUS: {\"status\":\"PARTIAL\",\"remaining\":\"" + remaining + "\",\"needs\":\"\"}";
    }

    /** The turns after which the work had not moved, one digit per turn, with the router's own going on switched off. */
    private String stalls(ChatEngine e, String agent, int turns, String how) throws Exception {
        e.command("/router continuari=off");
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < turns; i++) {
            send(e, "@" + agent + (i == 0 ? " repară exportul" + how : " continuă"));
            b.append(work(e, agent).stalled);
        }
        return b.toString();
    }

    private static Assignment work(ChatEngine e, String agent) throws Exception {
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            return Assignment.current(s, e.threadId(), agent);
        }
    }

    private static void knobs(String agent, String knob, String... turns) throws Exception {
        knob("MOCK_" + knob + "_" + agent.toUpperCase(), String.join("||", turns));
    }

    private static final String[] REWORDED = {left("Looking.", "Write the tests for A and the tests for B"), left("Reviewing.", "Write the tests for B and the tests for A"), left("Verific.", "Scriu testele pentru A și testele pentru B"), left("Investigating.", "Write the first tests and the second tests")};

    @ParameterizedTest
    @ValueSource(strings = {"claude", "codex"})
    void anotherWordingOrderOrLanguageClimbsAsTheSameWork(String agent) throws Exception {
        ChatEngine e = adaptive("reworded-" + agent);
        knobs(agent, "SAY", REWORDED);
        send(e, "@" + agent + " repară exportul");
        assertEquals(1, work(e, agent).escalations);
        assertEquals(4, calls(agent).size(), "limita rămâne");
    }

    @ParameterizedTest
    @ValueSource(strings = {"claude", "codex"})
    void onTheModelTheUserChoseItStopsAndRecommends(String agent) throws Exception {
        ChatEngine e = adaptive("chosen-" + agent);
        knobs(agent, "SAY", REWORDED);
        send(e, "@" + agent + " repară exportul cu " + (agent.equals("claude") ? "sonnet" : "terra") + " high");
        assertEquals(3, calls(agent).size());
        assertEquals(0, work(e, agent).escalations);
        assertTrue(last(e).text().contains("Recomand"), last(e).text());
    }

    @ParameterizedTest
    @ValueSource(strings = {"claude", "codex"})
    void readingSomethingNewIsProgressWithoutTouchingAFile(String agent) throws Exception {
        ChatEngine e = adaptive("findings-" + agent);
        knobs(agent, "SAY", left("Cauza nu e în parser.", "cauza"), left("Cache-ul întoarce chei vechi.", "cauza"), left("Încă un indiciu.", "cauza"), left("Mă uit din nou.", "cauza"));
        knobs(agent, "LOOK", "sed -n 1,40p Parser.java => class Parser", "sed -n 1,40p Cache.java => class Cache", "sed -n 41,90p Cache.java => evict()", "sed -n 41,90p Cache.java | head -50 => evict()");
        assertEquals("0001", stalls(e, agent, 4, ""));
    }

    @ParameterizedTest
    @ValueSource(strings = {"claude", "codex"})
    void aTestThatFailsTheSameWayIsNotANewResult(String agent) throws Exception {
        ChatEngine e = adaptive("failing-" + agent);
        knobs(agent, "SAY", left("Testul pică.", "repară"), left("Testul tot pică.", "corectează"), left("Același eșec.", "de reparat"), left("Alt eșec acum.", "repară"), left("Trece.", "documentația"));
        knobs(agent, "LOOK", "mvn test => Failures: 2, Time: 1.23 s", "mvn test => Failures: 2, Time: 4.5 s", "mvn  test 2>&1 | tail -20 => Failures: 2, Time: 0.9 s", "mvn test => Failures: 1, Time: 1 s", "mvn test => Failures: 0, Time: 1 s");
        assertEquals("01200", stalls(e, agent, 5, ""));
    }

    @ParameterizedTest
    @ValueSource(strings = {"claude", "codex"})
    void aChangedFileCountsOnceAndItsFormattingDoesNot(String agent) throws Exception {
        ChatEngine e = adaptive("files-" + agent);
        knobs(agent, "SAY", left("Lucrez.", "exportul"));
        knobs(agent, "WRITE", "a.txt => int x = 1;\\nint y = 2;\\n", "a.txt => int x = 1;\\n    int y  =  2;\\n", "ATest.txt => assert x == 2;\\n", "a.txt => int x = 2;\\n    int y  =  2;\\n", "a.txt => int x = 1;\\n    int y  =  2;\\n",
            "a.txt => int x = 2;\\n    int y  =  2;\\n");
        assertEquals("010001", stalls(e, agent, 6, ""), "scris, doar formatat, test nou, schimbat, dat înapoi, din nou la fel");
    }

    // ---- the rules by themselves ----

    private static int stalled(Assignment a, String answer, String remaining, Integer files, Assignment.Evidence evidence) {
        a.ended(new TurnOutcome(TurnOutcome.Ending.FINAL_ANSWER, TurnOutcome.State.PARTIAL, remaining, null, TurnOutcome.Checks.NONE, false, false), answer, files, 1L, evidence);
        return a.stalled;
    }

    @Test
    void aCheckThatNowPassesIsProgressWhenSomethingRan() {
        for (boolean ran : new boolean[]{true, false}) {
            Assignment a = new Assignment();
            Assignment.Evidence same = new Assignment.Evidence(Set.of(ran ? "run:mvn test" : "read:a"), null);
            stalled(a, "1", "x", 0, same);
            assertEquals(1, stalled(a, "2", "y", 0, same));
            a.ended(new TurnOutcome(TurnOutcome.Ending.FINAL_ANSWER, TurnOutcome.State.PARTIAL, "z", null, TurnOutcome.Checks.PASS, false, false), "3", 0, 1L, same);
            assertEquals(ran ? 0 : 2, a.stalled);
            a.ended(new TurnOutcome(TurnOutcome.Ending.FINAL_ANSWER, TurnOutcome.State.PARTIAL, "w", null, TurnOutcome.Checks.PASS, false, false), "4", 0, 1L, same);
            assertEquals(ran ? 1 : 3, a.stalled, "o singură dată");
        }
    }

    @Test
    void theSameConclusionAfterMoreReadingIsNotAFinding() {
        Assignment a = new Assignment();
        assertEquals(0, stalled(a, "Cauza e necunoscută.", "x", 0, new Assignment.Evidence(Set.of("read:a"), null)));
        assertEquals(1, stalled(a, "Cauza e  necunoscută.", "x", 0, new Assignment.Evidence(Set.of("read:b"), null)));
        assertEquals(0, stalled(a, "E în b.", "x", 0, new Assignment.Evidence(Set.of("read:c"), null)));
        assertEquals(0, stalled(a, "E în b.", "x", 1, new Assignment.Evidence(Set.of("read:c"), "f1")), "un fișier schimbat e progres oricum ar fi spus");
        assertEquals(0, stalled(a, "E în b.", "x", 1, new Assignment.Evidence(Set.of("read:c"), null)), "un diff prea mare de citit tot e o schimbare");
        assertEquals(1, stalled(a, "Altfel spus.", "x", 1, new Assignment.Evidence(Set.of("read:c"), "")), "doar formatare");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "Test A and B|Test B and A|1", "testele, exportul|Exportul și testele.|1", "unit tests for the export|testele unitare pentru export|1", "scrie exportul și testele|testele|0", "exportul|documentația|0", "exportul, testele, documentația|testele, documentația|0",
    })
    void withoutStepsFromTheCliOnlyLessOrSomethingElseLeftCounts(String was, String now, int expected) {
        Assignment a = new Assignment();
        stalled(a, "1", was, null, null);
        assertEquals(expected, stalled(a, "2", now, null, null), was + " → " + now);
    }

    @Test
    void whatWasSeenIsRememberedAcrossARestartAndBounded() throws Exception {
        Assignment a = new Assignment();
        for (int i = 0; i < 1000; i++) stalled(a, "t" + i, "x", 0, new Assignment.Evidence(Set.of("read:" + i), null));
        assertTrue(a.found.size() <= Assignment.FOUND, "" + a.found.size());
        assertEquals(1, stalled(a, "altul", "x", 0, new Assignment.Evidence(Set.of("read:999"), null)));
    }

    @Test
    void aCallToAToolCountsForAPassingCheckToo() {
        Assignment a = new Assignment();
        Assignment.Evidence call = new Assignment.Evidence(Set.of("tool:ci · status"), null);
        stalled(a, "1", "x", 0, call);
        a.ended(new TurnOutcome(TurnOutcome.Ending.FINAL_ANSWER, TurnOutcome.State.PARTIAL, "x", null, TurnOutcome.Checks.PASS, false, false), "2", 0, 1L, call);
        assertEquals(0, a.stalled);
    }

    @Test
    void aDiffIsKnownByWhatItChanges() {
        String head = "diff --git a/a b/a\n--- a/a\n+++ b/a\n@@ -1 +1 @@\n";
        assertEquals("", Assignment.change((head + "-int x=1;\n+int  x = 1;\n").getBytes(StandardCharsets.UTF_8)));
        assertEquals("", Assignment.change((head + "-a\n-b\n+a b\n").getBytes(StandardCharsets.UTF_8)));
        String one = Assignment.change((head + "-x\n+y\n").getBytes(StandardCharsets.UTF_8));
        assertFalse(one.isEmpty());
        assertEquals(one, Assignment.change((head.replace("--- a/a", "index 1111111..2222222 100644\n--- a/a") + "-x\n+y\n").getBytes(StandardCharsets.UTF_8)));
        assertEquals(one, Assignment.change((head.replace("@@ -1 +1 @@", "@@ -9 +9 @@") + "-x\n+ y\n").getBytes(StandardCharsets.UTF_8)));
        assertNotEquals(one, Assignment.change((head + "-y\n+x\n").getBytes(StandardCharsets.UTF_8)));
        assertNotEquals(one, Assignment.change((head.replace("b/a", "b/c") + "-x\n+y\n").getBytes(StandardCharsets.UTF_8)));
        assertFalse(Assignment.change("diff --git a/x b/x\ndeleted file mode 100644\nindex e69de29..0000000\n".getBytes(StandardCharsets.UTF_8)).isEmpty(), "un fișier gol șters");
        assertEquals(null, Assignment.change(null));
        byte[] big = new byte[5_000_001];
        assertFalse(Assignment.change(big).isEmpty());
    }
}
