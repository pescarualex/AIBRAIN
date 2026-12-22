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

    /** Another AIBRAIN process: takes the folder, says so, and keeps it until its input ends. "race": one of many that want it.
     *  "work-…": it also starts an agent there, which works until the file "stop" appears. */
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
            if (args[0].startsWith("work")) {
                h = args[0].equals("work-own") ? Workspace.own(dir) : Workspace.share(dir);
                new Thread(() -> {
                    try {
                        Agents.Proc.run(List.of(dir.resolveSibling("agent.sh").toString()), dir, "the work", l -> System.out.println(l));
                    } catch (Exception e) {
                        System.out.println(e);
                    }
                }).start();
            } else System.out.println(h == null ? "busy" : "has it");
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

    /** An agent at work in {@code dir}, started by another process. Says its pid; "inside" is there as long as it works. */
    private static final String AGENT = "#!/bin/sh\n[ \"$(cat)\" = 'the work' ] || exit 9\nls \"$HOME/.aibrain/workers\" > ../seen\ntouch inside\necho $$\n"
        + "until [ -e stop ]; do sleep 0.05; done\nrm inside stop\n";

    private ProcessHandle agentOf(Process p) throws Exception {
        return ProcessHandle.of(Long.parseLong(line(p))).orElseThrow();
    }

    private Process working(String how, Path dir) throws Exception {
        Path cli = dir.resolveSibling("agent.sh");
        Files.writeString(cli, AGENT);
        assertTrue(cli.toFile().setExecutable(true));
        return other("work-" + how, dir);
    }

    private static List<String> workers() throws Exception {
        Path dir = Path.of(env("HOME"), ".aibrain", "workers");
        if (!Files.isDirectory(dir)) return List.of();
        try (var all = Files.list(dir)) {
            return all.map(f -> f.getFileName().toString()).toList();
        }
    }

    private static String line(Process p) throws Exception {
        return new BufferedReader(new InputStreamReader(p.getInputStream())).readLine();
    }

    private static Workspace.Hold own(Path dir) throws Exception {
        return Workspace.own(dir);
    }

    private static void free(Path dir) throws Exception {
        Workspace.Hold h = own(dir);
        assertNotNull(h, dir + " e liber");
        h.close();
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

    // ---- BUG-1435: the agent outlives the process that started it ----

    @ParameterizedTest
    @ValueSource(strings = {"own", "share"})
    void anAgentLeftWorkingKeepsTheFolderUntilItEnds(String how) throws Exception {
        Path dir = plain("a"), link = Files.createSymbolicLink(tmp.resolve("link"), dir), elsewhere = plain("b");
        for (int round = 0; round < 5; round++) {
            Process p = working(how, dir);
            ProcessHandle agent = agentOf(p);
            assertTrue(Files.readString(tmp.resolve("seen")).contains("." + agent.pid() + "."), "e trecut în evidență înainte să primească lucrarea");
            assertNull(own(dir));
            p.destroyForcibly().waitFor();
            assertTrue(agent.isAlive());
            assertNull(own(dir), "procesul a murit, agentul lucrează");
            assertNull(own(link));
            assertNull(own(dir.resolve("../a")));
            assertEquals("busy", line(other("own", link)));
            free(elsewhere);
            Workspace.Hold user = Workspace.share(dir);
            assertNotNull(user, "ce cere utilizatorul nu așteaptă");
            user.close();
            assertTrue(agent.isAlive(), "nimeni nu îl oprește");
            Files.createFile(dir.resolve("stop"));
            waitFor(() -> !agent.isAlive(), 10, "sfârșitul agentului");
            try (Workspace.Hold mine = own(link)) {
                assertNotNull(mine, "liber după ce agentul s-a încheiat");
            }
            assertEquals(List.of(), workers(), "nimic rămas în urmă");
        }
    }

    @Test
    void anAgentThatDiesIsNotWaitedFor() throws Exception {
        Path dir = plain("a");
        Process p = working("own", dir);
        ProcessHandle agent = agentOf(p);
        p.destroyForcibly().waitFor();
        assertNull(own(dir));
        agent.destroyForcibly();
        waitFor(() -> !agent.isAlive(), 10, "sfârșitul agentului");
        free(dir);
        // The other way round: the agent ends first, the process keeps the folder for as long as its turn lasts.
        Files.deleteIfExists(dir.resolve("inside"));
        p = working("own", dir);
        agentOf(p).destroyForcibly();
        for (int i = 0; i < 100 && !workers().isEmpty(); i++) Thread.sleep(50);
        assertEquals(List.of(), workers());
        assertNull(own(dir));
        p.getOutputStream().close();
        assertTrue(p.waitFor(10, TimeUnit.SECONDS));
        free(dir);
    }

    @Test
    void whoeverWantsItAfterAProcessDiedWaitsForItsAgentAndThenOnlyOneIsInside() throws Exception {
        Path dir = plain("a");
        Process p = working("own", dir);
        ProcessHandle agent = agentOf(p);
        List<Process> all = new ArrayList<>();
        for (int i = 0; i < 4; i++) all.add(other("race", dir));    // each fails when somebody else is inside
        p.destroyForcibly().waitFor();
        Thread.sleep(1500);
        assertTrue(agent.isAlive());
        Files.createFile(dir.resolve("stop"));
        for (Process one : all) {
            assertEquals("40", line(one));
            assertEquals(0, one.waitFor());
        }
    }

    @Test
    void aPidUsedAgainIsNotTheAgent() throws Exception {
        Path dir = plain("a"), all = Path.of(env("HOME"), ".aibrain", "workers");
        Process unrelated = new ProcessBuilder("sleep", "60").start();
        others.add(unrelated);
        Workspace.worker(dir, unrelated);
        assertNull(own(dir));
        String name = workers().get(0);
        String[] part = name.split("\\.");
        assertEquals(String.valueOf(unrelated.pid()), part[1]);
        long folder = Long.parseUnsignedLong(part[0], 16), pid = unrelated.pid();
        String boot = part[3].split("-")[0];
        // The same pid, started at another time, or before the machine was restarted.
        for (String stale : new String[]{Workspace.record(folder, pid, "1." + boot), Workspace.record(folder, pid, part[2] + ".0"), Workspace.record(folder, 999999999, part[2] + "." + boot)}) {
            for (String f : workers()) Files.delete(all.resolve(f));
            Files.writeString(all.resolve(stale), stale);
            free(dir);
            assertEquals(List.of(), workers(), stale);
        }
        // The same change in the name alone is damage, not another process: what it says inside still holds.
        Files.writeString(all.resolve(part[0] + "." + part[1] + ".1." + part[3]), name);
        assertNull(own(dir));
        assertTrue(unrelated.isAlive(), "un proces străin nu e oprit");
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
    void aTurnOfTheUserIsSeenBeforeItsAgentStartsToo(String agent) throws Exception {
        ChatEngine e = unfinished("early-" + agent, agent);
        Path dir = tmp.resolve("early-" + agent);
        knob("MOCK_DELAY_ROUTER", "4");
        Heard h = new Heard();
        Thread t = sendLater(e, "@" + agent + " repară exportul", h);
        waitFor(() -> !e.working().isEmpty(), 10, "mesajul preluat");
        assertEquals("busy", line(other("own", dir)), "routerul citește mesajul, agentul nu a pornit");
        assertEquals(0, calls(agent).size());
        e.stop();
        join(t);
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

    @ParameterizedTest
    @ValueSource(strings = {"claude", "codex", "claude stop", "codex stop"})
    void itWaitsForTheAgentOfAProcessThatDied(String how) throws Exception {
        String agent = how.split(" ")[0], name = "d-" + how.replace(' ', '-');
        ChatEngine e = unfinished(name, agent);
        Path dir = tmp.resolve(name);
        Process p = working("own", dir);
        ProcessHandle left = agentOf(p);
        p.destroyForcibly().waitFor();
        Heard h = new Heard();
        Thread t = sendLater(e, "@" + agent + " repară exportul", h);
        waiting(e, h);
        assertEquals(1, calls(agent).size(), "mesajul utilizatorului a mers, continuarea așteaptă");
        if (how.endsWith("stop")) {
            e.stop();
            join(t);
            assertTrue(left.isAlive());
        }
        Files.createFile(dir.resolve("stop"));
        waitFor(() -> !left.isAlive(), 10, "sfârșitul agentului");
        join(t);
        assertEquals(how.endsWith("stop") ? 1 : 2, calls(agent).size());
        free(dir);
    }

    @Test
    void whenAgentsLeftWorkingCannotBeCheckedNothingStartsByItself() throws Exception {
        ChatEngine e = unfinished("n2", "claude");
        Path workers = Path.of(env("HOME"), ".aibrain", "workers");
        if (Files.isDirectory(workers)) Files.delete(workers);
        Files.createFile(workers);
        try {
            send(e, "@claude repară exportul");
        } finally {
            Files.delete(workers);
        }
        assertEquals(1, calls("claude").size(), "mesajul utilizatorului merge, continuarea nu");
        assertTrue(last(e).text().contains("nu pot verifica dacă folderul"), last(e).text());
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
