package com.aibrain.chat;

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

    /** The project's check command, or null. */
    String command() throws Exception {
        return store.setting(project, CHECK_KEY);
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
                : "Verificarea după tururi: " + c + ". Rulează în folderul firului după fiecare tur care schimbă fișiere; /check off o oprește.";
        } else if (arg.equals("off")) {
            store.saveSetting(project, CHECK_KEY, null);
            text = "Verificarea după tururi e oprită.";
        } else {
            store.saveSetting(project, CHECK_KEY, arg);
            text = "Verificarea după tururi: " + arg + ". Rulează în folderul firului după fiecare tur care schimbă fișiere"
                + " (pentru tot proiectul); /check off o oprește.";
        }
        int seq = store.append(thread, ChatStore.SYSTEM, ChatEngine.SETTING, null, "ok", text, null);
        return new ChatEngine.Entry(seq, ChatStore.SYSTEM, ChatEngine.SETTING, null, true, text, null);
    }

    /** The check after answer #reply, registered as running; null when the project has none. */
    Runnable after(int reply) {
        try {
            String cmd = command();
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
                    TurnCheck.Outcome o = TurnCheck.run(workdir, cmd, out);
                    // A stopped check says nothing about the turn.
                    if (after != null && o.stopped() == null) Telemetry.gate(store, thread, after, o.ok());
                    String verdict = o.stopped() != null ? "❌ oprită (" + o.stopped() + ")"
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
