package com.aibrain.chat;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * BUG-1435: whatever happens to the record of an agent, its folder is not taken while it lives, and is free again once it has
 * surely ended. The records are real ones of real processes, damaged on disk.
 */
class OwnerTest extends ChatEngineTestBase {

    private final List<Process> started = new ArrayList<>();
    private Path dir, elsewhere, all;

    @BeforeEach
    void folders() throws Exception {
        dir = plain("a");
        elsewhere = plain("b");
        all = Path.of(env("HOME"), ".aibrain", "workers");
        clear();
    }

    @AfterEach
    void end() throws Exception {
        for (Process p : started) p.destroyForcibly().waitFor();
        clear();
    }

    private void clear() throws Exception {
        if (Files.isDirectory(all)) for (Path p : files()) Files.deleteIfExists(p);
    }

    private List<Path> files() throws Exception {
        try (var s = Files.list(all)) {
            return s.sorted().toList();
        }
    }

    private Process agent(Path where) throws Exception {
        Process p = new ProcessBuilder("sleep", "60").start();
        started.add(p);
        Workspace.worker(where, p);
        return p;
    }

    private Path record(Process p) throws Exception {
        return files().stream().filter(f -> f.getFileName().toString().contains("." + p.pid() + ".")).findFirst().orElseThrow();
    }

    private static void kill(Process p) throws Exception {
        p.destroyForcibly().waitFor();
        Thread.sleep(40);      // its own record, when it is still there, is deleted by now
    }

    private static String take(Path where) {
        try (Workspace.Hold h = Workspace.own(where)) {
            return h == null ? "busy" : "free";
        } catch (IOException e) {
            return "refused";
        }
    }

    /** What the damage leaves of the record. */
    private interface Damage { void to(Path record) throws Exception; }

    private static Damage name(int part, String value) {
        return f -> {
            List<String> p = new ArrayList<>(List.of(f.getFileName().toString().split("\\.")));
            if (value == null) p.remove(part); else p.set(part, value);
            Files.move(f, f.resolveSibling(String.join(".", p)));
        };
    }

    private static Damage inside(String value) { return f -> Files.writeString(f, value); }

    private static final String OTHER = "1f2e.999999998.12345.0123456789abcdef0123456789abcdef";

    /** The 24 of the analysis: what is expected while the agent lives, here and in another folder, and after it ended. */
    private static Map<String, Object[]> scenarios() {
        Map<String, Object[]> m = new LinkedHashMap<>();
        m.put("intact", new Object[]{(Damage) f -> { }, true});
        String[] part = {"folder", "pid", "start", "boot"}, valid = OTHER.split("\\.");
        for (int i = 0; i < 4; i++) {
            m.put(part[i] + " garbage", new Object[]{name(i, "invalid"), true});
            m.put(part[i] + " empty", new Object[]{name(i, ""), true});
            m.put(part[i] + " another valid", new Object[]{name(i, valid[i]), true});
            m.put(part[i] + " missing", new Object[]{name(i, null), true});
        }
        m.put("whole name garbage", new Object[]{(Damage) f -> Files.move(f, f.resolveSibling("junk")), true});
        m.put("inside garbage", new Object[]{inside("garbage"), true});
        m.put("inside empty", new Object[]{inside(""), true});
        m.put("inside another valid", new Object[]{inside(OTHER), true});
        m.put("name and inside garbage", new Object[]{(Damage) f -> Files.move(Files.writeString(f, "garbage"), f.resolveSibling("x.y.z.w")), false});
        m.put("garbage from before this boot", new Object[]{(Damage) f -> Files.setLastModifiedTime(Files.move(Files.writeString(f, "garbage"), f.resolveSibling("x.y.z.w")), FileTime.fromMillis(1_000_000_000_000L)), null});
        m.put("leftover of a write", new Object[]{(Damage) f -> Files.move(f, f.resolveSibling(".new-" + f.getFileName())), null});
        return m;
    }

    @Test
    void theScenariosOfTheAnalysis() throws Exception {
        assertEquals(24, scenarios().size());
        List<String> wrong = new ArrayList<>();
        for (var e : scenarios().entrySet()) for (boolean live : new boolean[]{true, false}) {
            clear();
            Process p = agent(dir);
            ((Damage) e.getValue()[0]).to(record(p));
            if (!live) kill(p);
            Object known = e.getValue()[1];      // true: a copy still says it; false: nothing does; null: it proves no agent at work
            String here = known == null ? "free" : known.equals(false) ? "refused" : live ? "busy" : "free", there = Boolean.FALSE.equals(known) ? "refused" : "free";
            String got = take(dir) + " " + take(elsewhere) + " " + take(dir);
            if (!got.equals(here + " " + there + " " + here)) wrong.add(e.getKey() + (live ? ", live: " : ", ended: ") + got);
            assertTrue(!live || p.isAlive());
            kill(p);
        }
        assertEquals(List.of(), wrong);
    }

    /** Two damages at once, any of them: never free while the agent lives, and never of another folder's business when it is known whose it is. */
    @Test
    void noDamageFreesTheFolderOfALiveAgent() throws Exception {
        String[] values = {"invalid", "", "1", "999999998", "0123456789abcdef0123456789abcdef", null};
        Process p = agent(dir);
        Path f = record(p);
        String name = f.getFileName().toString(), text = Files.readString(f);
        Random r = new Random(1435);
        List<String> wrong = new ArrayList<>();
        for (int i = 0; i < 400; i++) {
            clear();
            Files.writeString(f, text);
            String n = damaged(name, values, r), t = r.nextInt(4) == 0 ? name : r.nextBoolean() ? damaged(name, values, r) : r.nextBoolean() ? "" : "garbage";
            Files.writeString(f, t);
            Files.move(f, all.resolve(n.isBlank() ? "x" : n), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            String got = take(dir);
            if (got.equals("free")) wrong.add(n + " / " + t);
            if (t.equals(text) && !take(elsewhere).equals("free")) wrong.add("alt folder: " + n + " / " + t);
        }
        assertTrue(p.isAlive());
        assertEquals(List.of(), wrong);
    }

    private static String damaged(String name, String[] values, Random r) {
        if (r.nextInt(3) == 0) {      // one character
            int at = r.nextInt(name.length());
            char c = "0123456789abcdef".charAt(r.nextInt(16));
            return name.charAt(at) == c ? name.substring(0, at) : name.substring(0, at) + c + name.substring(at + 1);
        }
        List<String> p = new ArrayList<>(List.of(name.split("\\.")));
        int at = r.nextInt(p.size());
        String v = values[r.nextInt(values.length)];
        if (v == null) p.remove(at); else p.set(at, v);
        return String.join(".", p);
    }

    /** The boot and the check stand in one field: each damaged by itself, in the name, inside, in both. */
    @Test
    void theBootAndTheCheckAreToldApart() throws Exception {
        Process p = agent(dir);
        Path f = record(p);
        String whole = Files.readString(f), boot = whole.split("\\.")[3].split("-")[0];
        assertEquals(4, whole.split("\\.").length);
        for (String bad : new String[]{whole.replace(boot, "0123456789abcdef0123456789abcdef"), whole.replace(boot, "0"), whole.replaceAll("-.*", ""), whole.replaceAll("-.*", "-0000000000000000"), whole + "0"}) {
            for (String[] r : new String[][]{{bad, whole}, {whole, bad}, {bad, bad}}) {
                clear();
                Files.writeString(all.resolve(r[0]), r[1]);
                assertEquals(r[0].equals(r[1]) ? "refused" : "busy", take(dir), r[0] + " / " + r[1]);
            }
        }
    }

    @Test
    void theRecordIsWrittenTwiceWholeAndGoesWithItsAgent() throws Exception {
        Process p = agent(dir);
        Path f = record(p);
        assertEquals(f.getFileName().toString(), Files.readString(f));
        assertEquals(1, files().size(), "nimic neterminat rămas: " + files());
        kill(p);
        for (int i = 0; i < 100 && !files().isEmpty(); i++) Thread.sleep(20);
        assertEquals(List.of(), files());
    }

    @Test
    void whatIsNotKnownKeepsNothingElseBusyAndTheRestIsStillForgotten() throws Exception {
        // Both copies lost their process the same way: whether it lives is not known, of which folder it is.
        Process p = agent(dir), other = agent(elsewhere);
        Path f = record(p);
        String cut = f.getFileName().toString().replace("." + p.pid() + ".", ".999999998.");
        Files.move(Files.writeString(f, cut), all.resolve(cut));
        assertEquals("refused", take(dir));
        assertEquals("busy", take(elsewhere), "agentul de acolo lucrează");
        kill(other);
        assertEquals("free", take(elsewhere));
        kill(p);
        assertEquals("refused", take(dir), "nu se știe că s-a încheiat");
        IOException e = org.junit.jupiter.api.Assertions.assertThrows(IOException.class, () -> Workspace.own(dir));
        assertTrue(e.getMessage().contains(all.resolve(cut).toString()), e.getMessage());
        // The way out: whoever checked that nobody works there deletes the file the message names.
        Files.delete(all.resolve(cut));
        assertEquals("free", take(dir));
    }

    @Test
    void anAgentKnownToWorkIsBusyAlsoBesideARecordNobodyCanRead() throws Exception {
        agent(dir);
        Files.writeString(all.resolve("aaa"), "x");
        Files.writeString(all.resolve("zzz"), "x");
        assertEquals("busy", take(dir));
        assertEquals("refused", take(elsewhere));
        Files.delete(all.resolve("aaa"));
        Files.delete(all.resolve("zzz"));
        assertEquals("free", take(elsewhere));
    }

    @Test
    void aWholeRecordOfAnotherAgentInsideCountsForBoth() throws Exception {
        Process ended = agent(elsewhere), lives = agent(dir);
        String gone = Files.readString(record(ended)), here = Files.readString(record(lives));
        kill(ended);
        clear();
        // The name says the one, the content the other: the one that lives counts, whichever copy names it.
        for (String[] n : new String[][]{{gone, here}, {here, gone}}) {
            Files.writeString(all.resolve(n[0]), n[1]);
            assertEquals("busy", take(dir), n[0] + " / " + n[1]);
            assertEquals("free", take(elsewhere));
            clear();
        }
        kill(lives);
        Files.writeString(all.resolve(gone), here);
        assertEquals("free", take(dir));
        assertEquals(List.of(), files(), "amândoi s-au încheiat");
    }

    /** Requested by two AIBRAINs at once: the record of each start is its own. */
    @Test
    void startsAtTheSameMomentEachLeaveAWholeRecord() throws Exception {
        List<Thread> threads = new ArrayList<>();
        List<String> failed = java.util.Collections.synchronizedList(new ArrayList<>());
        List<Process> mine = java.util.Collections.synchronizedList(new ArrayList<>());
        for (int i = 0; i < 12; i++) {
            Path where = i % 2 == 0 ? dir : elsewhere;
            Thread t = new Thread(() -> {
                try {
                    Process p = new ProcessBuilder("sleep", "60").start();
                    mine.add(p);
                    Workspace.worker(where, p);
                    if (take(where).equals("free")) failed.add("liber cu agentul " + p.pid());
                } catch (Exception e) {
                    failed.add(e.toString());
                }
            });
            threads.add(t);
            t.start();
        }
        for (Thread t : threads) t.join();
        started.addAll(mine);
        assertEquals(List.of(), failed);
        assertEquals(12, files().size());
        for (Path f : files()) assertEquals(f.getFileName().toString(), Files.readString(f));
        for (Process p : mine) kill(p);
        assertEquals("free free", take(dir) + " " + take(elsewhere));
    }

    /** Through the engine: the user's message goes, what would start by itself does not, and says which file it is about. */
    @ParameterizedTest
    @ValueSource(strings = {"claude", "codex"})
    void onlyWhatStartsByItselfWaitsForARecordNobodyCanRead(String agent) throws Exception {
        ChatEngine e = open(project("unknown-" + agent));
        e.command("/router adaptive");
        e.command("/check true");
        knob("MOCK_LOT", "{\"kind\":\"STANDARD\",\"risk\":\"MEDIUM\",\"unfinished\":true,\"why\":\"x\"}");
        String left = "Încă nu.\\nAIBRAIN-STATUS: {\"status\":\"PARTIAL\",\"remaining\":\"testele\",\"needs\":\"\"}", done = "Gata.\\nAIBRAIN-STATUS: {\"status\":\"COMPLETED\"}";
        knob("MOCK_SAY_" + agent.toUpperCase(), left + "||" + left + "||" + done);
        Path broken = Files.writeString(Files.createDirectories(all).resolve("x.y.z.w"), "garbage");
        send(e, "@" + agent + " repară exportul");
        assertEquals(1, calls(agent).size(), "mesajul merge, continuarea nu");
        String said = last(e).text();
        assertTrue(said.contains(broken.toString()) && said.contains("șterge"), said);
        assertTrue(WaitingTest.work(e, agent).open(), "lucrarea nu se pierde");
        Files.delete(broken);
        send(e, "@" + agent + " continuă");
        assertEquals(3, calls(agent).size(), "merge mai departe după ce fișierul nu mai e");
        assertFalse(WaitingTest.work(e, agent).open());
        assertNotEquals(said, last(e).text());
    }
}
