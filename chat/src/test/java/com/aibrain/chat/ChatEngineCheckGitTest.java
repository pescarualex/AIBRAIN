package com.aibrain.chat;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** /check and !command in a thread, and the git of a topic thread (commit, update, merge). */
class ChatEngineCheckGitTest extends ChatEngineTestBase {

    private static List<ChatEngine.Entry> checks(ChatEngine e) throws Exception {
        return e.after(0).stream().filter(x -> ChatEngine.CHECK.equals(x.recipients())).toList();
    }

    // ---------------------------------------------------------------- /check

    @Test
    void settingShowingAndRemovingTheCheck() throws Exception {
        Path p = project("Verif");
        ChatEngine e = open(p), other = open(p, "alt fir");
        assertNull(e.checkCommand());
        ChatEngine.Entry s = e.command("/check");
        assertEquals("Nicio verificare după tururi. Setează una cu /check <comandă>, de exemplu /check ./gradlew test.", s.text());
        assertEquals(1, s.seq());
        assertEquals(ChatStore.SYSTEM, s.author());
        assertEquals(ChatEngine.SETTING, s.recipients());
        assertTrue(s.ok());
        assertNull(s.replyTo());
        assertNull(s.note());
        s = e.command("  /check   ./gradlew test  ");
        assertEquals("Verificarea după tururi: ./gradlew test. Rulează în folderul firului după fiecare tur care schimbă "
            + "fișiere (pentru tot proiectul); /check off o oprește.", s.text());
        assertEquals("./gradlew test", e.checkCommand());
        assertEquals("./gradlew test", other.checkCommand());          // for the whole project
        assertEquals("Verificarea după tururi: ./gradlew test. Rulează în folderul firului după fiecare tur care schimbă "
            + "fișiere; /check off o oprește.", other.command("/check").text());
        s = e.command("/check off");
        assertEquals("Verificarea după tururi e oprită.", s.text());
        assertNull(e.checkCommand());
        assertEquals(3, e.count());
        assertEquals(s.text(), e.entry(3).text());
        assertEquals(ChatEngine.SETTING, e.entry(3).recipients());
        // Another project has its own.
        assertNull(open(project("Altul")).checkCommand());
    }

    @Test
    void notACommand() throws Exception {
        ChatEngine e = open(project("NuE"));
        IllegalArgumentException x = assertThrows(IllegalArgumentException.class, () -> e.command("@claude x"));
        assertEquals("nu e o comandă: @claude x", x.getMessage());
        x = assertThrows(IllegalArgumentException.class, () -> e.command("/checkx"));
        assertEquals("nu e o comandă: /checkx", x.getMessage());
        x = assertThrows(IllegalArgumentException.class, () -> e.command("  !  "));
        assertEquals("Scrie comanda după !, de exemplu !git status.", x.getMessage());
        assertEquals(0, e.count());
    }

    @Test
    void aCommandRunsInTheThreadFolderAndShowsItsOutput() throws Exception {
        Path p = project("Comandă");
        ChatEngine e = open(p);
        assertNull(e.command("!pwd; echo gata"));
        e.awaitChecks();
        List<ChatEngine.Entry> c = checks(e);
        assertEquals(1, c.size());
        String t = c.get(0).text();
        assertTrue(t.startsWith("Comanda pwd; echo gata: ✅ cod 0 · 0 s · ieșirea: "), t);
        assertTrue(t.contains(Path.of(env("HOME"), ".aibrain", "turns", String.valueOf(e.threadId())) + "/cmd-"), t);
        assertTrue(t.endsWith(".check\n" + p + "\ngata"), t);   // a command always shows its output
        assertEquals(ChatStore.SYSTEM, c.get(0).author());
        assertTrue(c.get(0).ok());
        String out = t.substring(t.indexOf("ieșirea: ") + 9, t.indexOf('\n'));
        assertTrue(read(Path.of(out)).contains("gata"));
        // A failing command says so.
        e.command("!echo rău; exit 3");
        e.awaitChecks();
        t = checks(e).get(1).text();
        assertTrue(t.startsWith("Comanda echo rău; exit 3: ❌ eșuată (cod 3) · "), t);
        assertTrue(t.endsWith("\nrău"), t);
        // Two at once get distinct output files.
        e.command("!echo a");
        e.command("!echo b");
        e.awaitChecks();
        List<ChatEngine.Entry> all = checks(e);
        String f1 = all.get(2).text().split("ieșirea: ")[1].split("\n")[0];
        String f2 = all.get(3).text().split("ieșirea: ")[1].split("\n")[0];
        assertFalse(f1.equals(f2));
        // A command with no output has one line.
        e.command("!true");
        e.awaitChecks();
        assertFalse(checks(e).get(4).text().contains("\n"));
    }

    @Test
    void aRunningCommandShowsAsLiveAndHoldsAwaitChecks() throws Exception {
        ChatEngine e = open(project("ComandăVie"));
        e.command("!sleep 1");
        ChatEngine.Live l = e.live().get(0);
        assertEquals(ChatEngine.CHECK, l.agent());
        assertTrue(l.seq() < 0);
        assertEquals(List.of(new ChatEngine.Step("note", "comanda: sleep 1")), l.steps());
        assertTrue(e.working().isEmpty());
        long t0 = System.currentTimeMillis();
        e.awaitChecks();
        assertTrue(System.currentTimeMillis() - t0 >= 500);
        assertTrue(e.live().isEmpty());
        assertEquals(1, checks(e).size());
        // Another thread's command does not hold this one.
        ChatEngine o = open(project("ComandăAltundeva"));
        o.command("!sleep 2");
        t0 = System.currentTimeMillis();
        e.awaitChecks();
        assertTrue(System.currentTimeMillis() - t0 < 500);
        assertTrue(e.live().isEmpty());
        assertEquals(1, o.live().size());
        o.awaitChecks();
    }

    @Test
    void theCheckRunsAfterATurnThatChangedFiles() throws Exception {
        Path p = project("DupăTur");
        ChatEngine e = open(p);
        e.command("/check grep -q claude README.md && echo bun");
        knob("MOCK_EDIT_CLAUDE", "README.md");
        ChatEngine.Entry r = send(e, "@claude schimbă").reply("claude");
        e.awaitChecks();
        List<ChatEngine.Entry> c = checks(e);
        assertEquals(1, c.size());
        String t = c.get(0).text();
        assertTrue(t.startsWith("Verificare după #" + r.seq() + ": ✅ trece · grep -q claude README.md && echo bun · 0 s · ieșirea: "), t);
        assertTrue(t.endsWith(Path.of(env("HOME"), ".aibrain", "turns", String.valueOf(e.threadId()), r.seq() + ".check").toString()), t);
        assertFalse(t.contains("\n"));                         // a check that passes is one line
        assertTrue(c.get(0).seq() > r.seq());
        // The agents see the check's line as history.
        noKnobs();
        send(e, "@claude și?");
        assertTrue(calls("claude").get(1).path("stdin").asText().contains("Verificare după #" + r.seq()));
        // No changes: no check.
        assertEquals(1, checks(e).size());
    }

    @Test
    void aFailingCheckShowsItsLastLines() throws Exception {
        ChatEngine e = open(project("Pică"));
        e.command("/check echo eroare la test; exit 1");
        knob("MOCK_EDIT_CODEX", "x.txt");
        ChatEngine.Entry r = send(e, "@codex strică").reply("codex");
        e.awaitChecks();
        String t = checks(e).get(0).text();
        assertTrue(t.startsWith("Verificare după #" + r.seq() + ": ❌ pică (cod 1) · echo eroare la test; exit 1 · "), t);
        assertTrue(t.endsWith("\neroare la test"), t);
    }

    @Test
    void aCheckThatCannotStartSaysSo() throws Exception {
        Path p = project("NuPornește");
        ChatEngine e = open(p);
        e.command("!echo x");
        e.awaitChecks();
        // The thread's output folder is a file now: the check cannot write its output.
        Path dir = Path.of(env("HOME"), ".aibrain", "turns", String.valueOf(e.threadId()));
        for (Path f : Files.list(dir).toList()) Files.delete(f);
        Files.delete(dir);
        Files.writeString(dir, "nu-i folder");
        try {
            e.command("!echo y");
            e.awaitChecks();
            String t = checks(e).get(1).text();
            assertTrue(t.startsWith("Comanda echo y: ❌ nu a pornit: "), t);
        } finally {
            Files.delete(dir);
        }
    }

    @Test
    void theCheckWaitsWhileTheAgentIsShownFreeOnlyAfter() throws Exception {
        ChatEngine e = open(project("Ordine"));
        e.command("/check sleep 1");
        knob("MOCK_EDIT_CLAUDE", "README.md");
        send(e, "@claude schimbă");
        // The agent is free; the check is counted as running.
        assertTrue(e.working().isEmpty());
        assertEquals(1, e.live().size());
        assertEquals(ChatEngine.CHECK, e.live().get(0).agent());
        assertEquals(3, e.live().get(0).seq());   // #1 is the /check line
        assertEquals(List.of(new ChatEngine.Step("note", "verificare după #3: sleep 1")), e.live().get(0).steps());
        e.awaitChecks();
        assertTrue(e.live().isEmpty());
    }

    // ---------------------------------------------------------------- topic git

    @Test
    void theMainThreadHasNoBranchOfItsOwn() throws Exception {
        ChatEngine e = open(project("Principal"));
        for (var op : List.<ThrowingRunnable>of(e::gitStatus, () -> e.commit("x"), e::update, e::merge)) {
            IllegalStateException x = assertThrows(IllegalStateException.class, op::run);
            assertEquals("firul principal nu are branch propriu", x.getMessage());
        }
        assertEquals(0, e.count());
    }

    @Test
    void aTopicWorksOnItsOwnBranchAndMergesBack() throws Exception {
        Path p = project("Ramură");
        ChatEngine t = open(p, "cache nou");
        assertTrue(t.branch().startsWith("aibrain/"), t.branch());
        assertFalse(t.workdir().equals(p));
        assertTrue(Files.exists(t.workdir().resolve("README.md")));
        ThreadTree.Status s = t.gitStatus();
        assertEquals(t.branch(), s.branch());
        assertEquals("main", s.base());
        assertEquals(0, s.dirty());
        assertEquals(0, s.ahead());
        assertEquals(0, s.behind());
        // The agent works in the topic's folder.
        knob("MOCK_EDIT_CLAUDE", "nou.txt");
        ChatEngine.Entry r = send(t, "@claude scrie").reply("claude");
        assertEquals(t.workdir().toString(), calls("claude").get(0).path("cwd").asText());
        assertEquals(1, r.changes().files());
        assertFalse(Files.exists(p.resolve("nou.txt")));
        assertEquals(1, t.gitStatus().dirty());
        // Commit.
        IllegalArgumentException blank = assertThrows(IllegalArgumentException.class, () -> t.commit("  "));
        assertEquals("scrie mesajul commit-ului", blank.getMessage());
        ChatEngine.Entry c = t.commit("  adaug nou.txt  ");
        assertTrue(c.text().matches("Commit [0-9a-f]{7,} pe " + java.util.regex.Pattern.quote(t.branch()) + ": adaug nou.txt"), c.text());
        assertEquals(ChatStore.SYSTEM, c.author());
        assertEquals(ChatEngine.GIT, c.recipients());
        assertEquals(c.text(), t.entry(c.seq()).text());
        assertEquals(1, t.gitStatus().ahead());
        assertEquals(0, t.gitStatus().dirty());
        IllegalStateException x = assertThrows(IllegalStateException.class, () -> t.commit("iar"));
        assertEquals("nimic de comis: worktree-ul firului nu are modificări", x.getMessage());
        // Update: nothing new on main yet.
        assertEquals("firul avea deja tot din main.", t.update().text());
        // Something new on main comes in.
        Files.writeString(p.resolve("main.txt"), "m\n");
        git(p, "add", "-A");
        git(p, "commit", "-qm", "pe main");
        assertEquals(1, t.gitStatus().behind());
        assertEquals("am adus main în fir.", t.update().text());
        assertTrue(Files.exists(t.workdir().resolve("main.txt")));
        // Merge back.
        ChatEngine.Entry m = t.merge();
        assertEquals("am făcut merge la " + t.branch() + " în main.", m.text());
        assertEquals(ChatEngine.GIT, m.recipients());
        assertTrue(Files.exists(p.resolve("nou.txt")));
        // The agents hear of it.
        noKnobs();
        send(t, "@claude ce s-a întâmplat?");
        String prompt = calls("claude").get(1).path("stdin").asText();
        assertTrue(prompt.contains("adaug nou.txt") && prompt.contains("am făcut merge"), prompt);
    }

    @Test
    void uncommittedWorkBlocksUpdateAndMerge() throws Exception {
        Path p = project("Necomis");
        ChatEngine t = open(p, "lucru");
        Files.writeString(t.workdir().resolve("x.txt"), "x\n");
        IllegalStateException x = assertThrows(IllegalStateException.class, t::update);
        assertEquals("fă întâi commit: worktree-ul firului are modificări necomise", x.getMessage());
        x = assertThrows(IllegalStateException.class, t::merge);
        assertEquals("fă întâi commit: worktree-ul firului are modificări necomise", x.getMessage());
        assertEquals(0, t.count());
    }

    @Test
    void conflictsAreNamed() throws Exception {
        Path p = project("Conflict");
        ChatEngine t = open(p, "conflict");
        Files.writeString(t.workdir().resolve("README.md"), "din fir\n");
        t.commit("fir");
        Files.writeString(p.resolve("README.md"), "din main\n");
        git(p, "commit", "-qam", "main");
        x(t::merge, "conflicte cu main (README.md); proiectul a rămas cum era. ");
        assertEquals("din main\n", read(p.resolve("README.md")));
        assertEquals("conflicte la aducerea lui main în fir, rămase de rezolvat în worktree: README.md.", t.update().text());
    }

    private static void x(ThrowingRunnable r, String prefix) {
        IllegalStateException e = assertThrows(IllegalStateException.class, r::run);
        assertTrue(e.getMessage().startsWith(prefix), e.getMessage());
    }

    @Test
    void gitWaitsForTheAgents() throws Exception {
        Path p = project("GitOcupat");
        ChatEngine t = open(p, "ocupat"), main = open(p);
        Files.writeString(t.workdir().resolve("x.txt"), "x\n");
        knob("MOCK_DELAY_CLAUDE", "2");
        Thread th = sendLater(t, "@claude lucrez în fir", new Heard());
        waitWorking(t, "claude");
        for (var op : List.<ThrowingRunnable>of(() -> t.commit("c"), t::update, t::merge)) {
            ChatEngine.BusyException b = assertThrows(ChatEngine.BusyException.class, op::run);
            assertEquals("Așteaptă să termine agenții acestui fir.", b.getMessage());
        }
        th.join(30_000);
        t.commit("c");
        // An agent on the main thread blocks only the merge, which changes its files.
        th = sendLater(main, "@claude lucrez pe main", new Heard());
        waitWorking(main, "claude");
        assertEquals("firul avea deja tot din main.", t.update().text());
        ChatEngine.BusyException b = assertThrows(ChatEngine.BusyException.class, t::merge);
        assertEquals("Așteaptă să termine agenții de pe firul principal: merge-ul schimbă fișierele lor.", b.getMessage());
        th.join(30_000);
        assertTrue(t.merge().text().startsWith("am făcut merge"));
    }

    @FunctionalInterface
    interface ThrowingRunnable {
        void run() throws Exception;
    }
}
