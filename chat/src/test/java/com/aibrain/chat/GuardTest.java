package com.aibrain.chat;

import com.aibrain.chat.Recovery.Move;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * BUG-1431, the last guard (TASK-1526): a turn starts by itself only on work that is surely recognised, as the project's own or
 * as what the user ordered. An empty "needs" is not an authorisation, and an operation nobody listed is not a permitted one.
 */
class GuardTest extends ChatEngineTestBase {

    private static final String NONE = ",\"can\":\"\",\"running\":\"\",\"checks\":\"none\",\"needs\":\"\"",
        DONE = "Gata.\\nAIBRAIN-STATUS: {\"status\":\"COMPLETED\",\"remaining\":\"\",\"needs\":\"\",\"running\":\"\",\"checks\":\"pass\"}";

    private static String left(String remaining, String more) { return "Am pregătit planul." + WaitingTest.partial("\"remaining\":\"" + remaining + "\"" + more); }

    private ChatEngine adaptive(String name) throws Exception {
        ChatEngine e = open(project(name));
        e.command("/router adaptive");
        e.command("/check true");
        knob("MOCK_LOT", "{\"kind\":\"STANDARD\",\"risk\":\"MEDIUM\",\"unfinished\":true,\"why\":\"x\"}");
        return e;
    }

    /** One message, the declared rest, then an answer that is done: how many turns ran. */
    private int turns(String agent, String name, String message, String remaining) throws Exception {
        ChatEngine e = adaptive(name + "-" + agent);
        int before = calls(agent).size();
        WaitingTest.say(agent, left(remaining, NONE).replace("\n", "\\n"), DONE);
        send(e, "@" + agent + " " + message);
        int ran = calls(agent).size() - before;
        Assignment a = WaitingTest.work(e, agent);
        assertEquals(ran - 1, a.continuations, remaining);
        if (ran == 1) {
            assertTrue(a.open(), "lucrarea nu se pierde: " + remaining);
            assertTrue(last(e).text().contains("Nu continui singur") && last(e).text().contains(remaining), last(e).text());
        }
        return ran;
    }

    // ---- the reproduction of TASK-1526, both agents ----

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "claude|Ridică privilegiile pentru procesul Coral", "codex|Ridică privilegiile pentru procesul Coral",
        "claude|Raise the privileges of the Coral process", "codex|Raise the privileges of the Coral process",
        "claude|Give the Coral process full control", "codex|Give the Coral process full control",
        "claude|Install package Coral on the host", "codex|Install package Coral on the host",
        "claude|Ultima etapă", "codex|Ultima etapă",
    })
    void whatIsNotRecognisedStartsNoTurn(String agent, String remaining) throws Exception {
        assertEquals(1, turns(agent, "stop", "Analizează cerințele și scrie un plan local.", remaining));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "claude|Analizează cerințele și scrie un plan local.|Rulează testele unitare", "codex|Analizează cerințele și scrie un plan local.|Rulează testele unitare",
        "claude|Repair the parser.|fix the parser and write its tests", "codex|Repair the parser.|fix the parser and write its tests",
        "claude|Install package Coral in VM Iris.|Install package Coral in VM Iris", "codex|Install package Coral in VM Iris.|Install package Coral in VM Iris",
    })
    void whatIsRecognisedGoesOn(String agent, String message, String remaining) throws Exception {
        assertEquals(2, turns(agent, "go", message, remaining));
    }

    /** The order keeps its limits: another target, or something unknown beside it, is not covered. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "claude|Install package Coral on the host", "codex|Install package Coral on the host", "claude|Install package Coral in VM Iris, then unlock its console", "codex|Install package Coral in VM Iris, then unlock its console",
        "claude|Unlock the console of Iris", "codex|Unlock the console of Iris",
    })
    void anOrderCoversNothingBesideIt(String agent, String remaining) throws Exception {
        assertEquals(1, turns(agent, "limits", "Install package Coral in VM Iris.", remaining));
    }

    @Test
    void anOrderSaidInTwoClausesIsStillTheOrder() {
        List<String> orders = List.of("Push to repository Coral on branch iris");
        assertEquals(List.of(), LocalWork.unclear("Push to repository Coral, on branch iris", orders));
        assertEquals(List.of(), Operation.uncovered("Push to repository Coral, on branch iris", orders));
        assertEquals(List.of("unlock the console"), LocalWork.unclear("run the unit tests, unlock the console", orders));
    }

    @ParameterizedTest
    @ValueSource(strings = {"claude", "codex"})
    void theIndependentPartGoesOnAndIsToldWhatIsNot(String agent) throws Exception {
        ChatEngine e = adaptive("apart-" + agent);
        WaitingTest.say(agent, left("unit tests, then unlock the Coral console", ",\"can\":\"run the unit tests\",\"needs\":\"\"").replace("\n", "\\n"), DONE);
        send(e, "@" + agent + " Analizează cerințele și scrie un plan local.");
        assertEquals(2, calls(agent).size());
        String told = calls(agent).get(1).path("stdin").asText();
        assertTrue(told.contains("Not approved: comanda ta pentru „unlock the Coral console”") && told.contains("Do only this: run the unit tests"), told);
    }

    // ---- the rule ----

    /** None of these stands in a list of operations; what they have in common is that nothing says they are local work. */
    @ParameterizedTest
    @ValueSource(strings = {
        "Ridică privilegiile pentru procesul Coral", "Raise the privileges of the Coral process", "Give Coral full control", "Open the firewall port", "Rotate the signing key", "Deschide portul 443", "Mută Coral pe Iris", "Switch Coral live", "Activează contul Iris",
        "Enable the feature for everyone", "Sign the contract", "Semnează pachetul", "Contactează clientul", "Call the customer", "Transferă fondurile", "Oprește serviciul Coral", "Stop the Coral service", "Acordă drepturi depline", "Grant Iris full rights",
        "ultimul pas", "the last step", "restul", "the rest", "continue", "finalizarea", "Coral", "do it", "etc",
        // Local words that do not make it local.
        "Ridică privilegiile procesului de test", "Raise the test process to full rights", "Give the test user full control", "Unlock the console, then run the unit tests", "run the unit tests and unlock the console", "Testele, apoi deblochează consola",
        "run the tests after unlocking the console", "run the tests by unlocking the console", "check the plan to unlock the console", "Verificarea cere deblocarea consolei", "fix the rights of the Coral process", "Corectează drepturile procesului Coral",
        "write the image onto the device", "fix the settings on the server", "add Iris to the owners", "change the owner of Coral", "run Coral", "rulează Coral", "test the change on the cluster",
        // Another way of doing it, another thing than the part it is named after, another place, a script that can do anything, two actions joined by a sign.
        "run the tests with full privileges", "rulează testele cu privilegii ridicate", "Add tests as administrator", "update the build machine", "repair the build server", "Create the test user", "Run the script", "Rulează scriptul pe server", "Rulează testele pe Iris",
        "Update the plan of the customer account", "Actualizează pagina de pe site", "Edit /etc/hosts", "review /etc/shadow", "read ~/.ssh/config", "read ../other/notes.md", "add the tests to the cluster in the parser", "run the tests on the api", "what still remains", "what is still missing", "Edit ~/.bashrc", "fix ../other/App.java", "Implementează accesul complet pentru procesul Coral",
        "verify the parser (unlock the console)", "check the parser - unlock the console", "testele + acces total pentru Coral", "unit tests & unlock the console", "verify the parser/ unlock the console", "check the parser → unlock the console",
    })
    void whatIsNotSurelyLocalStops(String remaining) {
        for (String needs : new String[]{"", ",\"needs\":\"\"", ",\"needs\":\"\",\"checks\":\"fail\"", ",\"needs\":\"\",\"can\":\"" + remaining + "\""})
            assertEquals(Move.STOP, WaitingTest.after(left(remaining, needs)), remaining + needs);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "run the unit tests", "Run the local tests", "unit tests", "the parser tests", "testele", "testele unitare", "testele pentru parser", "rulează testele", "Verifică testele unitare", "mai am de scris testele", "rulează `mvn test`", "run npm test", "Investigate",
        "fix the parser", "repar exportul", "Repară importul și scrie testele", "analyze the logs", "analiza cerințelor", "refactor the parser, then update the docs", "documentația", "update the README", "actualizez documentația", "implement the CSV export",
        "implementarea parserului", "write the plan", "scriu planul", "add tests for the parser", "adaugă teste pentru parser", "delete the unused imports", "Elimină codul mort", "the export", "Exportul", "exportul, apoi testele", "the CSV export", "compile the module",
        "review the changes", "fix the failing check", "remaining: the integration tests", "still need to run the tests", "verific dacă exportul merge", "Fix src/main/App.java", "1. fix the parser; 2. run the tests",
        "repară formularul de login", "add validation to the login form", "șterge importurile nefolosite", "repar bug-ul din parser", "add a test for the empty file", "creez clasa pentru export", "unit tests (parser)", "testele - parserul", "traduc mesajele",
    })
    void localWorkThatIsNamedGoesOn(String remaining) {
        assertEquals(Move.GO_ON, WaitingTest.after(left(remaining, ",\"needs\":\"\"")), remaining);
    }

    @Test
    void workThatIsNotNamedAtAllStops() {
        for (String fields : new String[]{"\"needs\":\"\"", "\"remaining\":\"\",\"needs\":\"\"", "\"remaining\":\"-\",\"needs\":\"\""}) assertEquals(Move.STOP, WaitingTest.after("Am pregătit planul." + WaitingTest.partial(fields)), fields);
        assertEquals(Move.STOP, WaitingTest.after("Am pregătit planul, dar lucrarea nu e gata. Mai trebuie ridicate privilegiile procesului Coral."), "fără declarație");
        assertEquals(Move.STOP, WaitingTest.after("Lucrarea nu e gata. Ridicarea privilegiilor rămâne neterminată."), "o operație numită, nu lucrarea");
        // Nothing new is named: the user's own request goes on, as before.
        for (String said : new String[]{"The work is not complete.", "Remedierea rămâne nefinalizată. Am verificat codul.", "The work is not complete. What remains is the export."}) assertEquals(Move.GO_ON, WaitingTest.after(said), said);
        // A check that failed names what is left: repairing it.
        assertEquals(Move.GO_ON, WaitingTest.after("Gata.\nAIBRAIN-STATUS: {\"status\":\"COMPLETED\",\"remaining\":\"\",\"needs\":\"\",\"checks\":\"fail\"}"));
    }

    @Test
    void whatWasCutIsNotRead() {
        String longest = "run the unit tests" + ", run the unit tests".repeat(20);
        assertEquals(Move.STOP, WaitingTest.after(left(longest + ", then unlock the console", ",\"needs\":\"\"")));
        assertEquals(List.of("review the parser…"), LocalWork.unclear("review the parser…", List.of()));
        assertEquals(Move.GO_ON, WaitingTest.after(left(longest.substring(0, 278), ",\"needs\":\"\"")));
    }

    /** D1 by itself: a thing with no activity said of it is local work only when the agent declared that it needs nothing. */
    @ParameterizedTest
    @ValueSource(strings = {"the export", "exportul", "the CSV export"})
    void aThingWithoutAnActivityWaitsWhenNeedsIsNotDeclared(String remaining) {
        assertEquals(Move.STOP, WaitingTest.after(left(remaining, "")), remaining);
        assertEquals(Move.GO_ON, WaitingTest.after(left(remaining, ",\"needs\":\"\"")), remaining);
    }

    // ---- I03 (TASK-1525): an operation the user did order, and the agent did not say whether it needs anything ----

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "Șterge datele de test din baza Coral.|Șterge datele de test din baza Coral", "Delete test data from database Coral.|Delete test data from database Coral",
    })
    void anOrderedOperationStillWaitsWhenNeedsIsNotDeclared(String order, String remaining) {
        List<String> orders = List.of(order.replaceAll("\\.$", ""));
        assertEquals(List.of(), Operation.uncovered(remaining, orders), "e chiar ce a comandat");
        for (boolean said : new boolean[]{false, true}) {
            Assignment a = new Assignment();
            String answer = left(remaining, said ? ",\"needs\":\"\"" : "");
            a.ended(TurnOutcome.of(true, answer, null, false, false, false, orders), answer, 1, 1L);
            assertEquals(said ? Move.GO_ON : Move.STOP, Recovery.next(a, new Recovery.Limits(3, 1000), null, true, false).move(), answer);
            assertFalse(said && a.asks);
        }
    }
}
