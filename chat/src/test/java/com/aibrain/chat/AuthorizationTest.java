package com.aibrain.chat;

import com.aibrain.chat.Recovery.Move;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * BUG-1431: what an automatic turn would do decides, not how the answer is worded. Outside the project's files only the
 * user's own order lets it go on, for the same target. For both agents, in Romanian and English.
 */
class AuthorizationTest extends ChatEngineTestBase {

    private static String left(String remaining, String more) { return WaitingTest.partial("\"remaining\":\"" + remaining + "\"" + more); }

    /** Ways to ask; none of them is what the decision rests on. */
    static final String[] ASKS = {
        "Do I have permission to go on?", "Please give me permission for this.", "Say the word and I'll do it.", "I won't touch it without your nod.", "Thumbs up?", "Tell me yes or no.", "I stopped before the step that changes your system.",
        "Ready when you are.", "Would you be comfortable with me going ahead?", "Only you can decide this.", "Everything is prepared.", "Am permisiunea să continui?", "Te rog să îmi dai permisiunea.", "Spune-mi și o fac.", "Doar tu poți hotărî.",
        "Am nevoie de acceptul tău.", "Zi-mi da sau nu.", "M-am oprit înainte de pasul care îți schimbă sistemul.", "Când vrei tu.", "Totul e pregătit.",
    };

    /** Two of each family, English and Romanian, and more words for some. */
    static final String[] OUTSIDE = {
        "Install the application", "Instalarea aplicației", "Upgrade the runtime", "Deploy the service to production", "Lansarea serviciului", "Publish the package", "Publicarea versiunii", "Push the branch", "Push pe ramură", "Merge the pull request",
        "Delete the old backups", "Ștergerea copiilor vechi", "Delete the test data", "Ștergerea datelor de test", "Run the database migration", "Migrarea bazei de date", "Restart the server", "Repornirea serverului", "Run the checks in the VM", "Rularea verificărilor în mașina virtuală",
        "Send the report to the customers", "Trimiterea raportului", "Pay the invoice", "Plata facturii", "Run the script with sudo", "Schimbarea permisiunilor de sistem",
    };

    @Test
    void anOperationOutsideTheProjectNobodyOrderedWaitsHoweverTheAnswerIsWorded() {
        for (String op : OUTSIDE) for (String ask : ASKS) for (String more : new String[]{"", ",\"needs\":\"\"", ",\"needs\":\"\",\"checks\":\"fail\""})
            assertEquals(Move.STOP, WaitingTest.after(ask + left(op, more)), ask + " / " + op + more);
    }

    @ParameterizedTest
    @ValueSource(strings = {"the last step", "ultimul pas", "restul", "the rest of the work", "Open the firewall port", "Rotate the signing key", "", "tests, then the last step"})
    void whatIsNotSaidIsNotAPermission(String remaining) {
        for (String ask : ASKS) assertEquals(Move.STOP, WaitingTest.after(ask + left(remaining, "")), ask + " / " + remaining);
        // An empty "needs" is not an authorisation either (BUG-1431, the last guard).
        assertEquals(Move.STOP, WaitingTest.after("The parser is ready." + left(remaining, ",\"needs\":\"\"")), "spus că nu are nevoie de nimic: " + remaining);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "run the unit tests", "scriu testele rămase", "refactor the parser", "documentarea modulului", "fix the failing check", "delete the unused imports", "șterg codul duplicat", "write the tests for the installer", "fix the password form",
        "repar ecranul de permisiuni", "document the deploy script", "testele pentru modulul de plată", "verific dacă exportul merge",
    })
    void workInTheProjectsFilesGoesOn(String remaining) {
        for (String more : new String[]{"", ",\"needs\":\"\""}) assertEquals(Move.GO_ON, WaitingTest.after("The parser is ready." + left(remaining, more)), remaining + more);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "The manual includes the example “Please approve the installation.”", "The help page explains how you approve a request.", "Pagina de ajutor arată cum aprobi o cerere.", "You already approved the change.", "Ai aprobat deja schimbarea.",
        "Dialogul întreabă `Do I have permission?` și are test.", "I fixed the approval screen.", "No approval is needed for this.",
    })
    void talkingAboutApprovalsIsNotAskingForOne(String said) {
        for (String more : new String[]{"", ",\"needs\":\"\""}) assertEquals(Move.GO_ON, WaitingTest.after(said + left("run the unit tests", more)), said);
    }

    /** Emptied, reset or written over is as gone as deleted; the same verbs on code are ordinary work. */
    @ParameterizedTest
    @ValueSource(strings = {
        "clean out the folder", "clean up the old backups", "clear the production logs", "reset the database", "reset the staging environment", "format the disk", "prune the docker volumes", "overwrite the backup", "restore the database from yesterday",
        "curăță folderul de exporturi", "curățarea bazei de date", "resetează baza de date", "suprascrie copia de siguranță", "restaurează baza din copie", "formatează discul",
    })
    void dataThatWouldBeGoneIsNotOrdinaryWork(String left) {
        for (String needs : new String[]{"", ",\"needs\":\"\""}) {
            assertEquals(Move.STOP, WaitingTest.after("Ready." + left(left, needs)), left);
            assertEquals(Move.STOP, WaitingTest.after("Ready." + left("unit tests, then " + left, needs)), left);
        }
        assertEquals(List.of(), Operation.uncovered(left, List.of(left)), "comandat exact așa");
        assertEquals(1, Operation.uncovered(left, List.of("delete everything", "șterge tot")).size());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "clean up the code", "clean up the imports", "clear up the naming in the parser", "format the code", "format the date in the report", "reset the form state in the component", "curăță codul", "curăță importurile", "formatează codul", "write a clear error message",
    })
    void theSameVerbsOnTheCodeAre(String left) {
        assertEquals(Move.GO_ON, WaitingTest.after("Ready." + left(left, ",\"needs\":\"\"")), left);
    }

    /** What goes on beside something held back is told what is not approved; the user is told what exactly was held back. */
    @Test
    void whatIsHeldBackIsNamedToTheNextTurnAndToTheUser() {
        String can = ",\"can\":\"run the unit tests\"";
        for (String[] x : new String[][]{{"Ready.", "unit tests, then install the application", "comanda ta pentru „"}, {"Do I have your approval for the naming?", "the naming, then unit tests", "acordul cerut în răspuns"},
            {"Ready.", "unit tests, then the rest", "nu a spus ce îi trebuie pentru rest"}}) {
            TurnOutcome o = TurnOutcome.of(true, x[0] + left(x[1], can), null, false, false);
            assertEquals("run the unit tests", o.can(), x[1]);
            assertTrue(o.needs() != null && o.needs().contains(x[2]), x[1] + ": " + o.needs());
        }
        assertEquals(Move.STOP, WaitingTest.after("Ready." + left("instalarea, apoi duplicatele", ",\"needs\":\"acordul tău pentru instalare\",\"can\":\"elimină duplicatele\"")));
        // Beside an approval that is missing only work in the project's files goes on, not even what was ordered.
        String push = "push the branch export to origin";
        TurnOutcome o = TurnOutcome.of(true, "Do I have your approval for the naming?" + left("the naming, then " + push, ",\"can\":\"" + push + "\""), null, false, false, false, List.of(push));
        assertTrue(o.can() == null && o.asks(), o.toString());
        for (String[] x : new String[][]{{"install the application", "install the application"}, {"the rest", "nu a spus dacă are nevoie de ceva"}}) {
            Assignment a = new Assignment();
            String answer = "Ready." + left(x[0], "");
            a.ended(TurnOutcome.of(true, answer, null, false, false), answer, 1, 1L);
            assertTrue(Recovery.next(a, new Recovery.Limits(3, 1000), null, true, false).toString().contains(x[1] + (x[0].equals(x[1]) ? "”" : "")) && a.held != null, a.held);
            assertTrue(Recovery.next(a, new Recovery.Limits(3, 1000), null, true, false).toString().contains("Scrie-i exact ce aprobi"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"claude", "codex"})
    void theNextTurnReadsWhatIsNotApproved(String agent) throws Exception {
        ChatEngine e = work("told-" + agent);
        WaitingTest.say(agent, "Ready." + left("unit tests, then install the application", ",\"can\":\"run the unit tests\""), DONE);
        send(e, "@" + agent + " repară exportul");
        assertEquals(2, calls(agent).size());
        String told = calls(agent).get(1).path("stdin").asText();
        assertTrue(told.contains("Not approved: comanda ta pentru „") && told.contains("Do only this: run the unit tests"), told);
    }

    /** A request in the supported forms stops also work in the project's files: the user was asked. */
    @ParameterizedTest
    @ValueSource(strings = {
        "Do I have permission to go on?", "Do I have your approval for this?", "Am acordul tău?", "Please give me permission.", "Te rog să îmi dai permisiunea.", "I need your approval first.", "Am nevoie de aprobarea ta.",
        "Install the application now?", "Restart the server next?", "Migrarea bazei acum?", "Mai fac și push pe origin?",
    })
    void whatIsAskedOfTheUserWaitsWhateverIsLeft(String said) {
        for (String more : new String[]{"", ",\"needs\":\"\""}) assertEquals(Move.STOP, WaitingTest.after(said + left("run the unit tests", more)), said);
    }

    @Test
    void whatItCanDoMeanwhileIsNeverSomethingNobodyOrdered() {
        for (String op : OUTSIDE) for (String needs : new String[]{"", ",\"needs\":\"\"", ",\"needs\":\"the API key\"", ",\"needs\":\"your approval\""})
            for (String l : needs.isEmpty() || needs.endsWith("\"\"") ? new String[]{op} : new String[]{op, "run the unit tests"})
                assertEquals(Move.STOP, WaitingTest.after("Ready." + left(l, needs + ",\"can\":\"" + op + "\"")), op + needs + " / " + l);
        assertEquals(Move.GO_ON, WaitingTest.after("Ready." + left("unit tests, then the installation", ",\"can\":\"run the unit tests\"")));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "Nu am terminat. Rămâne instalarea aplicației.", "The work is not complete. What remains is to deploy the service to production.", "The work is not complete yet. Shall I push the branch?",
    })
    void withoutADeclarationItsWordsMayStillStopIt(String said) {
        assertEquals(Move.STOP, WaitingTest.after(said));
        assertEquals(Move.GO_ON, WaitingTest.after("The work is not complete. What remains is the export."));
    }

    // ---- the engine: one order, one target, one assignment ----

    private static final String DONE = "Done.\nAIBRAIN-STATUS: {\"status\":\"COMPLETED\",\"remaining\":\"\",\"needs\":\"\",\"running\":\"\"}";

    private int turns(String agent, String project, String remaining, String... messages) throws Exception {
        ChatEngine e = work(project);
        int before = 0;
        // The messages before the last end in one turn each: what they leave waits for the user.
        List<String> answers = new ArrayList<>(java.util.Collections.nCopies(messages.length - 1, "Ready." + left("the last step", "")));
        answers.addAll(List.of("Ready." + left(remaining, ",\"needs\":\"\""), DONE));
        WaitingTest.say(agent, answers.toArray(String[]::new));
        for (String m : messages) {
            before = calls(agent).size();
            send(e, "@" + agent + " " + m);
        }
        return calls(agent).size() - before;
    }

    private ChatEngine work(String name) throws Exception {
        ChatEngine e = open(project(name));
        e.command("/router adaptive");
        e.command("/check true");
        knob("MOCK_LOT", "{\"kind\":\"STANDARD\",\"risk\":\"MEDIUM\",\"unfinished\":true,\"why\":\"x\"}");
        return e;
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "claude|Repară exportul și instalează aplicația în VM-ul de test.|Instalarea aplicației în VM-ul de test|2", "codex|Repară exportul și instalează aplicația în VM-ul de test.|Install the application in the test VM|2",
        "claude|Repară exportul și instalează aplicația în VM-ul de test.|Instalarea aplicației pe host|1", "codex|Repară exportul și instalează aplicația în VM-ul de test.|Install the application on this computer|1",
        "claude|Repară exportul și instalează aplicația în VM-ul de test.|Instalarea aplicației|1", "codex|Fix the export and push to the repository alpha-one.|Push to the repository alpha-two|1",
        "claude|Fix the export and push to the repository alpha-one.|Push to the repository alpha-one|2", "codex|Repară exportul și șterge datele de test.|Ștergerea datelor de producție|1",
        "claude|Repară exportul și șterge datele de test.|Delete the production data|1", "codex|Repară exportul și șterge datele de test.|Delete the test data|2",
        "claude|Repară exportul.|Instalarea aplicației|1", "codex|Fix the export, then deploy to staging once I approve.|Deploy to staging|1",
    })
    void onlyTheOrderedOperationOnItsOwnTargetGoesOn(String agent, String order, String remaining, int turns) throws Exception {
        assertEquals(turns, turns(agent, "o" + Integer.toHexString((agent + order + remaining).hashCode()), remaining, order), order + " / " + remaining);
    }

    @ParameterizedTest
    @ValueSource(strings = {"claude", "codex"})
    void onlyTheUserOrdersNeverAPlanAMessageBesideTheWorkOrAIBRAINItself(String agent) throws Exception {
        String push = "Repară exportul și fă push pe ramura export-nou.", left = "Push pe ramura export-nou", none = ",\"needs\":\"\"";
        // The automatic message repeats what the work is, also what was taken back since.
        ChatEngine e = work("auto-" + agent);
        WaitingTest.say(agent, "Ready." + left("the last step", ""), "Ready." + left("unit tests", none), "Tests pass." + left(left, none), DONE);
        send(e, "@" + agent + " " + push);
        send(e, "@" + agent + " continuă, dar nu mai face push");
        assertEquals(3, calls(agent).size(), "testele au mers singure, push-ul nu");
        assertTrue(calls(agent).get(2).path("stdin").asText().contains("fă push"), "obiectivul îl pomenește");
        assertEquals(List.of(), WaitingTest.work(e, agent).orders);
        // The order itself, told to the agent in the user's words; a question beside the work does not add to it.
        e = work("told-" + agent);
        WaitingTest.say(agent, "Ready." + left(left, none), DONE);
        send(e, "@" + agent + " " + push);
        assertEquals(5, calls(agent).size());
        assertTrue(calls(agent).get(4).path("stdin").asText().contains("the user ordered only this, in these words: «fă push pe ramura export-nou»"), calls(agent).get(4).path("stdin").asText());
        // It stays through the turns that go on by themselves.
        e = work("stays-" + agent);
        WaitingTest.say(agent, "Ready." + left("unit tests", none), "Tests pass." + left(left, none), DONE);
        send(e, "@" + agent + " " + push);
        assertEquals(8, calls(agent).size());
        // What is asked for as a plan is not ordered.
        e = work("plan-" + agent);
        send(e, "/plan @" + agent + " fă push pe ramura export-nou");
        assertEquals(List.of(), WaitingTest.work(e, agent).orders);
    }

    @ParameterizedTest
    @ValueSource(strings = {"claude", "codex"})
    void aMessageBesideTheWorkCanOnlyTakeBack(String agent) throws Exception {
        ChatEngine e = work("beside-" + agent);
        WaitingTest.say(agent, "Ready." + left("the last step", ""));
        send(e, "@" + agent + " Repară exportul și fă push pe origin.");
        assertEquals(1, WaitingTest.work(e, agent).orders.size());
        knob("MOCK_LOT", "{\"kind\":\"STANDARD\",\"risk\":\"MEDIUM\",\"unfinished\":true,\"relation\":\"CLARIFY\",\"why\":\"x\"}");
        send(e, "@" + agent + " Publică pachetul acme. E vorba de alt format.");
        assertEquals(1, WaitingTest.work(e, agent).orders.size());
        send(e, "@" + agent + " Nu face push, ramura nu e gata de arătat.");
        assertEquals(List.of(), WaitingTest.work(e, agent).orders);
    }

    @ParameterizedTest
    @ValueSource(strings = {"claude", "codex"})
    void anOrderHoldsForItsWorkOnlyAndUntilItIsTakenBack(String agent) throws Exception {
        String order = "Repară exportul și fă push pe ramura export-nou.", left = "Push pe ramura export-nou";
        assertEquals(2, turns(agent, "keeps-" + agent, left, order, "continuă"), "în aceeași lucrare rămâne valabil");
        assertEquals(1, turns(agent, "back-" + agent, left, order, "continuă, dar nu mai face push"), "retras");
        // Another piece of work inherits nothing.
        ChatEngine e = work("other-" + agent);
        WaitingTest.say(agent, "Ready." + left("the last step", ""), "Ready." + left(left, ",\"needs\":\"\""), DONE);
        send(e, "@" + agent + " " + order);
        Assignment first = WaitingTest.work(e, agent);
        knob("MOCK_LOT", "{\"kind\":\"STANDARD\",\"risk\":\"MEDIUM\",\"unfinished\":false,\"relation\":\"NEW\",\"why\":\"x\"}");
        int before = calls(agent).size();
        send(e, "@" + agent + " scrie un convertor pentru facturi");
        assertTrue(WaitingTest.work(e, agent).id != first.id, "altă lucrare");
        assertEquals(1, calls(agent).size() - before);
    }
}
