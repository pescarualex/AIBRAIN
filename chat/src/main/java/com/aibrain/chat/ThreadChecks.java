package com.aibrain.chat;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A thread's checks: the project's command after a turn that changed files ({@code /check CMD}),
 * and the commands given with {@code !CMD}. Each runs in the thread's folder, in the background; its
 * line comes in the thread when it ends, and the agents get it as history.
 */
final class ThreadChecks {

    private static final String CHECK_KEY = "check";
    /** Stored by /check off: the project's own tests are not run either. */
    private static final String OFF = "off";
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final AtomicInteger MANUAL = new AtomicInteger();
    private static final ExecutorService POOL = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "aibrain-check");
        t.setDaemon(true);
        return t;
    });

    /** Run a check registered with {@link #after} or a command, in the background. */
    static void start(Runnable check) {
        POOL.execute(check);
    }

    private final ChatStore store;
    private final String project;
    private final long thread;
    private final Path workdir;
    private final TurnFiles files;

    ThreadChecks(ChatStore store, String project, long thread, Path workdir, TurnFiles files) {
        this.store = store;
        this.project = project;
        this.thread = thread;
        this.workdir = workdir;
        this.files = files;
    }

    private static final String TIMEOUT_KEY = "check_timeout";
    /** Nothing waits without an end. */
    private static final long LONGEST = 4 * 3600;

    /** Longest a check of the project may run, in seconds: what the user set for it, else the general limit. */
    static long timeout(ChatStore store, String project) {
        try {
            String set = store.setting(project, TIMEOUT_KEY);
            if (set != null) return Math.min(LONGEST, Math.max(1, Long.parseLong(set)));
        } catch (Exception e) {
            // the general limit
        }
        return TurnCheck.timeoutSeconds();
    }

    /** "45m", "1h", "900" or "900s". */
    private static long seconds(String typed) {
        var m = java.util.regex.Pattern.compile("(\\d{1,5})\\s*(s|m|min|h)?").matcher(typed);
        if (m.matches()) {
            long n = Long.parseLong(m.group(1)) * (m.group(2) == null || m.group(2).equals("s") ? 1 : m.group(2).equals("h") ? 3600 : 60);
            if (n > 0 && n <= LONGEST) return n;
        }
        throw new IllegalArgumentException("/check timeout 45m (cel mult 4h) sau /check timeout off");
    }

    /** The check the user set, or null. */
    String command() throws Exception {
        String set = store.setting(project, CHECK_KEY);
        return OFF.equals(set) ? null : set;
    }

    /** The check for work the router moved to a cheaper model: the user's, else the project's own tests; null = none. */
    static String command(ChatStore store, String project, Path dir) throws Exception {
        String set = store.setting(project, CHECK_KEY);
        return set == null ? detect(dir) : OFF.equals(set) ? null : set;
    }

    /** The usual way to run this kind of project's tests, from its files; null when it is not clear. */
    static String detect(Path dir) {
        try {
            if (Files.isRegularFile(dir.resolve("gradlew"))) return "./gradlew test";
            if (Files.isRegularFile(dir.resolve("mvnw"))) return "./mvnw -q test";
            if (Files.isRegularFile(dir.resolve("pom.xml"))) return "mvn -q test";
            if (Files.isRegularFile(dir.resolve("Cargo.toml"))) return "cargo test";
            Path npm = dir.resolve("package.json");
            if (Files.isRegularFile(npm)) {
                String test = JSON.readTree(npm.toFile()).path("scripts").path("test").asText("");
                if (!test.isBlank() && !test.contains("no test specified")) return "npm test";
            }
            Path tests = dir.resolve("tests");
            if (Files.isDirectory(tests))
                try (var files = Files.newDirectoryStream(tests, "test_*.py")) {
                    for (Path f : files)
                        return Files.readString(f).contains("unittest") ? "python3 -m unittest discover -q -s tests" : "python3 -m pytest -q tests";
                }
        } catch (Exception e) {
            System.err.println("aibrain-chat: testele proiectului nu au fost găsite: " + e.getMessage());
        }
        return null;
    }

    /**
     * {@code /check} shows the check command, {@code /check off} removes it, {@code /check CMD} sets it;
     * {@code !CMD} runs CMD now in the thread's folder (its line comes when it ends, so this returns null).
     */
    ChatEngine.Entry command(String input) throws Exception {
        String t = input.strip();
        if (t.startsWith("!")) {
            String cmd = t.substring(1).strip();
            if (cmd.isEmpty()) throw new IllegalArgumentException("Scrie comanda după !, de exemplu !git status.");
            start(check(cmd, null));
            return null;
        }
        if (!ChatEngine.isCommand(t)) throw new IllegalArgumentException("nu e o comandă: " + t);
        String arg = t.substring("/check".length()).strip();
        String text;
        if (arg.isEmpty()) {
            String c = command();
            text = c == null ? "Nicio verificare după tururi. Setează una cu /check <comandă>, de exemplu /check ./gradlew test."
                    + (command(store, project, workdir) == null ? "" : " După tururile pe modelul routerului rulează " + command(store, project, workdir) + ".")
                : "Verificarea după tururi: " + c + ". Rulează în folderul firului după fiecare tur care schimbă fișiere; /check off o oprește.";
        } else if (arg.equals("timeout") || arg.startsWith("timeout ")) {
            String t0 = arg.substring("timeout".length()).strip();
            if (!t0.isEmpty()) store.saveSetting(project, TIMEOUT_KEY, t0.equals("off") ? null : String.valueOf(seconds(t0)));
            text = "O verificare are cel mult " + TurnCheck.duration(timeout(store, project) * 1000) + " în acest proiect. Una care depășește limita e neconcludentă, nu trecută."
                + " /check timeout 45m o schimbă, /check timeout off revine la limita implicită.";
        } else if (arg.equals("off")) {
            store.saveSetting(project, CHECK_KEY, OFF);
            text = "Verificarea după tururi e oprită.";
        } else {
            store.saveSetting(project, CHECK_KEY, arg);
            text = "Verificarea după tururi: " + arg + ". Rulează în folderul firului după fiecare tur care schimbă fișiere"
                + " (pentru tot proiectul); /check off o oprește.";
        }
        int seq = store.append(thread, ChatStore.SYSTEM, ChatEngine.SETTING, null, "ok", text, null);
        return new ChatEngine.Entry(seq, ChatStore.SYSTEM, ChatEngine.SETTING, null, true, text, null);
    }

    /** The check after answer #reply, registered as running; null when there is none. {@code routed}: on the router's model. */
    Runnable after(int reply, boolean routed) {
        try {
            String cmd = routed ? command(store, project, workdir) : command();
            return cmd == null ? null : check(cmd, reply);
        } catch (Exception e) {
            System.err.println("aibrain-chat: verificarea nu a pornit: " + e.getMessage());
            return null;
        }
    }

    /** Register a check (it shows as running from now) and return what runs it. */
    private Runnable check(String cmd, Integer after) {
        int id = after != null ? after : -MANUAL.incrementAndGet();
        Agenda.CheckRun c = new Agenda.CheckRun(id, (after != null ? "verificare după #" + after : "comanda") + ": " + cmd,
            System.currentTimeMillis());
        Agenda.checkStarted(thread, c);
        return () -> {
            Agents.OWNER.set(new Agents.Owner(thread, null));   // Stop in this thread stops it too, and only it
            try {
                String text;
                String name = after != null ? after + ".check" : "cmd-" + System.currentTimeMillis() + "-" + (-id) + ".check";
                Path out = files.output(name);
                String head = after != null ? "Verificare după #" + after : "Comanda " + cmd;
                try {
                    TurnCheck.Outcome o = TurnCheck.run(workdir, cmd, out, timeout(store, project));
                    // A stopped check says nothing about the turn.
                    // One that ran out of time neither: it did not pass and is still needed.
                    boolean late = o.stopped() != null && o.stopped().startsWith("timeout");
                    if (after != null && (o.stopped() == null || late)) Telemetry.gate(store, thread, after, late ? null : o.ok());
                    String verdict = late ? "⏱ neconcludentă (" + o.stopped() + "; " + (after != null ? "verificarea rămâne de făcut; limita se schimbă cu /check timeout 45m" : "comanda a fost oprită") + ")"
                        : o.stopped() != null ? "❌ oprită (" + o.stopped() + ")"
                        : o.ok() ? (after != null ? "✅ trece" : "✅ cod 0") : "❌ " + (after != null ? "pică" : "eșuată") + " (cod " + o.code() + ")";
                    text = head + ": " + verdict + (after != null ? " · " + cmd : "") + " · " + TurnCheck.duration(o.ms())
                        + " · ieșirea: " + out;
                    // A check that passes says so in one line; anything else shows its last lines.
                    if ((!o.ok() || after == null) && !o.tail().isBlank()) text += "\n" + o.tail();
                } catch (Exception e) {
                    text = head + ": ❌ nu a pornit: " + e.getMessage();
                }
                store.append(thread, ChatStore.SYSTEM, ChatEngine.CHECK, null, "ok", text, null);
            } catch (Exception e) {
                System.err.println("aibrain-chat: rezultatul verificării nu a fost salvat: " + e.getMessage());
            } finally {
                Agents.OWNER.remove();
                Agenda.checkEnded(thread, c);
            }
        };
    }

    /** Wait until no check of this thread runs. */
    void await() throws InterruptedException {
        Agenda.awaitChecks(thread);
    }
}
