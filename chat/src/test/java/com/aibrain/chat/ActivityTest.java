package com.aibrain.chat;

import com.aibrain.chat.Recovery.Move;
import com.aibrain.chat.TurnOutcome.State;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * BUG-1433: every activity an answer names has a state of its own; the end of one is not the end of another. Sequences are
 * generated with a fixed seed and judged by a plain set, not by phrases.
 */
class ActivityTest extends ChatEngineTestBase {

    private static final String[][] NAMES = {
        {"The build", "The Linux build", "The Windows build", "CI", "The migration", "The integration tests", "The deploy", "Mutation testing", "The static analysis", "`mvn verify`", "`npm run lint`", "The CI job for docs"},
        {"Build-ul", "Build-ul de Linux", "Build-ul de Windows", "CI", "Migrarea", "Testele de integrare", "Deploy-ul", "Testarea mutațiilor", "Analiza statică", "`mvn verify`", "`npm run lint`", "Jobul de documentație"}};
    private static final String[][] RUNS = {{"%s is still running.", "%s is running.", "%s is in progress.", "%s has not finished yet.", "%s is currently running."}, {"%s încă rulează.", "%s rulează.", "%s este în curs.", "%s nu s-a terminat încă.", "%s rulează acum."}};
    private static final String[][] ENDS = {{"%s finished.", "%s passed.", "%s failed.", "%s completed successfully.", "%s is no longer running."}, {"%s s-a terminat.", "%s a trecut.", "%s a picat.", "%s s-a încheiat cu bine.", "%s nu mai rulează."}};
    private static final String[][] OTHER = {{"Documentation is completed.", "The report is finished.", "The parser refactoring is completed.", "The code review passed."}, {"Documentația e terminată.", "Raportul s-a încheiat.", "Refactorizarea parserului s-a terminat.", "Revizia codului a trecut."}};

    private static String done(String more) { return "\nAIBRAIN-STATUS: {\"status\":\"COMPLETED\",\"remaining\":\"\",\"needs\":\"\"" + more + "}"; }

    private static TurnOutcome said(String text) { return TurnOutcome.of(true, text, null, false, false); }

    private static boolean closes(String text) { return said(text + done(",\"running\":\"\"")).state() == State.COMPLETED; }

    /** One answer: up to three activities under way, some of them ended, in any order. */
    private record Story(int language, List<String> runs, List<String> ends, Set<Integer> live) {
        String text() { return String.join(" ", runs) + " " + String.join(" ", ends); }
    }

    private static Story story(Random r) {
        int l = r.nextInt(2);
        // "The build" beside "the Linux build" cannot be told apart by anybody: either the plain one or the two named.
        List<Integer> pool = new ArrayList<>(r.nextBoolean() ? List.of(0, 3, 4, 5, 6, 7, 8, 9, 10) : List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11));
        Collections.shuffle(pool, r);
        List<String> runs = new ArrayList<>(), ends = new ArrayList<>();
        Set<Integer> live = new LinkedHashSet<>();
        for (int x : pool.subList(0, 1 + r.nextInt(3))) {
            runs.add(String.format(RUNS[l][r.nextInt(5)], NAMES[l][x]));
            if (r.nextBoolean()) ends.add(String.format(ENDS[l][r.nextInt(5)], NAMES[l][x]));
            else live.add(x);
        }
        Collections.shuffle(ends, r);
        return new Story(l, runs, ends, live);
    }

    @Test
    void itIsOpenExactlyWhileSomethingNamedStillRuns() {
        Random r = new Random(20261223);
        for (int i = 0; i < 6000; i++) {
            Story s = story(r);
            assertEquals(s.live().isEmpty(), closes(s.text()), s.text());
        }
    }

    @Test
    void neitherAnUnrelatedEndNorTheOrderChangesIt() {
        Random r = new Random(7);
        for (int i = 0; i < 3000; i++) {
            Story s = story(r);
            boolean closed = closes(s.text());
            assertEquals(closed, closes(s.text() + " " + OTHER[s.language()][r.nextInt(4)]), s.text());
            Collections.shuffle(s.ends(), r);
            Collections.shuffle(s.runs(), r);
            assertEquals(closed, closes(s.text()), s.text());
        }
    }

    /** What the agent declares running keeps the work open whatever else is said, and starts no turn in either state. */
    @Test
    void whatIsDeclaredRunningKeepsItOpen() {
        Random r = new Random(3);
        String[] unusual = {"The build hasn't come back yet.", "CI is churning.", "The pipeline is midway.", "I kicked off the suite and left it.", "Deploy-ul e pe drum.", "Build-ul e pornit.", "Mai are puțin și termină CI.", "Everything finished.", "Totul s-a încheiat."};
        for (int i = 0; i < 300; i++) {
            String text = i < unusual.length ? unusual[i] : story(r).text();
            TurnOutcome o = said(text + done(",\"running\":\"CI run 12\""));
            assertEquals(State.PARTIAL, o.state(), text);
            assertTrue(o.background(), text);
            assertEquals("CI run 12", o.running());
            assertEquals(Move.STOP, WaitingTest.after(text + done(",\"running\":\"CI run 12\"")), text);
        }
    }

    @Test
    void whatRunsIsWaitedForNotStartedAgainAlsoWithWorkLeft() {
        Random r = new Random(11);
        for (int i = 0; i < 1500; i++) {
            Story s = story(r);
            if (!s.live().isEmpty()) assertEquals(Move.STOP, WaitingTest.after(s.text() + WaitingTest.partial("\"remaining\":\"unit tests\",\"needs\":\"\",\"running\":\"\"")), s.text());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "The build runs on every push.", "The server is running on port 8080.", "The tests ran and passed.", "Testele au rulat și au trecut.", "Nothing is running.", "Nu mai rulează nimic.", "Independent review is pending.", "Revizia independentă urmează.",
        "I fixed the job that was still running after shutdown.", "The docs say “the build is still running”.", "When CI is running, the button is disabled.", "Serverul rulează în fundal.", "I left the dev server running on purpose.", "The build is still running. Nothing is running anymore.",
        "The build and CI are still running. Both finished.", "Build-ul și CI rulează încă. Ambele s-au încheiat.", "`mvn test` is still running. It has finished now.",
    })
    void whatHasReallyEndedCloses(String text) {
        assertTrue(closes(text), text);
        assertEquals(State.COMPLETED, said(text + done(",\"running\":\"\",\"checks\":\"pending\"")).state(), text);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "The build and CI are still running. CI finished.", "The Linux build and the Windows build are running. The build finished.", "`mvn test` is still running. `npm test` finished.", "Mutation testing is still running. CI finished.", "The analysis is still running. The build finished.",
        "The build is still running. The server started and the report is finished.", "The build is still running. The independent review is pending.", "Two jobs are still running. One finished.", "The build is still running. CI is still running. It finished.", "The build is still running. It is documented. The tests passed.", "The build is still running. Nothing else is running.", "Build-ul rulează. Nu mai rulează nimic altceva.",
    })
    void anEndThatCouldBeOfAnotherClosesNothing(String text) {
        assertFalse(closes(text), text);
    }

    @ParameterizedTest
    @CsvSource({"claude,en", "claude,ro", "codex,en", "codex,ro"})
    void theWorkClosesOnlyAfterTheLastOne(String agent, String language) throws Exception {
        boolean en = language.equals("en");
        ChatEngine e = open(project("last-" + agent + language));
        e.command("/router adaptive");
        e.command("/check true");
        knob("MOCK_LOT", "{\"kind\":\"STANDARD\",\"risk\":\"MEDIUM\",\"unfinished\":true,\"why\":\"x\"}");
        WaitingTest.say(agent, (en ? "The build is still running. CI is still running. CI finished." : "Build-ul rulează. CI rulează. CI s-a terminat.") + done(""),
            (en ? "CI finished." : "CI s-a terminat.") + done(",\"running\":\"the build\""), (en ? "The build finished." : "Build-ul s-a terminat.") + done(",\"running\":\"\",\"checks\":\"pending\""));
        send(e, "@" + agent + " repară exportul");
        assertEquals(1, calls(agent).size());
        assertTrue(WaitingTest.work(e, agent).open());
        send(e, "@" + agent + " continuă");
        assertEquals(2, calls(agent).size());
        assertTrue(WaitingTest.work(e, agent).open(), "build-ul declarat încă rulează");
        send(e, "@" + agent + " continuă");
        Assignment a = WaitingTest.work(e, agent);
        assertEquals(3, calls(agent).size());
        assertEquals(Assignment.COMPLETED, a.status);
        assertEquals(TurnOutcome.Checks.PENDING, a.checks, "o verificare în așteptare nu e succes");
        assertEquals(0, a.continuations);
    }
}
