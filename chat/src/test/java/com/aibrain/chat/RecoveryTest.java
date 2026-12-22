package com.aibrain.chat;

import com.aibrain.chat.Recovery.Move;
import com.aibrain.chat.TurnOutcome.Checks;
import com.aibrain.chat.TurnOutcome.Ending;
import com.aibrain.chat.TurnOutcome.State;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** How a turn's end is told apart from the state of the work, and when the work goes on by itself. */
class RecoveryTest {

    private static String status(String s, String more) {
        return "\nAIBRAIN-STATUS: {\"status\":\"" + s + "\"" + more + "}";
    }

    private static TurnOutcome said(String text) {
        return TurnOutcome.of(true, text, null, false, false);
    }

    @Test
    void aReviewThatFindsWorkUnfinishedIsItselfFinished() {
        String verdict = "Verdict: FAIL. BUG-30 nu este remediat, implementarea rămâne incompletă.";
        assertEquals(State.COMPLETED, TurnOutcome.of(true, verdict + status("COMPLETED", ""), null, false, false, true).state());
        assertEquals(State.UNKNOWN, TurnOutcome.of(true, verdict, null, false, false, true).state());
        assertEquals(State.PARTIAL, TurnOutcome.of(true, "Am verificat jumătate." + status("PARTIAL", ",\"remaining\":\"restul\""), null, false, false, true).state());
    }

    // ---- the CLI's side ----

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "oprit de utilizator|CANCELLED|CANCELLED", "timeout după 60 s|TIMEOUT|UNKNOWN", "You've hit your usage limit|PROVIDER_LIMIT|BLOCKED",
        "429 Too Many Requests|PROVIDER_LIMIT|BLOCKED", "stream disconnected before completion|NETWORK|UNKNOWN", "exit 1: ceva|ERROR|FAILED",
    })
    void theWaysATurnBreaksAreKeptApart(String error, Ending ending, State state) {
        TurnOutcome o = TurnOutcome.of(false, null, error, false, false);
        assertEquals(ending, o.ending());
        assertEquals(state, o.state());
    }

    @Test
    void anEmptyAnswerSaysNothingOfTheWork() {
        TurnOutcome o = said(Agents.EMPTY);
        assertEquals(Ending.EMPTY, o.ending());
        assertEquals(State.UNKNOWN, o.state());
    }

    // ---- the work's side ----

    @ParameterizedTest
    @ValueSource(strings = {
        "Am reparat parserul. Remedierea BUG-10 rămâne incompletă: lipsește partea de export.",
        "Implementarea este încă incompletă.", "Nu am terminat toate punctele cerute.", "Am finalizat doar primele două defecte.",
        "The implementation is not yet complete.", "I did not finish the export.", "Lucrarea nu este gata.",
        "**TASK-10–12 rămân incomplete.** Am verificat HEAD.", "TASK-10 rămâne **incomplet**.", "**BUG-30 și BUG-31 nu sunt remediate.**", "Investigația BUG-11 rămâne incompletă.",
        "Sarcina rămâne neterminată din cauza limitei de execuție a acestui tur.",
    })
    void anAnswerThatSaysTheWorkIsIncompleteIsPartial(String text) {
        TurnOutcome o = said(text);
        assertEquals(Ending.FINAL_ANSWER, o.ending(), "procesul s-a încheiat normal");
        assertEquals(State.PARTIAL, o.state(), text);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Gata.", "Am verificat: cauza e în parser, linia 12.", "Fișierul are 40 de linii.", "Butonul nu este gata de producție? Ba da.", ""})
    void withoutEvidenceItIsUnknownNotPartial(String text) {
        assertEquals(State.UNKNOWN, said(text).state(), text);
    }

    @Test
    void theDeclaredStateIsCheckedAgainstTheAnswer() {
        assertEquals(State.COMPLETED, said("Cauza e în parser." + status("COMPLETED", ",\"checks\":\"none\"")).state(), "o investigație se încheie fără cod");
        assertEquals(State.PARTIAL, said("Remedierea rămâne incompletă." + status("COMPLETED", "")).state());
        assertEquals(State.PARTIAL, said("Gata." + status("COMPLETED", ",\"remaining\":\"exportul\"")).state());
        assertEquals(State.PARTIAL, said("Gata." + status("COMPLETED", ",\"checks\":\"fail\"")).state());
        TurnOutcome blocked = said("Lipsește grantul de instalare." + status("AWAITING_APPROVAL", ",\"needs\":\"aprobă grantul de instalare\""));
        assertEquals(State.AWAITING_APPROVAL, blocked.state());
        assertEquals("aprobă grantul de instalare", blocked.needs());
        assertEquals(State.UNKNOWN, said("Gata." + status("CEVA", "")).state());
        assertEquals(State.UNKNOWN, said("Gata." + status("FAILED", "")).state(), "un tur încheiat normal nu își declară singur eșecul");
        assertEquals(State.UNKNOWN, said("Gata.\nAIBRAIN-STATUS: {stricat").state());
        assertEquals(Checks.PENDING, said("Gata." + status("COMPLETED", ",\"checks\":\"pending\"")).checks());
        assertEquals(Checks.PENDING, TurnOutcome.of(true, "Gata." + status("COMPLETED", ",\"checks\":\"pass\""), null, false, true).checks(), "verificarea proiectului abia urmează");
        assertEquals(State.AWAITING_APPROVAL, TurnOutcome.of(true, "Planul." + status("COMPLETED", ""), null, true, false).state());
        assertEquals(State.AWAITING_APPROVAL, said("Implementarea rămâne incompletă: aștept aprobarea ta pentru instalare.").state());
    }

    @Test
    void theLineForAibrainIsNotShown() {
        assertEquals("Gata.", TurnOutcome.strip("Gata." + status("COMPLETED", "")));
        assertEquals("Gata.", TurnOutcome.strip("Gata.\n\n**AIBRAIN-STATUS: {\"status\":\"COMPLETED\"}**\n"));
        assertEquals("fără linie", TurnOutcome.strip("fără linie"));
        assertNull(TurnOutcome.strip(null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"am atins limita de execuție a acestui tur", "din cauza limitei de timp", "I hit the execution limit", "ran out of context", "session limit reached"})
    void aLimitTheAgentNamesIsOnlyAClaim(String text) {
        TurnOutcome o = said("Implementarea rămâne incompletă, " + text + ".");
        assertTrue(o.limitClaimed(), text);
        assertEquals(Ending.FINAL_ANSWER, o.ending());
        assertEquals(State.PARTIAL, o.state());
    }

    @Test
    void anOrdinaryLimitIsNotOne() {
        for (String t : new String[]{"am pus o limită de 5 rânduri", "limita de caractere a câmpului", "speed limit"}) assertFalse(TurnOutcome.claimsLimit(t), t);
    }

    // ---- going on ----

    private static final Recovery.Limits LIMITS = new Recovery.Limits(3, 1000);

    private static Assignment partial() {
        Assignment a = new Assignment();
        a.ended(new TurnOutcome(Ending.FINAL_ANSWER, State.PARTIAL, "exportul", null, Checks.NONE, false, false), "am făcut parserul", 2, 100L);
        return a;
    }

    private static Move move(Assignment a) {
        return Recovery.next(a, LIMITS, null, true, false).move();
    }

    @Test
    void aFirstPartialWithProgressGoesOnOnTheSameModel() {
        Assignment a = partial();
        assertEquals(0, a.stalled);
        assertEquals(Move.GO_ON, move(a));
    }

    @Test
    void theSameAnswerAgainIsNotProgress() {
        Assignment a = partial();
        TurnOutcome same = new TurnOutcome(Ending.FINAL_ANSWER, State.PARTIAL, "exportul", null, Checks.NONE, false, false);
        a.ended(same, "am făcut  parserul", 2, 100L);
        assertEquals(1, a.stalled, "același răspuns, chiar cu fișiere atinse");
        assertEquals(Move.GO_ON, move(a));
        a.ended(same, "alt text", 0, 100L);
        assertEquals(2, a.stalled, "nimic schimbat, același rest");
        assertEquals(Move.ESCALATE, move(a));
        assertEquals(Move.STOP, Recovery.next(a, LIMITS, null, false, false).move(), "deja pe modelul tău: nu se urcă singur mai sus");
        a.prefer(new Router.Step("opus", "high", false, false), false, ModelRequest.Scope.ASSIGNMENT);
        Recovery.Next kept = Recovery.next(a, LIMITS, null, true, false);
        assertEquals(Move.STOP, kept.move());
        assertTrue(kept.reason().contains("Recomand"), kept.reason());
        a.ended(same, "încă un text", 1, 100L);
        assertEquals(0, a.stalled, "un fișier schimbat e progres");
    }

    @Test
    void theNumberTheBudgetAndTheQuotaBoundIt() {
        Assignment a = partial();
        a.continuations = 2;
        assertEquals(Move.GO_ON, move(a));
        a.continuations = 3;
        assertEquals(Move.STOP, move(a));
        a.continuations = 0;
        a.tokens = 1000;
        assertEquals(Move.STOP, move(a));
        a.tokens = 999;
        assertEquals(Move.GO_ON, Recovery.next(a, LIMITS, 94.9, true, false).move());
        assertEquals(Move.STOP, Recovery.next(a, LIMITS, 95.0, true, false).move());
        assertEquals(Move.STOP, Recovery.next(a, LIMITS, null, true, true).move(), "o comandă fără întoarcere nu se repetă singură");
        assertEquals(Move.STOP, Recovery.next(a, new Recovery.Limits(0, 1000), null, true, false).move());
        assertNull(Recovery.next(a, new Recovery.Limits(0, 1000), null, true, false).reason(), "oprit de utilizator: nu mai explică");
    }

    @ParameterizedTest
    @EnumSource(value = State.class, names = "PARTIAL", mode = EnumSource.Mode.EXCLUDE)
    void onlyPartialGoesOn(State state) {
        Assignment a = partial();
        a.outcome = state;
        Recovery.Next n = Recovery.next(a, LIMITS, null, true, false);
        assertEquals(Move.STOP, n.move());
        assertEquals(state == State.BLOCKED || state == State.AWAITING_APPROVAL, n.reason() != null, "un blocaj spune ce îi trebuie; restul tac");
    }

    @Test
    void aCommandLeftRunningIsWaitedForNotStartedAgain() {
        Assignment a = new Assignment();
        TurnOutcome o = said("Suita rulează încă în fundal; implementarea rămâne incompletă.");
        assertTrue(o.background());
        a.ended(o, "x", 1, 1L);
        Recovery.Next n = Recovery.next(a, LIMITS, null, true, false);
        assertEquals(Move.STOP, n.move());
        assertTrue(n.reason().contains("încă rulează"), n.reason());
        assertTrue(a.handover().contains("left a command running"), a.handover());
        assertFalse(said("Suita a rulat; implementarea rămâne incompletă.").background());
    }

    @Test
    void aStoppedWorkNeverGoesOn() {
        Assignment a = partial();
        a.status = Assignment.CANCELLED;
        assertEquals(Move.STOP, move(a));
        a.status = Assignment.ACTIVE;
        a.ending = Ending.TIMEOUT;
        assertEquals(Move.STOP, move(a));
    }

    @Test
    void destructiveCommandsAreSeenInTheSteps() {
        for (String c : new String[]{"rm -rf build", "git push --force origin x", "git reset --hard", "sqlite3 a.db 'DROP TABLE x'", "virsh undefine vm1", "git push -f"})
            assertTrue(Recovery.destructive(List.of(new ChatEngine.Step("run", c))), c);
        for (String c : new String[]{"mvn test", "git push origin x", "rm fisier.txt", "ls"})
            assertFalse(Recovery.destructive(List.of(new ChatEngine.Step("run", c))), c);
        assertFalse(Recovery.destructive(List.of(new ChatEngine.Step("note", "nu rula rm -rf"))));
    }

    @Test
    void whatIsNotMeasuredIsCountedApart() {
        Assignment a = partial();
        a.ended(said("Gata." + status("COMPLETED", "")), "Gata.", null, null);
        assertEquals(100, a.tokens);
        assertEquals(1, a.unmeasured);
        assertEquals(Assignment.COMPLETED, a.status);
        assertNotNull(a.line());
    }

    // ---- what ran ----

    @Test
    void withoutEvidenceTheModelIsUnverified() {
        Router.Step sol = new Router.Step("gpt-6.2-sol", "high", false, false), opus = new Router.Step("opus", "high", false, false);
        assertEquals("MATCH", Execution.verdict(sol, true, null, null, new Execution.Seen("gpt-6.2-sol", "high")));
        assertEquals("MISMATCH", Execution.verdict(sol, true, null, null, new Execution.Seen("gpt-6.2-sol", "medium")));
        assertEquals("MISMATCH", Execution.verdict(sol, true, null, null, new Execution.Seen("gpt-6.1-terra", null)));
        assertEquals("UNVERIFIED", Execution.verdict(sol, true, null, null, new Execution.Seen("gpt-6.2-sol", null)));
        assertEquals("UNVERIFIED", Execution.verdict(sol, true, null, null, new Execution.Seen(null, null)));
        assertEquals("UNVERIFIED", Execution.verdict(sol, true, null, null, null));
        assertEquals("MATCH", Execution.verdict(opus, true, null, null, new Execution.Seen("claude-opus-5-5", "high")));
        assertEquals("MISMATCH", Execution.verdict(opus, true, null, null, new Execution.Seen("claude-haiku-5-5", "high")));
        assertEquals("MISMATCH", Execution.verdict(new Router.Step("claude-opus-4-1", "high", false, false), true, null, null, new Execution.Seen("claude-opus-5-5", "high")));
        assertEquals("UNVERIFIED", Execution.verdict(null, false, null, null, new Execution.Seen("claude-opus-5-5", "high")), "configurația nu spune nimic");
        assertEquals("MATCH", Execution.verdict(null, false, "opus", null, new Execution.Seen("claude-opus-5-5", "medium")));
    }

    // ---- at the edges ----

    @Test
    void whatIsMissingIsAlwaysNamed() {
        Assignment a = partial();
        a.outcome = State.BLOCKED;
        assertTrue(Recovery.next(a, LIMITS, null, true, false).reason().contains("e blocată; agentul nu a spus exact"));
        a.outcome = State.AWAITING_APPROVAL;
        a.needs = "acordul pentru instalare";
        String said = Recovery.next(a, LIMITS, null, true, false).reason();
        assertTrue(said.contains("așteaptă acordul tău: acordul pentru instalare"), said);
        a = partial();
        assertTrue(Recovery.next(a, LIMITS, null, true, false).reason().contains("a înaintat"));
        a.stalled = 1;
        assertTrue(Recovery.next(a, LIMITS, null, true, false).reason().contains("nimic nou"));
        a.continuations = 3;
        assertTrue(Recovery.next(a, LIMITS, null, true, false).reason().contains("Rămâne: exportul"));
        a.remaining = null;
        assertFalse(Recovery.next(a, LIMITS, null, true, false).reason().contains("Rămâne"));
        assertEquals("așteaptă resetarea limitei de utilizare a providerului", TurnOutcome.of(false, null, "usage limit", false, false).needs());
        assertNull(TurnOutcome.of(false, null, "exit 1", false, false).needs());
        assertFalse(TurnOutcome.claimsLimit(null));
    }

    @Test
    void anApprovalNamedInPassingIsNotABlocker() {
        assertEquals(State.UNKNOWN, said("Funcția cere permisiunea la pornire.").state());
        assertEquals(State.COMPLETED, said("Lipsește aprobarea în listă, am adăugat-o. Implementarea era cerută." + status("COMPLETED", "")).state());
        assertEquals(State.PARTIAL, said("Implementarea rămâne incompletă, necesită aprobare la final." + status("PARTIAL", "")).state(), "ce a declarat el rămâne");
        assertEquals(State.UNKNOWN, said("Oprit." + status("CANCELLED", "")).state());
        assertEquals(State.COMPLETED, said("Gata." + status("COMPLETED", ",\"remaining\":\"-\"")).state());
        assertEquals(State.PARTIAL, said("x" + status("COMPLETED", "") + status("PARTIAL", "")).state(), "ultima linie contează");
        String longest = said("x" + status("PARTIAL", ",\"remaining\":\"" + "a".repeat(400) + "\"")).remaining();
        assertEquals(300, longest.length());
        assertEquals("a".repeat(300), said("x" + status("PARTIAL", ",\"remaining\":\"" + "a".repeat(300) + "\"")).remaining());
    }

    @Test
    void progressIsAFileOrLessLeftWithAnotherAnswer() {
        Assignment a = partial();
        assertEquals(1, a.turns);
        TurnOutcome less = new TurnOutcome(Ending.FINAL_ANSWER, State.PARTIAL, "doar testele", null, Checks.NONE, false, false);
        a.ended(less, "am făcut exportul", 0, 1L);
        assertEquals(0, a.stalled, "a rămas mai puțin");
        a.ended(new TurnOutcome(Ending.FINAL_ANSWER, State.PARTIAL, null, null, Checks.NONE, false, false), "altceva", 0, 1L);
        assertEquals(1, a.stalled);
        a.ended(new TurnOutcome(Ending.FINAL_ANSWER, State.PARTIAL, null, null, Checks.NONE, false, false), null, null, 1L);
        assertEquals(2, a.stalled);
        a.ended(new TurnOutcome(Ending.FINAL_ANSWER, State.UNKNOWN, null, null, Checks.NONE, false, false), "Nimic", 0, 1L);
        assertEquals(0, a.stalled);
        assertEquals(5, a.turns);
    }

    @Test
    void aCheckStillDueIsNotForgotten() {
        Assignment a = new Assignment();
        a.ended(new TurnOutcome(Ending.FINAL_ANSWER, State.PARTIAL, "x", null, Checks.PENDING, false, false), "1", 1, 1L);
        a.ended(new TurnOutcome(Ending.FINAL_ANSWER, State.PARTIAL, "x", null, Checks.NONE, false, false), "2", 1, 1L);
        assertEquals(Checks.PENDING, a.checks);
        a.ended(new TurnOutcome(Ending.FINAL_ANSWER, State.PARTIAL, "x", null, Checks.PASS, false, false), "3", 1, 1L);
        assertEquals(Checks.PASS, a.checks);
        a.ended(new TurnOutcome(Ending.FINAL_ANSWER, State.PARTIAL, "x", null, Checks.NONE, false, false), "4", 1, 1L);
        assertEquals(Checks.NONE, a.checks, "o trecere veche nu ține pentru ce s-a schimbat după ea");
    }

    @Test
    void theHandoverSaysOnlyWhatIsKnown() {
        Assignment a = new Assignment();
        a.objective = "repară exportul";
        String bare = a.handover();
        for (String no : new String[]{"DevTrack task", "left, as", "needs:", "Checks:", "execution limit", "still", "The user chose"}) assertFalse(bare.contains(no), no + "\n" + bare);
        a.task = "TASK-1";
        a.remaining = "testele";
        a.needs = "cheia";
        a.checks = Checks.PASS;
        a.limitClaimed = true;
        a.prefer(new Router.Step("opus", "high", false, false), false, ModelRequest.Scope.ASSIGNMENT);
        String full = a.handover();
        for (String yes : new String[]{"DevTrack task: TASK-1", "left, as the agent said: testele", "needs: cheia", "Checks: PASS", "execution limit", "opus high"}) assertTrue(full.contains(yes), yes + "\n" + full);
        assertFalse(full.contains("PASS (still"), full);
        a.prefer(null, true, ModelRequest.Scope.SESSION);
        assertTrue(a.preferred() && a.preference() == null && a.handover().contains("their own configuration"), a.handover());
        assertEquals(ModelRequest.Scope.SESSION, a.scope);
        a.prefer(null, false, ModelRequest.Scope.SESSION);
        assertFalse(a.preferred());
        assertNull(a.scope);
    }

    @Test
    void theFlagsAreTheProvidersOwn() {
        assertEquals(List.of("--model", "opus", "--effort", "high"), Execution.flags("claude", new Router.Step("opus", "high", false, false)));
        assertTrue(Execution.flags("codex", new Router.Step("gpt-6.2-sol", "high", false, false)).contains("model_reasoning_effort=\"high\""));
        assertEquals("MATCH", Execution.verdict(new Router.Step("opus", "high", false, false), true, null, null, new Execution.Seen("opus", "high")));
        assertEquals("MISMATCH", Execution.verdict(new Router.Step("opus", "high", false, false), true, null, null, new Execution.Seen("claude-opusx", "high")));
    }
}
