package com.aibrain.chat;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The steps a turn keeps: the first MAX_STEPS, a count of the rest, and no last note repeating the answer. */
class TurnRunTest {

    private static ChatEngine.Step s(String kind, String text) { return new ChatEngine.Step(kind, text); }

    private static TurnRun run(ChatEngine.Step... steps) {
        TurnRun r = new TurnRun();
        for (ChatEngine.Step x : steps) r.add(x);
        return r;
    }

    @Test
    void aLastNoteThatIsTheAnswersBeginningGoes() {
        TurnRun r = run(s("read", "a.txt"), s("note", "Gata: am schimbat"));
        assertEquals(List.of(s("read", "a.txt")), r.finished("Gata: am schimbat fișierul."));
        // Compared with the answer's whitespace collapsed, as steps are one line.
        r = run(s("read", "a.txt"), s("note", "Gata. Am schimbat"));
        assertEquals(List.of(s("read", "a.txt")), r.finished("  Gata.\n\n  Am   schimbat tot."));
    }

    @Test
    void aClippedNoteGoesToo() {
        TurnRun r = run(s("read", "a.txt"), s("note", "Un răspuns lung…"));
        assertEquals(List.of(s("read", "a.txt")), r.finished("Un răspuns lung care continuă mult."));
    }

    @Test
    void whatIsNotTheAnswersBeginningStays() {
        // Not a note, though the answer starts with its text.
        TurnRun r = run(s("think", "x"), s("run", "mvn test"));
        assertEquals(List.of(s("think", "x"), s("run", "mvn test")), r.finished("mvn test a trecut."));
        // A note the answer does not start with.
        r = run(s("note", "Citesc întâi"));
        assertEquals(List.of(s("note", "Citesc întâi")), r.finished("Am terminat."));
        // A note of only an ellipsis is not the answer's beginning.
        r = run(s("note", "…"));
        assertEquals(List.of(s("note", "…")), r.finished("Orice."));
        // A failed turn has no answer to compare.
        r = run(s("note", "Gata"));
        assertEquals(List.of(s("note", "Gata")), r.finished(null));
    }

    @Test
    void noStepsNothingToTrim() {
        assertEquals(List.of(), new TurnRun().finished("răspuns"));
        assertEquals(List.of(), new TurnRun().finished(null));
    }

    @Test
    void theFirstStepsAreKeptAndTheRestCounted() {
        TurnRun r = new TurnRun();
        for (int i = 0; i < ChatEngine.MAX_STEPS + 3; i++) r.add(s("read", "f" + i));
        List<ChatEngine.Step> kept = r.snapshot();
        assertEquals(ChatEngine.MAX_STEPS + 1, kept.size());
        assertEquals(s("read", "f0"), kept.get(0));
        assertEquals(s("read", "f" + (ChatEngine.MAX_STEPS - 1)), kept.get(ChatEngine.MAX_STEPS - 1));
        assertEquals(s("note", "încă 3 pași, neafișați"), kept.get(ChatEngine.MAX_STEPS));
        // The count is not the answer's beginning: it stays.
        assertEquals(kept, r.finished("Am citit tot."));
    }
}
