package com.aibrain.chat;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a turn changed in the project: its diff, kept on disk, undone alone or with every later one. */
class ChatEngineChangesTest extends ChatEngineTestBase {

    private Path turns(ChatEngine e) {
        return Path.of(env("HOME"), ".aibrain", "turns", String.valueOf(e.threadId()));
    }

    @Test
    void aTurnThatEditsAFileRecordsItsChanges() throws Exception {
        Path p = project("Schimbă");
        ChatEngine e = open(p);
        knob("MOCK_EDIT_CLAUDE", "README.md");
        ChatEngine.Entry r = send(e, "@claude adaugă").reply("claude");
        ChatEngine.Changes ch = r.changes();
        assertNotNull(ch);
        assertEquals(1, ch.files());
        assertEquals(1, ch.added());
        assertEquals(0, ch.removed());
        assertFalse(ch.overlap());
        assertFalse(ch.reverted());
        assertEquals(List.of(), ch.big());
        assertEquals(turns(e).resolve("2.diff").toString(), ch.file());
        assertTrue(Files.exists(turns(e).resolve("2.diff")));
        assertFalse(Files.exists(turns(e).resolve("2.big")));
        assertNotNull(ch.before());
        assertNotNull(ch.after());
        assertFalse(ch.before().equals(ch.after()));
        assertEquals(ch, e.entry(2).changes());               // read back the same
        String diff = e.diff(2);
        assertTrue(diff.contains("README.md"), diff);
        assertTrue(diff.contains("+claude: adaugă"), diff);
        assertEquals("proiect\nclaude: adaugă\n", read(p.resolve("README.md")));
        // A turn that changes nothing has no changes.
        noKnobs();
        assertNull(send(e, "@claude doar citește").reply("claude").changes());
        assertNull(e.entry(4).changes());
        IllegalStateException x = assertThrows(IllegalStateException.class, () -> e.diff(4));
        assertEquals("răspunsul #4 nu are modificări înregistrate", x.getMessage());
        x = assertThrows(IllegalStateException.class, () -> e.diff(1));
        assertEquals("răspunsul #1 nu are modificări înregistrate", x.getMessage());
        assertThrows(IllegalStateException.class, () -> e.revert(4));
    }

    @Test
    void aFailedTurnKeepsWhatItChanged() throws Exception {
        ChatEngine e = open(project("EșecSchimbă"));
        knob("MOCK_EDIT_CODEX", "src/A.java");
        knob("MOCK_FAIL_CODEX", "1");
        ChatEngine.Entry r = send(e, "@codex încearcă").reply("codex");
        assertFalse(r.ok());
        assertNotNull(r.changes());
        assertEquals(1, r.changes().files());
        assertTrue(e.diff(2).contains("src/A.java"));
    }

    @Test
    void twoAgentsAtOnceMarkTheirChangesAsOverlapping() throws Exception {
        Path p = project("Împreună");
        ChatEngine e = open(p);
        knob("MOCK_EDIT_CLAUDE", "a.txt");
        knob("MOCK_EDIT_CODEX", "b.txt");
        knob("MOCK_DELAY_CLAUDE", "1");
        knob("MOCK_DELAY_CODEX", "1");
        Heard h = send(e, "@both scrieți");
        assertTrue(h.reply("claude").changes().overlap());
        assertTrue(h.reply("codex").changes().overlap());
        // Each turn's diff may hold the other's file too: here both did.
        assertEquals(2, h.reply("claude").changes().files());
        ChatEngine.Entry marker = e.revert(h.reply("claude").seq());
        assertEquals("Utilizatorul a anulat modificările făcute în proiect de răspunsul #" + h.reply("claude").seq()
            + " (2 fișiere).", marker.text());
        assertFalse(Files.exists(p.resolve("a.txt")));
        assertFalse(Files.exists(p.resolve("b.txt")));
        // An agent alone in the project does not overlap.
        noKnobs();
        knob("MOCK_EDIT_CLAUDE", "c.txt");
        assertFalse(send(e, "@claude singur").reply("claude").changes().overlap());
    }

    @Test
    void aTurnOverlapsWithAnotherThreadOfTheSameFolderButNotWithATopicWorktree() throws Exception {
        Path p = plain("Fără-git");
        git(p, "init", "-q", "-b", "main");
        Files.writeString(p.resolve("x.txt"), "x\n");
        git(p, "add", "-A");
        git(p, "commit", "-qm", "x");
        ChatEngine main = open(p), main2 = open(p);
        ChatEngine topic = open(p, "separat");
        knob("MOCK_DELAY_CLAUDE", "2");
        knob("MOCK_EDIT_CLAUDE", "y.txt");
        Heard first = new Heard();
        Thread t = sendLater(main, "@claude lung", first);
        waitWorking(main, "claude");
        noKnobs();
        knob("MOCK_EDIT_CODEX", "z.txt");
        ChatEngine.Entry inTopic = send(topic, "@codex în worktree").reply("codex");
        assertFalse(inTopic.changes().overlap());            // its own folder: nothing of the other turn
        assertTrue(send(main2, "@codex în proiect").reply("codex").changes().overlap());
        t.join(30_000);
        assertTrue(first.reply("claude").changes().overlap()); // it learned of the other turn while working
    }

    @Test
    void undoingATurn() throws Exception {
        Path p = project("Anulează");
        ChatEngine e = open(p);
        knob("MOCK_EDIT_CLAUDE", "README.md");
        send(e, "@claude schimbă");
        ChatEngine.Entry marker = e.revert(2);
        assertEquals(3, marker.seq());
        assertEquals(ChatStore.SYSTEM, marker.author());
        assertEquals(ChatEngine.REVERT, marker.recipients());
        assertTrue(marker.ok());
        assertNull(marker.replyTo());
        assertEquals("Utilizatorul a anulat modificările făcute în proiect de răspunsul #2 (1 fișier).", marker.text());
        assertEquals("proiect\n", read(p.resolve("README.md")));
        assertTrue(e.entry(2).changes().reverted());
        assertEquals(marker.text(), e.entry(3).text());
        IllegalStateException x = assertThrows(IllegalStateException.class, () -> e.revert(2));
        assertEquals("modificările turului #2 au fost deja anulate", x.getMessage());
        // The agents learn of it as history.
        noKnobs();
        send(e, "@claude ce s-a întâmplat?");
        assertTrue(calls("claude").get(1).path("stdin").asText().contains("a anulat modificările"));
    }

    @Test
    void aTurnCannotBeUndoneOverLaterChanges() throws Exception {
        Path p = project("Peste");
        ChatEngine e = open(p);
        knob("MOCK_EDIT_CLAUDE", "README.md");
        send(e, "@claude schimbă");
        Files.writeString(p.resolve("README.md"), "altceva de tot\n");
        IllegalStateException x = assertThrows(IllegalStateException.class, () -> e.revert(2));
        assertFalse(x.getMessage().isBlank());
        assertEquals("altceva de tot\n", read(p.resolve("README.md")));
        assertFalse(e.entry(2).changes().reverted());
        assertEquals(2, e.count());                           // no marker
    }

    @Test
    void undoWaitsForEveryAgentOfTheProject() throws Exception {
        Path p = project("AșteaptăAnulare");
        ChatEngine e = open(p), other = open(p);
        knob("MOCK_EDIT_CLAUDE", "README.md");
        send(e, "@claude schimbă");
        noKnobs();
        knob("MOCK_DELAY_CODEX", "2");
        Thread t = sendLater(other, "@codex lucrez", new Heard());
        waitWorking(other, "codex");
        ChatEngine.BusyException b = assertThrows(ChatEngine.BusyException.class, () -> e.revert(2));
        assertEquals("Așteaptă să termine agenții (de pe toate firele proiectului) înainte de a anula modificări.",
            b.getMessage());
        b = assertThrows(ChatEngine.BusyException.class, () -> e.rewind(1));
        assertEquals("Așteaptă să termine agenții (de pe toate firele proiectului) înainte de a reveni.", b.getMessage());
        t.join(30_000);
        assertEquals(5, e.revert(2).seq());
    }

    @Test
    void rewindUndoesEveryLaterTurnNewestFirst() throws Exception {
        Path p = project("Înapoi");
        ChatEngine e = open(p);
        knob("MOCK_EDIT_CLAUDE", "README.md");
        send(e, "@claude unu");      // #1, #2
        send(e, "@claude doi");      // #3, #4
        send(e, "@claude trei");     // #5, #6
        assertEquals("proiect\nclaude: unu\nclaude: doi\nclaude: trei\n", read(p.resolve("README.md")));
        ChatEngine.Rewind r = e.rewind(3);
        assertEquals(List.of(4, 6), r.reverted());
        assertEquals(7, r.marker().seq());
        assertEquals(ChatEngine.REVERT, r.marker().recipients());
        assertEquals("Utilizatorul a revenit la starea proiectului de dinainte de #3: a anulat, de la cel mai nou, "
            + "modificările răspunsurilor #4, #6.", r.marker().text());
        assertEquals("proiect\nclaude: unu\n", read(p.resolve("README.md")));
        assertFalse(e.entry(2).changes().reverted());
        assertTrue(e.entry(4).changes().reverted());
        assertTrue(e.entry(6).changes().reverted());
        // Again: nothing left after #3; turns already undone are skipped.
        IllegalStateException x = assertThrows(IllegalStateException.class, () -> e.rewind(3));
        assertEquals("nicio modificare de anulat după #3", x.getMessage());
        r = e.rewind(1);
        assertEquals(List.of(2), r.reverted());
        assertEquals("proiect\n", read(p.resolve("README.md")));
        x = assertThrows(IllegalStateException.class, () -> e.rewind(100));
        assertEquals("nicio modificare de anulat după #100", x.getMessage());
    }

    @Test
    void rewindIsAllOrNothing() throws Exception {
        Path p = project("Tot");
        ChatEngine e = open(p);
        knob("MOCK_EDIT_CLAUDE", "a.txt");
        send(e, "@claude a");        // #2 makes a.txt
        noKnobs();
        knob("MOCK_EDIT_CLAUDE", "b.txt");
        send(e, "@claude b");        // #4 makes b.txt
        Files.writeString(p.resolve("a.txt"), "schimbat de mână\n");
        IllegalStateException x = assertThrows(IllegalStateException.class, () -> e.rewind(1));
        assertTrue(x.getMessage().startsWith("nu pot anula modificările răspunsului #2: "), x.getMessage());
        assertTrue(x.getMessage().endsWith("\nCele anulate deja au fost puse la loc; proiectul a rămas cum era."), x.getMessage());
        assertEquals("claude: b\n", read(p.resolve("b.txt")));   // #4 was undone, then put back
        assertEquals("schimbat de mână\n", read(p.resolve("a.txt")));
        assertFalse(e.entry(4).changes().reverted());
        assertEquals(4, e.count());
        // When the newest one is the one that cannot be undone, nothing was undone before it.
        Files.writeString(p.resolve("b.txt"), "și ăsta\n");
        x = assertThrows(IllegalStateException.class, () -> e.rewind(3));
        assertTrue(x.getMessage().startsWith("nu pot anula modificările răspunsului #4: "), x.getMessage());
        assertFalse(x.getMessage().contains("puse la loc"), x.getMessage());
    }

    @Test
    void bigFilesAreLeftOutAndNamed() throws Exception {
        Path p = project("Mare");
        ChatEngine e = open(p);
        knob("MOCK_DELAY_CLAUDE", "2");
        knob("MOCK_EDIT_CLAUDE", "README.md");
        Heard h = new Heard();
        Thread t = sendLater(e, "@claude fă un fișier mare", h);
        waitWorking(e, "claude");
        Files.write(p.resolve("mare.bin"), new byte[10_000]);    // above AIBRAIN_TURN_MAX_FILE (4096)
        t.join(30_000);
        ChatEngine.Changes ch = h.reply("claude").changes();
        assertEquals(List.of("mare.bin"), ch.big());
        assertEquals(1, ch.files());                               // README only
        assertEquals("mare.bin\n", read(turns(e).resolve("2.big")));
        assertEquals(List.of("mare.bin"), e.entry(2).changes().big());
        assertFalse(e.diff(2).contains("mare.bin"));
        ChatEngine.Entry m = e.revert(2);
        assertEquals("Utilizatorul a anulat modificările făcute în proiect de răspunsul #2 (1 fișier); fișierele mari, "
            + "neincluse în diff, au rămas: mare.bin.", m.text());
        assertTrue(Files.exists(p.resolve("mare.bin")));
    }

    @Test
    void aTurnThatOnlyMadeABigFileCanBeRewound() throws Exception {
        Path p = project("DoarMare");
        ChatEngine e = open(p);
        knob("MOCK_DELAY_CLAUDE", "2");
        Heard h = new Heard();
        Thread t = sendLater(e, "@claude doar mare", h);
        waitWorking(e, "claude");
        Files.write(p.resolve("mare.bin"), new byte[10_000]);
        t.join(30_000);
        ChatEngine.Changes ch = h.reply("claude").changes();
        assertNotNull(ch);
        assertEquals(0, ch.files());
        assertEquals(List.of("mare.bin"), ch.big());
        ChatEngine.Rewind r = e.rewind(1);
        assertEquals(List.of(2), r.reverted());
        assertEquals("Utilizatorul a revenit la starea proiectului de dinainte de #1: a anulat, de la cel mai nou, "
            + "modificările răspunsurilor #2; fișierele mari, neincluse în diff, au rămas: mare.bin.", r.marker().text());
        assertTrue(Files.exists(p.resolve("mare.bin")));
    }

    @Test
    void aMissingSavedDiffComesFromGitUntilItsObjectsAreGone() throws Exception {
        Path p = project("FărăFișier");
        ChatEngine e = open(p);
        knob("MOCK_EDIT_CLAUDE", "README.md");
        send(e, "@claude schimbă");
        String saved = e.diff(2);
        Files.delete(turns(e).resolve("2.diff"));
        assertNull(e.entry(2).changes().file());
        assertEquals(saved, e.diff(2));                        // the same diff, from git
        // The snapshot's tree gone from git (as after a gc, years later).
        String after = e.entry(2).changes().after();
        Files.delete(p.resolve(".git/aibrain-objects").resolve(after.substring(0, 2)).resolve(after.substring(2)));
        IllegalStateException x = assertThrows(IllegalStateException.class, () -> e.diff(2));
        assertEquals("diff-ul turului #2 nu mai există (păstrat 90 de zile)", x.getMessage());
        assertThrows(IllegalStateException.class, () -> e.revert(2));
        x = assertThrows(IllegalStateException.class, () -> e.rewind(1));
        assertEquals("diff-ul turului #2 nu mai există (păstrat 90 de zile)", x.getMessage());
        assertEquals("proiect\nclaude: schimbă\n", read(p.resolve("README.md")));   // nothing was touched
    }

    @Test
    void anOldFileUnderTheSameNameIsNotKept() throws Exception {
        Path p = project("Vechi");
        ChatEngine e = open(p);
        Files.createDirectories(turns(e));
        Files.writeString(turns(e).resolve("2.big"), "nu-i al lui\n");
        knob("MOCK_EDIT_CLAUDE", "README.md");
        send(e, "@claude schimbă");
        assertFalse(Files.exists(turns(e).resolve("2.big")));
        assertEquals(List.of(), e.entry(2).changes().big());
    }

    @Test
    void outsideGitNothingIsRecorded() throws Exception {
        Path d = plain("Nimic");
        ChatEngine e = open(d);
        knob("MOCK_EDIT_CLAUDE", "x.txt");
        ChatEngine.Entry r = send(e, "@claude scrie").reply("claude");
        assertTrue(r.ok());
        assertNull(r.changes());
        assertTrue(Files.exists(d.resolve("x.txt")));
    }

    @Test
    void savedDiffsOlderThan90DaysAreDropped() throws Exception {
        open(project("Curățenie"));
        Path old = Path.of(env("HOME"), ".aibrain", "turns", "999999");
        waitFor(() -> !Files.exists(old.resolve("1.diff")), 10, "diff-ul vechi șters");
        assertTrue(Files.exists(old.resolve("3.diff")));
    }

    @Test
    void aBigFileThatWasThereBeforeIsNotTheTurns() throws Exception {
        Path p = project("MareDinainte");
        Files.write(p.resolve("mare.bin"), new byte[10_000]);
        ChatEngine e = open(p);
        knob("MOCK_EDIT_CLAUDE", "README.md");
        ChatEngine.Changes ch = send(e, "@claude schimbă").reply("claude").changes();
        assertEquals(List.of(), ch.big());
        // Changed by the turn, it is.
        noKnobs();
        knob("MOCK_DELAY_CLAUDE", "2");
        Heard h = new Heard();
        Thread t = sendLater(e, "@claude schimbă-l", h);
        waitWorking(e, "claude");
        Files.write(p.resolve("mare.bin"), new byte[10_001]);
        t.join(30_000);
        assertEquals(List.of("mare.bin"), h.reply("claude").changes().big());
        assertEquals(0, h.reply("claude").changes().files());
    }

    @Test
    void blankLinesOfTheBigListAreIgnored() throws Exception {
        Path p = project("Linii");
        ChatEngine e = open(p);
        knob("MOCK_EDIT_CLAUDE", "README.md");
        send(e, "@claude schimbă");
        Files.writeString(turns(e).resolve("2.big"), "\n a.bin\n\n   \nb.bin\n");
        assertEquals(List.of(" a.bin", "b.bin"), e.entry(2).changes().big());
    }

    @Test
    void aHugeDiffIsNotSavedButStillShownAndUndone() throws Exception {
        Path p = project("Uriaș");
        ChatEngine e = open(p);
        knob("MOCK_DELAY_CLAUDE", "2");
        Heard h = new Heard();
        Thread t = sendLater(e, "@claude scrie mult", h);
        waitWorking(e, "claude");
        String line = "x".repeat(99) + "\n";
        String body = line.repeat(40);                          // 4000 bytes: under the big-file limit
        Files.createDirectories(p.resolve("multe"));
        for (int i = 0; i < 5200; i++) Files.writeString(p.resolve("multe/f" + i + ".txt"), body);
        t.join(60_000);
        ChatEngine.Changes ch = h.reply("claude").changes();
        assertEquals(5200, ch.files());
        assertNull(ch.file());
        assertFalse(Files.exists(turns(e).resolve("2.diff")));
        String d = e.diff(2);
        assertTrue(d.startsWith("diff --git a/multe/f0.txt b/multe/f0.txt"), d.substring(0, 100));   // from git
        assertTrue(d.length() > 400_000 && d.length() < 401_000, "afișat tăiat: " + d.length());
        e.revert(2);
        assertFalse(Files.exists(p.resolve("multe/f0.txt")));
    }
}
