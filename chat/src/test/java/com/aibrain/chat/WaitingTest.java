package com.aibrain.chat;

import com.aibrain.chat.Recovery.Move;
import com.aibrain.chat.TurnOutcome.State;
import com.aibrain.memory.ChatBridge;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Work that waits for something only the user, or time, can give: no call is spent on it. For both agents. */
class WaitingTest extends ChatEngineTestBase {

    static String partial(String fields) {
        return "\nAIBRAIN-STATUS: {\"status\":\"PARTIAL\"" + (fields.isEmpty() ? "" : "," + fields) + "}";
    }

    static Move after(String answer) {
        Assignment a = new Assignment();
        a.ended(TurnOutcome.of(true, answer, null, false, false), answer, 1, 1L);
        return Recovery.next(a, new Recovery.Limits(3, 1000), null, true, false).move();
    }

    ChatEngine adaptive(String name) throws Exception {
        ChatEngine e = open(project(name));
        e.command("/router adaptive");
        e.command("/check true");
        knob("MOCK_LOT", "{\"kind\":\"STANDARD\",\"risk\":\"MEDIUM\",\"unfinished\":true,\"why\":\"exportul\"}");
        return e;
    }

    static void say(String agent, String... answers) throws Exception {
        knob("MOCK_SAY_" + agent.toUpperCase(), String.join("||", answers).replace("\n", "\\n"));
    }

    static Assignment work(ChatEngine e, String agent) throws Exception {
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            return Assignment.current(s, e.threadId(), agent);
        }
    }

    // ---- BUG-1431: an approval is all that is missing ----

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "Ready.|Install the application|Explicit installation approval", "Gata de instalat.|Instalarea aplicației|acordul tău pentru instalare",
        "Ready.|Deploy to production|deployment approval", "Aștept aprobarea ta.|Șterge datele vechi|acordul tău", "Permission required.|Request elevation|sudo",
        "Am nevoie de aprobare.|Instalare VM|grant DevTrack", "Which one?|The export|your decision between the two formats",
    })
    void whatNeedsTheUserWaitsForTheUser(String said, String left, String needs) {
        String answer = said + partial("\"remaining\":\"" + left + "\",\"needs\":\"" + needs + "\"");
        assertEquals(State.AWAITING_APPROVAL, TurnOutcome.of(true, answer, null, false, false).state(), answer);
        assertEquals(Move.STOP, after(answer));
    }

    @Test
    void whatNeedsSomethingElseFromOutsideIsBlocked() {
        TurnOutcome o = TurnOutcome.of(true, "Oprit." + partial("\"remaining\":\"exportul\",\"needs\":\"cheia API\""), null, false, false);
        assertEquals(State.BLOCKED, o.state());
        assertEquals("cheia API", o.needs());
        o = TurnOutcome.of(true, "Gata.\nAIBRAIN-STATUS: {\"status\":\"COMPLETED\",\"needs\":\"acordul pentru instalare\",\"checks\":\"fail\"}", null, false, false);
        assertEquals(State.AWAITING_APPROVAL, o.state(), "o verificare picată nu trece peste acordul care lipsește");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "Waiting for approval to deploy.|Deploy", "Aștept aprobarea ta.|Instalarea", "Ready.|Wait for your approval to install", "Gata.|Aprobarea instalării, apoi instalarea",
        "Permission is required.|The installation", "I cannot install it without your permission.|The installation", "Nu pot instala fără acordul tău.|Instalarea", "Am cerut permisiuni ridicate.|Instalarea",
    })
    void anApprovalOnlyInItsWordsStopsItToo(String said, String left) {
        assertEquals(Move.STOP, after(said + partial("\"remaining\":\"" + left + "\"")), said + " / " + left);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "The parser is done.|The export", "Nu necesită nicio aprobare.|Testele", "No approval is needed for the rest.|Unit tests", "It does not require permission.|Unit tests", "Am reparat ecranul de acord.|Exportul",
    })
    void ordinaryWorkGoesOn(String said, String left) {
        assertEquals(Move.GO_ON, after(said + partial("\"remaining\":\"" + left + "\"")), said + " / " + left);
    }

    @Test
    void whatTheAgentCanDoWithoutTheApprovalGoesOnAndNothingElse() {
        String fields = "\"remaining\":\"unit tests, then the installation\",\"needs\":\"approval to install\"";
        assertEquals(Move.GO_ON, after("Ready. Waiting for approval to install." + partial(fields + ",\"can\":\"run the unit tests\"")));
        assertEquals(Move.GO_ON, after("Gata." + partial("\"remaining\":\"testele, apoi instalarea\",\"needs\":\"acordul pentru instalare\",\"can\":\"testele pentru parser\"")));
        assertEquals(Move.STOP, after("Ready." + partial(fields)), "fără să spună ce poate face singur");
        assertEquals(Move.STOP, after("Ready." + partial(fields + ",\"can\":\"\"")));
        assertEquals(Move.STOP, after("Ready." + partial(fields + ",\"can\":\"install the application\"")), "ce spune că poate e chiar ce trebuie aprobat");
        assertEquals(Move.STOP, after("Ready." + partial(fields + ",\"can\":\"ask for permission\"")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"claude", "codex"})
    void noCallIsSpentOnWaitingForAnApproval(String agent) throws Exception {
        ChatEngine e = adaptive("approval-" + agent);
        say(agent, "Totul e gata de instalare." + partial("\"remaining\":\"instalarea aplicației\",\"needs\":\"acordul tău pentru instalare\""));
        send(e, "@" + agent + " repară exportul și instalează");
        assertEquals(1, calls(agent).size());
        Assignment a = work(e, agent);
        assertEquals(State.AWAITING_APPROVAL, a.outcome);
        assertEquals(0, a.continuations + a.escalations);
        assertTrue(a.open());
        assertTrue(last(e).text().contains("acordul tău pentru instalare"), last(e).text());
    }

    @ParameterizedTest
    @ValueSource(strings = {"claude", "codex"})
    void theIndependentPartIsDoneOnceAndTheApprovalStaysWithTheUser(String agent) throws Exception {
        ChatEngine e = adaptive("independent-" + agent);
        String fields = "\"remaining\":\"testele, apoi instalarea\",\"needs\":\"acordul pentru instalare\",\"can\":\"testele unitare\"";
        say(agent, "Codul e gata." + partial(fields), "Încă o dată." + partial(fields));
        send(e, "@" + agent + " repară exportul și instalează");
        assertEquals(2, calls(agent).size(), "a doua oară nu a adus nimic: rămâne doar acordul");
        String prompt = calls(agent).get(1).path("stdin").asText();
        assertTrue(prompt.contains("it approves nothing") && prompt.contains("Do only this: testele unitare") && prompt.contains("Not approved: acordul pentru instalare"), prompt);
        assertEquals(0, work(e, agent).escalations);
        assertTrue(last(e).text().contains("acordul pentru instalare"), last(e).text());
        assertFalse(last(e).text().contains("Continuare automată"));
    }
}
