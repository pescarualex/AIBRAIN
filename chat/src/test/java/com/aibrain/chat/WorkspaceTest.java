package com.aibrain.chat;

import com.aibrain.memory.ChatBridge;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** One turn at a time goes on by itself in a folder, whatever process it belongs to. The other process is a real one. */
class WorkspaceTest extends ChatEngineTestBase {

    /** Another AIBRAIN process: takes the folder, says so, and keeps it until its input ends. "race": see {@link #race}. */
    public static final class Other {
        public static void main(String[] args) throws Exception {
            Path dir = Path.of(args[1]);
            if (args[0].equals("race")) {
                int took = 0;
                for (long end = System.currentTimeMillis() + 10_000; took < 40 && System.currentTimeMillis() < end; ) {
                    try (Workspace.Hold h = Workspace.own(dir)) {
                        if (h == null) continue;
                        // Fails when somebody else is inside.
                        Path inside = Files.createFile(dir.resolve("inside"));
                        Thread.sleep(1);
                        Files.delete(inside);
                        took++;
                    }
                }
                System.out.println(took);
                return;
            }
            Workspace.Hold h = args[0].equals("own") ? Workspace.own(dir) : Workspace.share(dir);
            System.out.println(h == null ? "busy" : "has it");
            while (System.in.read() >= 0) { /* until the end */ }
        }
    }

    private final List<Process> others = new ArrayList<>();

    @AfterEach
    void end() throws Exception {
        for (Process p : others) {
            p.destroyForcibly();
            p.waitFor(10, TimeUnit.SECONDS);
        }
    }

    private Process other(String how, Path dir) throws Exception {
        Process p = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xshare:auto", "-cp", System.getProperty("java.class.path"),
            Other.class.getName(), how, dir.toString()).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        others.add(p);
        return p;
    }

    private static String line(Process p) throws Exception {
        return new BufferedReader(new InputStreamReader(p.getInputStream())).readLine();
    }

    private static Workspace.Hold own(Path dir) throws Exception {
        return Workspace.own(dir);
    }

    @Test
    void anotherProcessHoldsItUntilItEndsHoweverItEnds() throws Exception {
        Path dir = plain("a"), link = Files.createSymbolicLink(tmp.resolve("link"), dir), elsewhere = plain("b");
        for (boolean killed : new boolean[]{false, true}) {
            Process p = other("own", dir);
            assertEquals("has it", line(p));
            assertNull(own(dir));
            assertNull(own(link), "o legătură spre folder e același folder");
            assertNull(own(dir.resolve("../a")));
            try (Workspace.Hold free = own(elsewhere)) {
                assertNotNull(free, "alt folder nu așteaptă");
            }
            try (Workspace.Hold user = Workspace.share(dir)) {
                assertNotNull(user, "ce cere utilizatorul nu așteaptă");
            }
            if (killed) p.destroyForcibly(); else p.getOutputStream().close();
            assertTrue(p.waitFor(10, TimeUnit.SECONDS));
            try (Workspace.Hold mine = own(link)) {
                assertNotNull(mine, "nimic rămas de la un proces " + (killed ? "ucis" : "încheiat"));
                assertNull(own(dir), "nici în același proces de două ori");
            }
        }
    }

    @Test
    void aTurnTheUserAskedForInAnotherProcessIsWaitedFor() throws Exception {
        Path dir = plain("a");
        Process p = other("share", dir);
        assertEquals("has it", line(p));
        assertNull(own(dir));
        assertNull(own(dir), "o încercare nereușită nu lasă nimic în urmă");
        p.destroyForcibly().waitFor();
        try (Workspace.Hold mine = own(dir)) {
            assertNotNull(mine);
        }
        // In this process too, until the last of them leaves; closing twice is closing once.
        Workspace.Hold one = Workspace.share(dir), two = Workspace.share(dir);
        one.close();
        one.close();
        assertNull(own(dir));
        two.close();
        own(dir).close();
    }

    @Test
    void whatThisProcessHoldsHoldsForTheOthers() throws Exception {
        Path dir = plain("a");
        try (Workspace.Hold mine = own(dir)) {
            // Taking and leaving another folder does not drop it.
            own(plain("b")).close();
            Workspace.share(dir).close();
            assertEquals("busy", line(other("own", dir)));
        }
        try (Workspace.Hold user = Workspace.share(dir)) {
            assertEquals("busy", line(other("own", dir)));
        }
        assertEquals("has it", line(other("own", dir)));
    }

    @Test
    void whoeverComesTogetherOnlyOneIsInside() throws Exception {
        Path dir = plain("a");
        List<Process> all = new ArrayList<>();
        for (int i = 0; i < 4; i++) all.add(other("race", dir));
        for (Process p : all) {
            assertEquals("40", line(p));
            assertEquals(0, p.waitFor());
        }
    }

    // ---- the engine ----

    private static final String LEFT = "Încă nu.\\nAIBRAIN-STATUS: {\"status\":\"PARTIAL\",\"remaining\":\"testele\"}", DONE = "Gata.\\nAIBRAIN-STATUS: {\"status\":\"COMPLETED\"}";

    private ChatEngine unfinished(String name, String agent) throws Exception {
        ChatEngine e = open(project(name));
        e.command("/router adaptive");
        e.command("/check true");
        knob("MOCK_LOT", "{\"kind\":\"STANDARD\",\"risk\":\"MEDIUM\",\"unfinished\":true,\"why\":\"x\"}");
        knob("MOCK_SAY_" + agent.toUpperCase(), LEFT + "||" + DONE);
        return e;
    }

    /** The first answer is there and the agent waits for the folder. */
    private static void waiting(ChatEngine e, Heard h) throws Exception {
        waitFor(() -> !h.replies.isEmpty() && !e.working().isEmpty(), 10, "primul răspuns");
        Thread.sleep(700);
    }

    @ParameterizedTest
    @ValueSource(strings = {"claude", "codex"})
    void itGoesOnOnlyWhenTheOtherProcessLeavesTheFolder(String agent) throws Exception {
        ChatEngine e = unfinished("w-" + agent, agent);
        Process p = other("own", tmp.resolve("w-" + agent));
        assertEquals("has it", line(p));
        Heard h = new Heard();
        Thread t = sendLater(e, "@" + agent + " repară exportul", h);
        waiting(e, h);
        assertEquals(1, calls(agent).size(), "mesajul utilizatorului a mers, continuarea așteaptă");
        // Meanwhile another project goes on.
        ChatEngine free = unfinished("w2-" + agent, agent);
        send(free, "@" + agent + " repară exportul");
        assertEquals(3, calls(agent).size());
        p.destroyForcibly();
        join(t);
        assertEquals(4, calls(agent).size());
        try (Workspace.Hold mine = own(tmp.resolve("w-" + agent))) {
            assertNotNull(mine, "liber după ce lucrarea s-a încheiat");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"claude", "codex"})
    void whileATurnOfTheUserRunsNoOtherProcessTakesTheFolder(String agent) throws Exception {
        java.io.File dir = project("shown-" + agent).toFile();
        ChatEngine e = open(dir.toPath());
        knob("MOCK_DELAY_" + agent.toUpperCase(), "4");
        Heard h = new Heard();
        Thread t = sendLater(e, "@" + agent + " repară exportul", h);
        waitWorking(e, agent);
        assertEquals("busy", line(other("own", dir.toPath())), "turul cerut de utilizator se vede din alt proces");
        assertTrue(h.replies.isEmpty(), "turul încă merge");
        join(t);
        assertEquals("has it", line(other("own", dir.toPath())));
    }

    @ParameterizedTest
    @ValueSource(strings = {"claude", "codex"})
    void aStopWhileItWaitsForTheFolderEndsIt(String agent) throws Exception {
        ChatEngine e = unfinished("s-" + agent, agent);
        Process p = other("own", tmp.resolve("s-" + agent));
        assertEquals("has it", line(p));
        Heard h = new Heard();
        Thread t = sendLater(e, "@" + agent + " repară exportul", h);
        waiting(e, h);
        e.stop();
        join(t);
        assertFalse(t.isAlive());
        p.destroyForcibly().waitFor();
        Thread.sleep(700);
        assertEquals(1, calls(agent).size());
        try (Workspace.Hold mine = own(tmp.resolve("s-" + agent)); ChatStore s = new ChatStore(ChatBridge.open())) {
            assertNotNull(mine);
            assertEquals(Assignment.CANCELLED, Assignment.current(s, e.threadId(), agent).status);
        }
    }

    @Test
    void whenTheFolderCannotBeCheckedNothingStartsByItself() throws Exception {
        ChatEngine e = unfinished("n", "codex");
        Path lock = Path.of(env("HOME"), ".aibrain", "workspaces.lock"), kept = lock.resolveSibling("workspaces.kept");
        if (Files.exists(lock)) Files.move(lock, kept);
        Files.createDirectory(lock);
        try {
            send(e, "@codex repară exportul");
        } finally {
            Files.delete(lock);
            if (Files.exists(kept)) Files.move(kept, lock);
        }
        assertEquals(1, calls("codex").size());
        assertTrue(last(e).text().contains("nu pot verifica dacă folderul"), last(e).text());
    }
}
