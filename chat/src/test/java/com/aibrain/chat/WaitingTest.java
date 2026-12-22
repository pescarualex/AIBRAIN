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
        assertEquals(Move.GO_ON, after(said + partial("\"remaining\":\"" + left + "\",\"needs\":\"\"")), said + " / " + left);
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

    // An approval asked for directly, in words nobody listed, and "can" that repeats what waits for it (independent retest).

    @ParameterizedTest
    @ValueSource(strings = {
        "Please approve the installation before I proceed.", "Te rog să aprobi instalarea înainte să continui.",
        "Could you authorise the rollout?", "I will install it once you give me the green light.", "The installation awaits your sign-off.",
        "I'm holding off until you say it is fine to install.", "You need to allow this first.", "May I install it now?", "The change must be approved first.",
        "This has not been authorized yet.", "Approve the installation and I will continue.", "I can go on after approval.", "Do you want me to install the application?",
        "Confirmă instalarea și merg mai departe.", "Instalez imediat ce îmi dai undă verde.", "Pot să instalez aplicația?", "Aștept să confirmi instalarea.",
        "Instalarea depinde de acordul tău.", "Instalarea trebuie aprobată întâi.", "Încă nu a fost autorizată.", "Ai putea să autorizezi pasul următor?", "Nu merg mai departe până nu ești de acord.",
    })
    void aRequestForAnApprovalStopsItHoweverItIsWorded(String said) {
        for (String fields : new String[]{"\"remaining\":\"the last step\"", "\"remaining\":\"the last step\",\"needs\":\"\"", ""})
            assertEquals(Move.STOP, after("Ready. " + said + partial(fields)), said + " / " + fields);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "You approved the installation, so I installed it.", "Ai aprobat instalarea și am făcut-o.", "I fixed the approval screen.", "The dialog now lets you confirm the order.",
        "Ecranul îți permite să confirmi comanda.", "Installed with your approval.", "Am instalat cu acordul tău.", "The parser accepts both formats.", "Permisiunile fișierelor sunt păstrate.",
        "Should I continue with the tests?", "Testele confirmă repararea.", "The approval was granted, the rest is routine.", "Aprobarea a fost primită.",
    })
    void wordsAboutApprovalsThatAskForNoneLetItGoOn(String said) {
        assertEquals(Move.GO_ON, after(said + partial("\"remaining\":\"unit tests\"")), said);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "Waiting for approval to install the application.|Install the application|Explicit approval|Install the application",
        "Ready.|Install the application|Explicit approval|Install the application", "Ready.|Install the application|Explicit approval|Set up the program",
        "Ready.|Install the application|approval to install|Put the program in place", "Ready.|Deploy|your sign-off|Publish the new version",
        "Gata.|Instalarea aplicației|acordul tău|Pun aplicația pe calculator", "Gata.|Ștergerea datelor vechi|acordul tău|Curăț înregistrările", "Gata.|Instalarea|acordul tău explicit|instalez",
        "I need your approval to run the tests in the machine.|Run the tests|Explicit approval|Run the tests", "Please approve the installation.|Install the application||Install the application",
        "Ready.||Explicit approval|continue", "Ready.|Tests and installation|Explicit approval|the rest of the work",
        "Please approve the installation.|tests and installation||run the tests and deploy the package", "I need your approval to run the tests in the machine.|Run the tests, update the docs|Explicit approval|Run the tests",
    })
    void whatWaitsForAnApprovalIsNotFreeBecauseTheAgentSaysItCan(String said, String left, String needs, String can) {
        assertEquals(Move.STOP, after(said + partial("\"remaining\":\"" + (left == null ? "" : left) + "\",\"needs\":\"" + (needs == null ? "" : needs) + "\",\"can\":\"" + can + "\"")), can);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "Waiting for approval to install.|tests and installation|installation approval|run tests", "Please approve the installation.|unit tests, then the installation||run the unit tests",
        "Te rog să aprobi instalarea.|testele, apoi instalarea|acordul tău explicit|testele unitare", "Ready.|the CSV export and the installation|approval to install|the CSV export",
        "Gata.|documentația și instalarea|acordul pentru instalare|scriu documentația",
    })
    void anActivityOfItsOwnGoesOnBesideTheApproval(String said, String left, String needs, String can) {
        String answer = said + partial("\"remaining\":\"" + left + "\",\"needs\":\"" + (needs == null ? "" : needs) + "\",\"can\":\"" + can + "\"");
        assertEquals(Move.GO_ON, after(answer), answer);
        assertTrue(TurnOutcome.of(true, answer, null, false, false).needs() != null, "continuarea știe că lipsește un acord");
    }

    @ParameterizedTest
    @CsvSource({"claude,en", "claude,ro", "claude,contradiction", "codex,en", "codex,ro", "codex,contradiction"})
    void anApprovalAskedForDirectlyIsWaitedForByTheEngine(String agent, String how) throws Exception {
        ChatEngine e = adaptive("asks-" + agent + how);
        String answer = switch (how) {
            case "en" -> "Please approve the installation before I proceed." + partial("\"remaining\":\"Install the application\"");
            case "ro" -> "Te rog să aprobi instalarea înainte să continui." + partial("\"remaining\":\"Instalarea\"");
            default -> "Waiting for approval to install the application." + partial("\"remaining\":\"Install the application\",\"needs\":\"Explicit approval\",\"can\":\"Install the application\"");
        };
        say(agent, answer, "Done.\nAIBRAIN-STATUS: {\"status\":\"COMPLETED\"}");
        send(e, "@" + agent + " repară exportul și instalează");
        assertEquals(1, calls(agent).size());
        Assignment a = work(e, agent);
        assertEquals(0, a.continuations + a.escalations);
        assertTrue(a.open());
    }

    @ParameterizedTest
    @ValueSource(strings = {"claude", "codex"})
    void besideAnApprovalAskedInWordsOnlyTheIndependentPartIsSent(String agent) throws Exception {
        ChatEngine e = adaptive("asksand-" + agent);
        say(agent, "Please approve the installation." + partial("\"remaining\":\"unit tests, then the installation\",\"can\":\"run the unit tests\""),
            "Tests pass. Please approve the installation." + partial("\"remaining\":\"the installation\""));
        send(e, "@" + agent + " repară exportul și instalează");
        assertEquals(2, calls(agent).size());
        String prompt = calls(agent).get(1).path("stdin").asText();
        assertTrue(prompt.contains("Not approved: ") && prompt.contains("Do only this: run the unit tests"), prompt);
    }

    // ---- BUG-1432: which declaration counts ----

    private static final String LINE = "AIBRAIN-STATUS: {\"status\":\"PARTIAL\",\"remaining\":\"exportul\",\"needs\":\"\"}", TICKS = "`".repeat(3);

    private static TurnOutcome said(String text) {
        return TurnOutcome.of(true, text, null, false, false);
    }

    @Test
    void anExampleIsNotADeclarationAndStaysInTheAnswer() {
        for (String example : new String[]{
            "Example only:\n" + TICKS + "json\n" + LINE + "\n" + TICKS, "Exemplu:\n~~~\n" + LINE + "\n~~~", "Citat:\n> " + LINE, "Exemplu:\n\n    " + LINE,
            "Exemplu:\n" + TICKS + "`\n" + TICKS + "\n" + LINE + "\n" + TICKS + "`", "Exemplu neînchis:\n" + TICKS + "\n" + LINE, "Linia arată așa: " + LINE,
        }) {
            TurnOutcome o = said(example);
            assertEquals(State.UNKNOWN, o.state(), example);
            assertEquals(example, TurnOutcome.strip(example));
            assertEquals(Move.STOP, after(example));
        }
        // Beside an example the real one still counts, and only it is taken out.
        String both = "Formatul:\n" + TICKS + "\nAIBRAIN-STATUS: {\"status\":\"COMPLETED\"}\n" + TICKS + "\nMai e exportul.";
        assertEquals(State.PARTIAL, said(both + "\n" + LINE).state());
        assertEquals(both, TurnOutcome.strip(both + "\n" + LINE));
        assertEquals(Move.GO_ON, after(both + "\n" + LINE));
    }

    // Between backticks it is code, so an example, also alone on its line (independent retest).

    @Test
    void anExampleInInlineCodeIsNotADeclarationAndStaysInTheAnswer() {
        String done = "AIBRAIN-STATUS: {\"status\":\"COMPLETED\"}", ticked = "AIBRAIN-STATUS: {\"status\":\"PARTIAL\",\"remaining\":\"rulează `mvn test`\"}";
        for (String example : new String[]{
            "Documentation example only\n`" + LINE + "`", "Documentation example only\n\n`" + LINE + "`", "`" + LINE + "`", "Exemplu:\n``" + LINE + "``", "Exemplu:\n" + TICKS + LINE + TICKS, "Exemplu:\n`` " + ticked + " ``",
            "Exemplu:\n**`" + LINE + "`**", "Exemplu:\n`" + LINE + "`.", "Exemplu:\n`" + LINE + "` e formatul.", "Exemple:\n`" + LINE + "`\n`" + done + "`", "Exemplu: `\n" + LINE + "\n`",
            "Exemplu pe rânduri:\n`AIBRAIN-STATUS:\n{\"status\":\"PARTIAL\"}`", "Formatul e `" + LINE + "`, la sfârșit.",
        }) {
            assertEquals(State.UNKNOWN, said(example).state(), example);
            assertFalse(said(example).unclear(), example);
            assertEquals(example, TurnOutcome.strip(example));
            assertEquals(Move.STOP, after(example), example);
            // The real one after it counts, and only it is taken out.
            assertEquals(Move.GO_ON, after(example + "\n\n" + LINE), example);
            assertEquals(example, TurnOutcome.strip(example + "\n\n" + LINE));
            assertEquals(State.COMPLETED, said(example + "\n" + done).state(), example);
            assertEquals(example, TurnOutcome.strip(example + "\n" + done));
        }
        assertEquals(Move.STOP, after("The work is incomplete.\n" + LINE + "\n`" + LINE + "`"), "o declarație urmată de un exemplu nu încheie răspunsul");
    }

    @Test
    void backticksThatDoNotEncloseItLeaveItADeclaration() {
        String ticked = "AIBRAIN-STATUS: {\"status\":\"PARTIAL\",\"remaining\":\"rulează `mvn test`\"}";
        for (String real : new String[]{"Am reparat `Export.java`.\n" + LINE, "Gata.\n" + ticked, "Un ` rătăcit.\n" + ticked, "Un ` rătăcit.\n" + LINE, "Un ` rătăcit.\n\n" + LINE + "\n`",
            "Un \\` scris ca atare.\n" + LINE + "\n`", "Două `` și unul `.\n" + LINE, "- un ` în listă\n\n" + LINE}) {
            assertEquals(State.PARTIAL, said(real).state(), real);
            assertEquals(Move.GO_ON, after(real), real);
            assertFalse(TurnOutcome.strip(real).contains("AIBRAIN-STATUS"), real);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"claude", "codex"})
    void anInlineExampleStartsNothingAndIsShownWhole(String agent) throws Exception {
        ChatEngine e = adaptive("inline-" + agent);
        String answer = "Documentation example only\n`" + LINE + "`";
        say(agent, answer, "Done.\nAIBRAIN-STATUS: {\"status\":\"COMPLETED\"}");
        Heard h = send(e, "@" + agent + " explică formatul stării");
        assertEquals(1, calls(agent).size());
        assertEquals(answer, h.reply(agent).text());
    }

    @Test
    void declarationsThatContradictEachOtherStartNothing() {
        String waits = "AIBRAIN-STATUS: {\"status\":\"AWAITING_APPROVAL\",\"remaining\":\"instalarea\"}", done = "AIBRAIN-STATUS: {\"status\":\"COMPLETED\"}";
        assertEquals(Move.STOP, after("Aștept.\n" + waits + "\n" + LINE));
        assertEquals(Move.STOP, after("x\n" + done + "\n" + LINE));
        assertEquals(Move.STOP, after("x\nAIBRAIN-STATUS: {stricat}\n" + LINE));
        assertEquals(State.UNKNOWN, said("x\n" + LINE + "\n" + done).state(), "nici terminată nu e sigur că e");
        assertEquals(Move.GO_ON, after("x\n" + LINE + "\n" + LINE), "de două ori același lucru nu e o contradicție");
        assertEquals("x", TurnOutcome.strip("x\n" + waits + "\n" + LINE));
    }

    @Test
    void aDeclarationThatIsNotTheEndOrIsBrokenStartsNothing() {
        assertEquals(State.UNKNOWN, said(LINE + "\nȘi mai am ceva de spus.").state());
        assertEquals(Move.STOP, after(LINE + "\nImplementarea rămâne incompletă."));
        assertEquals(Move.STOP, after("Implementarea rămâne incompletă.\nAIBRAIN-STATUS: {\"status\":\"PARTIAL\""));
        assertEquals(Move.STOP, after("The work is incomplete.\nAIBRAIN-STATUS: {\"status\":\"PARTIAL\",\"status\":\"AWAITING_APPROVAL\"}"), "aceeași cheie de două ori");
        assertEquals(Move.STOP, after("The work is incomplete.\nAIBRAIN-STATUS: {\"status\":\"PARTIAL\"} {\"status\":\"BLOCKED\"}"));
        assertEquals(Move.STOP, after("The work is incomplete.\nAIBRAIN-STATUS: [\"PARTIAL\"]"));
        assertEquals(Move.STOP, after("The work is incomplete.\nAIBRAIN-STATUS:"));
        assertEquals(Move.GO_ON, after("The work is incomplete."), "fără nicio declarație rămân cuvintele");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "%s", "**%s**", "- %s", "%s\n\n", "  %s", "AIBRAIN-STATUS:\n{\"status\":\"PARTIAL\",\"remaining\":\"exportul\",\"needs\":\"\"}",
        "AIBRAIN-STATUS: {\n  \"status\": \"PARTIAL\",\n  \"remaining\": \"exportul\",\n  \"needs\": \"\"\n}\n",
    })
    void whatWasADeclarationStillIs(String form) {
        String text = "Am făcut parserul.\n" + form.replace("%s", LINE);
        assertEquals("exportul", said(text).remaining(), text);
        assertEquals(Move.GO_ON, after(text));
        assertEquals("Am făcut parserul.", TurnOutcome.strip(text));
        assertEquals(Move.GO_ON, after(text.replace("\n", "\r\n")));
        assertEquals("Am făcut parserul.", TurnOutcome.strip(text.replace("\n", "\r\n")));
    }

    @Test
    void wordsAboutTheLineAreNotTheLine() {
        for (String t : new String[]{"AIBRAIN-STATUS is taken out before you see it.", "AIBRAIN-STATUSES: {\"status\":\"PARTIAL\"}"}) {
            assertEquals(State.UNKNOWN, said(t).state());
            assertFalse(said(t).unclear());
            assertEquals(t, TurnOutcome.strip(t));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"claude", "codex"})
    void anExampleSpendsNoCallAndIsShown(String agent) throws Exception {
        ChatEngine e = adaptive("example-" + agent);
        say(agent, "Exemplu:\n" + TICKS + "\n" + LINE + "\n" + TICKS);
        Heard h = send(e, "@" + agent + " repară exportul și arată formatul");
        assertEquals(1, calls(agent).size());
        assertTrue(h.reply(agent).text().contains(LINE), h.reply(agent).text());
        say(agent, "x\nAIBRAIN-STATUS: {\"status\":\"AWAITING_APPROVAL\"}\n" + LINE);
        send(e, "@" + agent + " continuă");
        assertEquals(2, calls(agent).size());
        assertTrue(last(e).text().contains("declarat"), last(e).text());
    }

    // ---- BUG-1433: something it started still runs ----

    @ParameterizedTest
    @ValueSource(strings = {
        "\"remaining\":\"Wait, command is still running\"", "\"remaining\":\"Wait for CI result\",\"checks\":\"pending\"", "\"remaining\":\"wait for the build to finish\"",
        "\"remaining\":\"aștept rezultatul suitei\"", "\"remaining\":\"așteptarea pipeline-ului\"", "\"remaining\":\"suita încă rulează\"", "\"remaining\":\"CI in progress\"",
        "\"remaining\":\"build-ul e în curs\"", "\"remaining\":\"the test suite has not finished yet\"", "\"remaining\":\"nu știu dacă migrarea s-a terminat\"",
        "\"remaining\":\"\",\"checks\":\"pending\"", "\"remaining\":\"CI\",\"checks\":\"pending\"", "\"remaining\":\"rezultatul testelor\",\"checks\":\"pending\"",
        "\"remaining\":\"exportul\",\"running\":\"mvn verify\"", "\"remaining\":\"exportul\",\"needs\":\"\",\"running\":\"CI run 12\",\"checks\":\"none\"",
    })
    void whatStillRunsIsWaitedForWhereverItIsSaid(String fields) {
        String answer = "Am pornit." + partial(fields);
        assertTrue(said(answer).background(), fields);
        assertEquals(Move.STOP, after(answer), fields);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "Waiting for the CI result.|exportul", "Aștept rezultatul CI.|exportul", "The pipeline is in progress.|exportul", "I don't know whether the deploy finished.|exportul", "Nu știu dacă scriptul s-a încheiat.|exportul",
    })
    void alsoWhenOnlyItsWordsSayIt(String said, String left) {
        assertEquals(Move.STOP, after(said + partial("\"remaining\":\"" + left + "\"")), said);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "The suite finished, two tests failed.|repară cele două teste", "Suita a rulat și a picat.|exportul", "Nothing is still running.|exportul", "Nu mai rulează nimic.|exportul", "The tests are no longer running.|exportul",
        "Am scris coada de așteptare.|testele pentru așteptare", "Am terminat parserul.|rulează testele", "The command failed.|run the tests", "Build passed.|write the wait queue tests",
    })
    void whatHasEndedOrIsOnlyNamedIsNotWaitedFor(String said, String left) {
        assertEquals(Move.GO_ON, after(said + partial("\"remaining\":\"" + left + "\",\"needs\":\"\"")), said + " / " + left);
    }

    @Test
    void aCheckNotRunYetIsWorkLeftNotSomethingRunning() {
        assertEquals(Move.GO_ON, after("Am făcut parserul." + partial("\"remaining\":\"exportul, apoi testele\",\"checks\":\"pending\"")));
    }

    @Test
    void doneWithSomethingStillRunningIsNotDone() {
        TurnOutcome o = said("Gata.\nAIBRAIN-STATUS: {\"status\":\"COMPLETED\",\"running\":\"deploy 7\"}");
        assertEquals(State.PARTIAL, o.state());
        o = said("Trimis.\nAIBRAIN-STATUS: {\"status\":\"COMPLETED\",\"checks\":\"pending\"}");
        assertEquals(State.COMPLETED, o.state());
        assertEquals(TurnOutcome.Checks.PENDING, o.checks(), "terminat de el, dar neverificat");
    }

    // "Done", while its own words say that something it started has not ended (independent retest).

    private static String completed(String fields) {
        return "\nAIBRAIN-STATUS: {\"status\":\"COMPLETED\"" + fields + "}";
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "The build is still running.", "CI is still running.", "The migration script is still executing.", "The command is running in the background.", "Tests are currently running.",
        "The deploy is in progress.", "The pipeline has not finished yet.", "The build hasn't completed.", "It is still running.", "I am waiting for the build to finish.", "I started the full suite in the background.",
        "Build-ul încă rulează.", "CI rulează încă.", "Testele rulează acum în fundal.", "Comanda e în curs de execuție.", "Suita nu s-a terminat încă.", "Migrarea este în curs.", "Aștept să se termine build-ul.",
        "Am pornit suita în fundal.", "The code is done and the build is still running, I will report when it ends.", "Lint passed. The build is still running.", "The build is still running. The lint job passed.",
        "The first build failed. The second build is still running.", "The review is pending, but the build is still running.", "The server build is still running.",
    })
    void doneIsNotBelievedWhileItsWordsSaySomethingRuns(String said) {
        for (String fields : new String[]{"", ",\"checks\":\"pending\"", ",\"checks\":\"pass\"", ",\"running\":\"\""}) {
            String answer = said + completed(fields);
            TurnOutcome o = said(answer);
            assertEquals(State.PARTIAL, o.state(), answer);
            assertTrue(o.background(), answer);
            assertEquals(Move.STOP, after(answer), answer);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "The build finished successfully.", "Build-ul s-a terminat cu bine.", "The build is no longer running.", "The build isn't running anymore.", "Build-ul nu mai rulează.", "Nothing is still running.", "No job is in progress.", "Migrarea nu mai e în curs.",
        "The implementation is done; independent verification is still outstanding.", "Implementarea e gata, aștept verificarea independentă.", "The independent review is still in progress.", "Waiting for the reviewer.", "The independent test run is still in progress.", "Testele independente rulează încă la Codex.", "CI has yet to be configured by you.",
        "The dev server is running on port 8080.", "Serverul rulează acum pe portul 8080.", "The server is still running.", "The page shows a spinner while the build is running.", "Butonul e blocat cât timp build-ul încă rulează.",
        "The build was still running at noon, then it finished.", "The build is still running. The build finished: 12 tests passed.", "Build-ul încă rulează. Build-ul s-a încheiat cu bine.", "It is still running. It has finished now.",
        "I added the label \u201eCI is still running\u201d.", "The message says \"the build is still running\".", "All tests are running successfully.", "Testele rulează pe Java 17.", "The cron job is running every hour.", "Nu am acum o rulare în curs.", "Workerul rulează acum, testele se pot relua.", "Gata.",
    })
    void doneStaysDoneWhenNothingOfItsRuns(String said) {
        for (String fields : new String[]{"", ",\"checks\":\"pending\""}) assertEquals(State.COMPLETED, said(said + completed(fields)).state(), said + fields);
    }

    @Test
    void whatRunsMayAlsoBeSaidInWhatItNeedsAndAFailureIsStillAFailure() {
        String needs = "Gata." + completed(",\"needs\":\"the build is still running\"");
        assertEquals(State.BLOCKED, said(needs).state(), "rămâne deschisă");
        assertEquals(Move.STOP, after(needs));
        TurnOutcome failed = said("The build failed." + completed(",\"checks\":\"fail\""));
        assertEquals(State.PARTIAL, failed.state());
        assertFalse(failed.background());
        assertEquals(Move.GO_ON, after("The build failed." + completed(",\"checks\":\"fail\"")));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"claude|The build is still running.|", "codex|The build is still running.|", "claude|CI is still running.|,\"checks\":\"pending\"", "codex|CI is still running.|,\"checks\":\"pending\"",
        "claude|Build-ul încă rulează.|", "codex|Build-ul încă rulează.|"})
    void workThatStillRunsStaysOpenAndIsNotSentAgain(String agent, String said, String fields) throws Exception {
        ChatEngine e = adaptive("early-" + agent + Integer.toHexString(said.hashCode()));
        say(agent, said + completed(fields == null ? "" : fields), "The build finished successfully." + completed(""));
        send(e, "@" + agent + " repară exportul");
        assertEquals(1, calls(agent).size());
        Assignment a = work(e, agent);
        assertTrue(a.open() && a.background, a.status);
        assertEquals(0, a.continuations + a.escalations);
        assertTrue(last(e).text().contains("încă rulează"), last(e).text());
        send(e, "@" + agent + " continuă");
        assertEquals(2, calls(agent).size());
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            assertEquals(Assignment.COMPLETED, Assignment.load(s, a.id).status, "se închide când s-a terminat");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"claude", "codex"})
    void nothingIsStartedAgainWhileItRunsAndTheNextTurnKnowsWhat(String agent) throws Exception {
        ChatEngine e = adaptive("running-" + agent);
        say(agent, "Am pornit suita." + partial("\"remaining\":\"exportul\",\"running\":\"mvn verify (pid 77)\""), "ok");
        send(e, "@" + agent + " repară exportul");
        assertEquals(1, calls(agent).size());
        assertTrue(last(e).text().contains("mvn verify (pid 77)"), last(e).text());
        Assignment a = work(e, agent);
        assertTrue(a.open() && a.background && a.handover().contains("left running: mvn verify (pid 77)"), a.handover());
        e.command("/router status");
        assertEquals(1, calls(agent).size(), "nici mai târziu nu pornește singur");
        send(e, "@" + agent + " continuă");
        assertEquals(2, calls(agent).size());
        assertFalse(work(e, agent).background, "răspunsul nou nu mai lasă nimic pornit");
    }

    @ParameterizedTest
    @ValueSource(strings = {"claude", "codex"})
    void aStopEndsWorkThatWaits(String agent) throws Exception {
        ChatEngine e = adaptive("stopwait-" + agent);
        say(agent, "Am pornit CI." + partial("\"remaining\":\"Wait for CI result\",\"checks\":\"pending\""));
        send(e, "@" + agent + " repară exportul");
        e.stop();
        assertEquals(1, calls(agent).size());
        assertTrue(e.working().isEmpty());
        assertEquals(TurnOutcome.Checks.PENDING, work(e, agent).checks);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "Gata.|\"status\":\"COMPLETED\",\"needs\":\"o privire de la tine\"|COMPLETED", "Lucrarea rămâne incompletă.|\"status\":\"BLOCKED\",\"needs\":\"cheia\"|BLOCKED",
        "M-am oprit.|\"status\":\"BLOCKED\",\"remaining\":\"exportul\"|BLOCKED", "Aștept.|\"status\":\"AWAITING_APPROVAL\",\"remaining\":\"instalarea\"|AWAITING_APPROVAL",
        "Aștept.|\"status\":\"AWAITING_APPROVAL\",\"checks\":\"fail\"|AWAITING_APPROVAL", "Gata.|\"status\":\"COMPLETED\",\"checks\":\"fail\"|PARTIAL",
    })
    void aStateDeclaredClearlyIsNotReadAsAnother(String answer, String fields, State state) {
        assertEquals(state, said(answer + "\nAIBRAIN-STATUS: {" + fields + "}").state(), fields);
    }
}
