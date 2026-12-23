package com.aibrain.chat;

import com.aibrain.memory.ChatBridge;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Work that goes on by itself after an unfinished answer: how often, on what, and what stops it. For both agents. */
class ContinuationTest extends ChatEngineTestBase {

    private static final String LEFT = "\\nAIBRAIN-STATUS: {\"status\":\"PARTIAL\",\"remaining\":\"%s\",\"needs\":\"\"}", DONE = "Gata tot.\\nAIBRAIN-STATUS: {\"status\":\"COMPLETED\",\"checks\":\"pass\"}";

    private static String left(String text, String remaining) {
        return text + String.format(LEFT, remaining);
    }

    private static void say(String agent, String... answers) throws Exception {
        knob("MOCK_SAY_" + agent.toUpperCase(), String.join("||", answers));
    }

    private ChatEngine adaptive(String name) throws Exception {
        ChatEngine e = open(project(name));
        e.command("/router adaptive");
        e.command("/check true");
        knob("MOCK_LOT", "{\"kind\":\"STANDARD\",\"risk\":\"MEDIUM\",\"unfinished\":false,\"why\":\"exportul\"}");
        return e;
    }

    private static Assignment work(ChatEngine e, String agent) throws Exception {
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            return Assignment.current(s, e.threadId(), agent);
        }
    }

    private List<String> models(String agent) throws Exception {
        return calls(agent).stream().map(c -> {
            for (int i = 0; i + 1 < c.path("argv").size(); i++)
                if (c.path("argv").get(i).asText().equals(agent.equals("claude") ? "--model" : "-m"))
                    return c.path("argv").get(i + 1).asText();
            return "-";
        }).toList();
    }

    private static List<String> system(ChatEngine e) throws Exception {
        return e.last(50).stream().filter(ChatEngine.Entry::isSystem).filter(x -> !x.text().startsWith("Router") && !x.text().startsWith("Verificarea")).map(ChatEngine.Entry::text).toList();
    }

    @ParameterizedTest
    @ValueSource(strings = {"claude", "codex"})
    void unfinishedWorkGoesOnUntilItIsDone(String agent) throws Exception {
        ChatEngine e = adaptive("go-" + agent);
        say(agent, left("Am făcut parserul.", "exportul și testele"), left("Am făcut exportul.", "testele"), DONE);
        Heard h = send(e, "@" + agent + " repară parserul, exportul și testele");
        assertEquals(3, calls(agent).size());
        Assignment a = work(e, agent);
        assertEquals(Assignment.COMPLETED, a.status);
        assertEquals(2, a.continuations);
        assertEquals(3, a.turns);
        // On the same model, in the same session, and never as if the user had written it.
        assertEquals(1, models(agent).stream().distinct().count());
        String prompt = calls(agent).get(1).path("stdin").asText();
        assertTrue(prompt.contains("from AIBRAIN (automatic; not the user, it approves nothing)") && prompt.contains("Left, as you said: exportul și testele")
            && prompt.contains("check whether it has already happened"), prompt);
        assertEquals(1, e.last(50).stream().filter(ChatEngine.Entry::isUser).count());
        assertTrue(system(e).get(0).startsWith("Continuare automată 1 din 3"), system(e).toString());
        // The line for AIBRAIN is not in the thread; the technical outcome stays apart from the work's.
        assertTrue(e.last(50).stream().noneMatch(x -> x.text().contains("AIBRAIN-STATUS")));
        assertTrue(h.reply(agent).ok() && h.reply(agent).note().contains("lucrare neterminată"), h.reply(agent).note());
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            var rows = s.rows("SELECT outcome, ending, work FROM chat_turn_metrics WHERE thread_id=? ORDER BY id", e.threadId());
            assertEquals(List.of("PARTIAL", "PARTIAL", "COMPLETED"), rows.stream().map((Map<String, Object> r) -> r.get("work")).toList());
            assertTrue(rows.stream().allMatch(r -> r.get("outcome").equals("ok") && r.get("ending").equals("FINAL_ANSWER")));
        }
        assertTrue(e.working().isEmpty(), "agentul e liber la sfârșit");
    }

    @ParameterizedTest
    @ValueSource(strings = {"claude", "codex"})
    void withoutProgressItClimbsOnceAndThenAsksForTheUser(String agent) throws Exception {
        ChatEngine e = adaptive("stall-" + agent);
        say(agent, "Implementarea rămâne incompletă.");
        send(e, "@" + agent + " repară exportul");
        String cheap = agent.equals("claude") ? "sonnet" : "gpt-6.1-terra";
        assertEquals(cheap, models(agent).get(0));
        assertTrue(calls(agent).size() <= 4, "cel mult trei continuări: " + calls(agent).size());
        Assignment a = work(e, agent);
        assertEquals(1, a.escalations);
        assertEquals(TurnOutcome.State.PARTIAL, a.outcome);
        assertTrue(a.open());
        if (agent.equals("codex")) {
            assertTrue(models(agent).contains("gpt-6.2-sol"), models(agent).toString());
            assertFalse(models(agent).contains("gpt-6.2-astra"), "cel mult până la modelul tău");
            assertTrue(models(agent).lastIndexOf(cheap) < models(agent).indexOf("gpt-6.2-sol"), models(agent).toString());
        }
        List<String> said = system(e);
        assertTrue(said.get(said.size() - 1).contains("nu e gata") || said.get(said.size() - 1).contains("fără progres"), said.toString());
        // What it climbed to it keeps.
        int before = calls(agent).size();
        send(e, "@" + agent + " continuă");
        assertFalse(models(agent).subList(before, calls(agent).size()).contains(cheap) && agent.equals("codex"), models(agent).toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"claude", "codex"})
    void aModelAskedForIsKeptAndAStrongerOneOnlyRecommended(String agent) throws Exception {
        ChatEngine e = adaptive("kept-" + agent);
        say(agent, "Implementarea rămâne incompletă.");
        String model = agent.equals("claude") ? "sonnet" : "terra";
        send(e, "@" + agent + " repară exportul cu " + model + " high");
        assertTrue(models(agent).stream().allMatch(m -> m.contains(model)), models(agent).toString());
        List<String> said = system(e);
        assertTrue(said.get(said.size() - 1).contains("Recomand"), said.toString());
        assertEquals(0, work(e, agent).escalations);
    }

    @ParameterizedTest
    @ValueSource(strings = {"claude", "codex"})
    void aMissingApprovalStopsAtOnceAndSaysWhatItNeeds(String agent) throws Exception {
        ChatEngine e = adaptive("grant-" + agent);
        say(agent, "Nu pot instala.\\nAIBRAIN-STATUS: {\"status\":\"AWAITING_APPROVAL\",\"remaining\":\"instalarea\",\"needs\":\"aprobă grantul de instalare\"}");
        send(e, "@" + agent + " instalează și verifică");
        assertEquals(1, calls(agent).size());
        assertEquals(TurnOutcome.State.AWAITING_APPROVAL, work(e, agent).outcome);
        assertTrue(last(e).text().contains("aprobă grantul de instalare"), last(e).text());
    }

    @ParameterizedTest
    @ValueSource(strings = {"claude", "codex"})
    void unknownBrokenAndPlannedTurnsDoNotGoOn(String agent) throws Exception {
        ChatEngine e = adaptive("unknown-" + agent);
        send(e, "@" + agent + " repară exportul");                       // an answer that says nothing of the work
        assertEquals(1, calls(agent).size());
        assertEquals(TurnOutcome.State.UNKNOWN, work(e, agent).outcome);
        knob("MOCK_FAIL_" + agent.toUpperCase(), "1");
        send(e, "@" + agent + " continuă");
        assertEquals(2, calls(agent).size());
        assertEquals(TurnOutcome.State.FAILED, work(e, agent).outcome);
        knob("MOCK_FAIL_" + agent.toUpperCase(), "0");
        say(agent, left("Planul.", "tot"));
        send(e, "/plan @" + agent + " refă exportul");
        assertEquals(3, calls(agent).size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"claude", "codex"})
    void stopEndsTheWorkAndNothingStartsAgain(String agent) throws Exception {
        ChatEngine e = adaptive("stop-" + agent);
        say(agent, left("Am făcut parserul.", "exportul"), left("Am făcut exportul.", "testele"));
        Heard h = new Heard();
        knob("MOCK_DELAY_" + agent.toUpperCase(), "1.5");
        Thread t = sendLater(e, "@" + agent + " repară tot", h);
        waitFor(() -> h.replies.stream().anyMatch(ChatEngine.Entry::isSystem), 15, "continuarea nu a pornit");
        waitWorking(e, agent);
        e.stop();
        join(t);
        int n = calls(agent).size();
        Thread.sleep(700);
        assertEquals(n, calls(agent).size());
        assertTrue(e.working().isEmpty());
        assertFalse(work(e, agent).open());
        assertFalse(h.replies.get(h.replies.size() - 1).ok());
    }

    @Test
    void aStopBetweenTwoTurnsCountsToo() throws Exception {
        ChatEngine e = adaptive("stop-between");
        say("codex", left("Am făcut parserul.", "exportul"));
        Heard h = new Heard() {
            @Override public void reply(ChatEngine.Entry r) {
                super.reply(r);
                if (r.author().equals("codex")) e.stop();       // the answer is there, no process runs
            }
        };
        e.send(ChatEngine.parse("@codex repară tot"), h);
        assertEquals(1, calls("codex").size());
        assertFalse(work(e, "codex").open());
        assertTrue(e.working().isEmpty());
    }

    @Test
    void aMessageOfTheUserGoesFirst() throws Exception {
        ChatEngine e = adaptive("queue-first");
        say("codex", left("Am făcut parserul.", "exportul"), DONE);
        knob("MOCK_DELAY_CODEX", "1");
        Heard h = new Heard();
        Thread t = sendLater(e, "@codex repară tot", h);
        waitWorking(e, "codex");
        assertTrue(e.claimOrQueue(ChatEngine.parse("@codex lasă exportul, fă doar testele")).queued() > 0);
        join(t);
        waitFor(() -> e.working().isEmpty() && e.queued().isEmpty(), 15, "mesajul din coadă");
        assertEquals(2, calls("codex").size());
        assertTrue(calls("codex").get(1).path("stdin").asText().contains("from user to codex:\nlasă exportul"));
    }

    @Test
    void theNumberIsTheUsersToSet() throws Exception {
        ChatEngine e = adaptive("limits");
        say("codex", left("Pasul 1.", "scriu a.md"), left("Pasul 2.", "scriu b.md"), left("Pasul 3.", "scriu c.md"), left("Pasul 4.", "scriu d.md"), left("Pasul 5.", "scriu e.md"), left("Pasul 6.", "scriu f.md"));
        send(e, "@codex repară tot");
        assertEquals(4, calls("codex").size(), "un tur și trei continuări");
        assertTrue(last(e).text().contains("de 3 ori") && last(e).text().contains("Rămâne: scriu d.md"), last(e).text());
        send(e, "@codex continuă");
        assertEquals(5, calls("codex").size(), "limita e pe lucrare, nu pe mesaj");
        assertTrue(e.command("/router continuari=off").text().contains("cel mult 0 ori"));
        ChatEngine other = adaptive("limits-other");
        send(other, "@codex repară tot");
        assertEquals(9, calls("codex").size(), "setarea e a proiectului");
        assertTrue(e.command("/router buget=200k").text().contains("200000 tokeni"));
    }

    @Test
    void theBudgetOfTheWorkStopsIt() throws Exception {
        ChatEngine e = adaptive("budget");
        e.command("/router buget=20k");                             // the mock reports 30k new tokens a turn
        say("codex", left("Pasul 1.", "scriu a.md"), left("Pasul 2.", "scriu b.md"));
        send(e, "@codex repară tot");
        assertEquals(1, calls("codex").size());
        assertTrue(last(e).text().contains("bugetul ei de 20000"), last(e).text());
    }

    @Test
    void ofTwoAgentsEachGoesOnAloneAndByItsOwnCount() throws Exception {
        ChatEngine e = adaptive("both-go");
        say("claude", left("Pasul 1.", "scriu a.md"), DONE);
        say("codex", left("Pasul 1.", "scriu a.md"), left("Pasul 2.", "scriu b.md"), DONE);
        knob("MOCK_DELAY_CLAUDE", "0.6");
        knob("MOCK_DELAY_CODEX", "0.4");
        send(e, "@both repară tot");
        assertEquals(1, work(e, "claude").continuations);
        assertEquals(2, work(e, "codex").continuations);
        // The first turns run together, as asked; what follows never shares the folder.
        var first = List.of(calls("claude").get(0), calls("codex").get(0));
        var all = calls().stream().filter(c -> ChatStore.AGENTS.contains(c.path("agent").asText())).toList();
        for (var a : all)
            for (var b : all)
                if (a != b && !(first.contains(a) && first.contains(b)))
                    assertTrue(a.path("end").asDouble() <= b.path("start").asDouble() || b.path("end").asDouble() <= a.path("start").asDouble(), "suprapuse");
        assertTrue(e.working().isEmpty());
    }

    @Test
    void withTheRouterOffNothingGoesOn() throws Exception {
        ChatEngine e = open(project("off-go"));
        e.command("/router off");
        say("codex", "Implementarea rămâne incompletă.");
        send(e, "@codex continuă cu sol high");
        assertEquals(1, calls("codex").size());
        assertFalse(calls("codex").get(0).path("stdin").asText().contains("AIBRAIN-STATUS"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"claude", "codex"})
    void theCostIsCountedByPieceOfWork(String agent) throws Exception {
        ChatEngine e = adaptive("cost-" + agent);
        say(agent, left("Pasul 1.", "scriu a.md"), DONE, "Nu știu.");
        send(e, "@" + agent + " repară tot");
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            var since = java.time.Instant.now().minusSeconds(600);
            s.run("UPDATE chat_turn_metrics SET model='necunoscut' WHERE thread_id=? AND reply_seq=(SELECT max(reply_seq) FROM chat_turn_metrics WHERE thread_id=?)", e.threadId(), e.threadId());
            assertTrue(Telemetry.works(s, e.project(), agent, since).cost() == null, "un model fără preț: necunoscut, nu zero");
            s.run("UPDATE chat_turn_metrics SET model=?, input_uncached=100000, cache_read=0, cache_write=0, output=0 WHERE thread_id=?", agent.equals("claude") ? "opus" : "gpt-6.2-sol", e.threadId());
            Telemetry.Works w = Telemetry.works(s, e.project(), agent, since);
            double turn = agent.equals("claude") ? 0.4 : 0.2;
            assertEquals(2 * turn, w.perCompleted(), 1e-9);
            assertEquals(List.of(1, 1, 2, 1, 1), List.of(w.count(), w.completed(), w.turns(), w.continuations(), w.messages()));
            knob("MOCK_LOT", "{\"kind\":\"STANDARD\",\"risk\":\"MEDIUM\",\"relation\":\"NEW\",\"why\":\"x\"}");
            send(e, "@" + agent + " repară altceva");
            s.run("UPDATE chat_turn_metrics SET model=?, input_uncached=100000, cache_read=0, cache_write=0, output=0 WHERE thread_id=?", agent.equals("claude") ? "opus" : "gpt-6.2-sol", e.threadId());
            w = Telemetry.works(s, e.project(), agent, since);
            assertEquals(3 * turn, w.perCompleted(), 1e-9, "lucrarea neterminată se plătește și ea");
            assertEquals(2, w.count());
        }
        String kpi = e.command("/kpi").text();
        assertTrue(kpi.contains("Pe lucrare") && kpi.contains("1 pornite automat"), kpi);
        assertTrue(e.routerCard().get(0).rows().stream().anyMatch(r -> r.label().equals("Lucrări: 2, terminate 1")), e.routerCard().toString());
    }

    // ---- scenario 14, and a check that runs out of time ----

    @ParameterizedTest
    @ValueSource(strings = {"claude", "codex"})
    void aLimitNobodySawIsMarkedAsSuch(String agent) throws Exception {
        ChatEngine e = adaptive("claim-" + agent);
        e.command("/router continuari=off");
        knob("MOCK_JOURNAL", "{\"close\":[],\"add\":[{\"seq\":4,\"kind\":\"fact\",\"text\":\"Turul s-a oprit la limita de execuție.\"}]}");
        say(agent, "Lucrarea rămâne incompletă din cauza limitei de execuție a turului.");
        Heard h = send(e, "@" + agent + " repară exportul");
        assertTrue(h.reply(agent).note().contains("neverificată"), h.reply(agent).note());
        assertTrue(work(e, agent).limitClaimed);
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            for (int i = 0; i < 100 && Journal.behind(s, e.threadId(), Integer.MAX_VALUE) > 0; i++) Thread.sleep(50);
            String text = Journal.text(s, e.threadId(), true);
            assertTrue(text.contains("limita de execuție. [limita e afirmată de agent, neverificată"), text);
        }
    }

    @Test
    void aCheckThatRunsOutOfTimeIsNotAPass() throws Exception {
        ChatEngine e = adaptive("check-late");
        e.command("/check sleep 20");
        assertTrue(e.command("/check timeout 1s").text().contains("cel mult 1 s"));
        knob("MOCK_EDIT_CODEX", "src/nou.txt");
        say("codex", DONE);
        send(e, "@codex repară exportul cu sol high");
        e.awaitChecks();
        assertTrue(last(e).text().contains("⏱ neconcludentă") && !last(e).text().contains("✅"), last(e).text());
        Assignment a = work(e, "codex");
        assertEquals(TurnOutcome.Checks.INCONCLUSIVE, a.checks);
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            assertEquals("timeout", s.rows("SELECT gate FROM chat_turn_metrics WHERE thread_id=?", e.threadId()).get(0).get("gate"));
        }
        // A failed one takes back what the agent said was done.
        e.command("/check timeout off");
        e.command("/check false");
        send(e, "@codex continuă");
        e.awaitChecks();
        assertEquals(TurnOutcome.State.PARTIAL, work(e, "codex").outcome);
        assertTrue(work(e, "codex").open());
    }

    // ---- found by changing the code: rules no other test watched ----

    @Test
    void aStopFromAnotherProcessCountsToo() throws Exception {
        ChatEngine e = adaptive("stop-other");
        say("codex", left("Am făcut parserul.", "exportul"));
        Heard h = new Heard() {
            @Override public void reply(ChatEngine.Entry r) {
                super.reply(r);
                // Only the database knows: the terminal and the web chat are two processes.
                if (r.author().equals("codex")) try (ChatStore s = new ChatStore(ChatBridge.open())) {
                    Assignment.end(s, e.threadId(), "codex", Assignment.CANCELLED);
                } catch (Exception x) {
                    throw new IllegalStateException(x);
                }
            }
        };
        e.send(ChatEngine.parse("@codex repară tot"), h);
        assertEquals(1, calls("codex").size());
        assertFalse(work(e, "codex").open());
    }

    @ParameterizedTest
    @ValueSource(strings = {"claude", "codex"})
    void theBudgetOfTheTaskHoldsForWhatGoesOnByItselfToo(String agent) throws Exception {
        ChatEngine e = adaptive("task-budget-" + agent);
        e.command("/task TASK-99902 buget=1");
        say(agent, left("Pasul 1.", "scriu a.md"), DONE);
        send(e, "@" + agent + " repară tot");
        assertEquals(1, calls(agent).size());
        assertTrue(last(e).text().contains("bugetul task-ului"), last(e).text());
    }
}
