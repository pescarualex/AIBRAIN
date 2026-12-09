package com.aibrain.chat;

import com.aibrain.chat.Agents.Agent;
import com.aibrain.chat.Agents.Result;
import com.aibrain.chat.ChatStore.AgentState;
import com.aibrain.chat.ChatStore.Message;
import com.aibrain.memory.ChatBridge;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Line-based terminal chat between the user and the Claude Code / Codex CLIs, one
 * thread per project, stored in the AIBRAIN database.
 *
 * <pre>
 *   @claude ...   only Claude Code answers
 *   @codex ...    only Codex answers
 *   @both ...     both answer in parallel, from the same history
 * </pre>
 */
public final class ChatMain {

    private static final Pattern ROUTE = Pattern.compile("^@(claude|codex|both)\\b[\\s,:]*(.*)$",
        Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final String RULE = "────────────────────────────────────────";

    private final ChatStore store;
    private final long thread;
    private final String project;
    private final Path root;
    private final PrintStream out;

    ChatMain(ChatStore store, long thread, String project, Path root, PrintStream out) {
        this.store = store;
        this.thread = thread;
        this.project = project;
        this.root = root;
        this.out = out;
    }

    public static void main(String[] args) throws Exception {
        PrintStream out = new PrintStream(System.out, true, StandardCharsets.UTF_8);
        Path dir = Path.of("").toAbsolutePath();
        boolean migrateOnly = false, newSessions = false;
        Integer historyOnly = null;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--project", "--dir" -> {
                    if (i + 1 == args.length) {
                        System.err.println("Lipsește calea după " + args[i] + "\n" + USAGE);
                        System.exit(2);
                    }
                    dir = Path.of(args[++i]).toAbsolutePath();
                    if (!Files.isDirectory(dir)) {
                        System.err.println("Nu există directorul proiectului: " + dir);
                        System.exit(2);
                    }
                }
                case "--migrate" -> migrateOnly = true;
                case "--new" -> newSessions = true;
                case "--history" -> historyOnly = Integer.parseInt(args[++i]);
                case "-h", "--help" -> {
                    out.println(USAGE);
                    return;
                }
                default -> {
                    System.err.println("Argument necunoscut: " + args[i] + "\n" + USAGE);
                    System.exit(2);
                }
            }
        }
        if (migrateOnly) {
            // ChatBridge.open() applies the core schema; ChatStore adds the chat tables.
            try (ChatStore s = new ChatStore(ChatBridge.open())) {
                out.println("chat schema v" + ChatStore.SCHEMA_VERSION + " ok: " + ChatBridge.dbPath());
            }
            return;
        }
        Path root = projectRoot(dir);
        String project = ChatBridge.projectKey(root.toString());
        try (ChatStore store = new ChatStore(ChatBridge.open())) {
            long thread = store.thread(project, root.toString());
            ChatMain chat = new ChatMain(store, thread, project, root, out);
            if (historyOnly != null) {
                chat.printHistory(historyOnly);
                return;
            }
            chat.loop(newSessions, new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)));
        }
    }

    static final String USAGE = """
        dual-cli [--project PATH] [--new] [--history N] [--migrate]

          Pornește chatul pentru proiectul (repo-ul git) din directorul curent,
          sau din PATH cu --project.
          @claude <mesaj>   răspunde doar Claude Code
          @codex <mesaj>    răspunde doar Codex
          @both <mesaj>     răspund amândoi, în paralel, din același istoric
          /new              sesiuni noi pentru Claude și Codex (firul rămâne; primesc
                            ultimele schimburi și memoria AIBRAIN); la pornire: --new
          /history [N]      ultimele N mesaje (implicit 20)
          /status           sesiunile agenților și poziția istoricului livrat
          /help, /quit
          O linie terminată cu \\ continuă pe linia următoare.""";

    /** The enclosing git work tree, so a chat opened from a subdirectory joins the project thread. */
    static Path projectRoot(Path dir) throws Exception {
        Path real = dir.toRealPath();
        for (Path p = real; p != null; p = p.getParent())
            if (Files.exists(p.resolve(".git"))) return p;
        return real;
    }

    void loop(boolean startNew, BufferedReader in) throws Exception {
        int count = store.maxSeq(thread);
        out.println("AIBRAIN chat · " + root.getFileName() + " (" + project + ") · " + count + " mesaje · /help");
        if (count > 0) printHistory(6);
        if (startNew) newSessions();
        StringBuilder pending = new StringBuilder();
        while (true) {
            out.print(pending.length() == 0 ? "> " : "… ");
            out.flush();
            String line = in.readLine();
            if (line == null) break;
            if (line.endsWith("\\")) {
                pending.append(line, 0, line.length() - 1).append('\n');
                continue;
            }
            pending.append(line);
            String input = pending.toString().strip();
            pending.setLength(0);
            if (input.isEmpty()) continue;
            if (input.startsWith("/")) {
                if (!command(input)) break;
                continue;
            }
            Matcher m = ROUTE.matcher(input);
            if (!m.matches() || m.group(2).isBlank()) {
                out.println("Alege cine răspunde: @claude, @codex sau @both, urmat de mesaj.");
                continue;
            }
            String target = m.group(1).toLowerCase(Locale.ROOT);
            List<String> recipients = target.equals("both") ? List.of("claude", "codex") : List.of(target);
            turn(recipients, m.group(2).strip());
        }
    }

    private boolean command(String input) throws Exception {
        String[] parts = input.split("\\s+");
        switch (parts[0]) {
            case "/quit", "/exit", "/q" -> { return false; }
            case "/history" -> printHistory(parts.length > 1 ? Integer.parseInt(parts[1]) : 20);
            case "/new" -> newSessions();
            case "/status" -> {
                for (String a : List.of("claude", "codex")) {
                    AgentState s = store.state(thread, a);
                    if (s.sessionId() != null)
                        out.println(a + ": sesiune " + s.sessionId() + ", istoric livrat până la #" + s.deliveredSeq());
                    else if (s.deliveredSeq() > 0)
                        out.println(a + ": sesiune nouă la următorul mesaj (după #" + s.deliveredSeq() + ")");
                    else
                        out.println(a + ": fără sesiune");
                }
            }
            case "/help" -> out.println(USAGE);
            default -> out.println("Comandă necunoscută. /help");
        }
        return true;
    }

    void printHistory(int n) throws Exception {
        for (Message m : store.last(thread, n)) printMessage(m);
    }

    void newSessions() throws Exception {
        int marker = store.newSessions(thread);
        out.println("[#" + marker + "] — sesiune nouă — Claude și Codex pornesc sesiuni noi la următorul mesaj,"
            + " cu ultimele schimburi și memoria AIBRAIN a proiectului. Firul rămâne.");
    }

    private void printMessage(Message m) {
        if (m.author().equals(ChatStore.SYSTEM)) {
            out.println("[#" + m.seq() + "] " + m.text());
        } else if (m.author().equals("user")) {
            out.println("[#" + m.seq() + "] tu → @" + (m.recipients().contains(",") ? "both" : m.recipients()) + ": " + m.text());
        } else {
            printReply(m.seq(), m.author(), m.replyTo(), m.ok(), m.text(), null);
        }
    }

    /**
     * One answer as a single write, so the two answers of an {@code @both} turn never
     * interleave. Headers: Claude on dark red, Codex on dark blue; errors in bold red on
     * the default background. Every style is reset at the end of its header or error.
     */
    private synchronized void printReply(int seq, String agent, Integer replyTo, boolean ok, String text, String note) {
        String name = agent.equals("claude") ? "Claude" : "Codex";
        String header = " [#" + seq + "] " + name + (ok ? " · răspuns la #" : " · EȘUAT la #") + replyTo
            + (note == null ? "" : " · " + note) + " ";
        StringBuilder b = new StringBuilder();
        b.append(Style.header(agent, header)).append('\n');
        b.append(ok ? text : Style.error("Eroare: " + text)).append('\n');
        b.append(RULE).append('\n');
        out.print(b);
        out.flush();
    }

    /**
     * One user message to one or both agents. Every prompt is built before any agent
     * starts, from messages older than this one, so {@code @both} agents get the same history.
     */
    void turn(List<String> recipients, String text) throws Exception {
        int seq = store.append(thread, "user", String.join(",", recipients), null, "ok", text, null);
        List<Runnable> tasks = new ArrayList<>();
        for (String name : recipients) {
            Agent agent = Agents.byName(name);
            AgentState state = store.state(thread, name);
            boolean fresh = state.sessionId() == null;
            Prompts.Built built = Prompts.build(store, thread, name, project, root.toString(), seq, text,
                recipients, fresh, state.deliveredSeq());
            tasks.add(() -> runAgent(agent, seq, text, recipients, state, built));
        }
        List<String> names = recipients.stream().map(r -> r.equals("claude") ? "Claude" : "Codex").toList();
        out.println("[#" + seq + "] trimis către " + String.join(" și ", names) + " · aștept răspunsul…");
        if (tasks.size() == 1) {
            tasks.get(0).run();
            return;
        }
        ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (Runnable t : tasks) futures.add(pool.submit(t));
            for (Future<?> f : futures) f.get();
        } finally {
            pool.shutdownNow();
        }
    }

    private void runAgent(Agent agent, int seq, String text, List<String> recipients, AgentState state, Prompts.Built built) {
        String name = agent.name();
        String note = null;
        Result r;
        try {
            r = agent.run(state.sessionId(), built.text(), root, sid -> exclude(name, sid));
            if (!r.ok() && r.sessionMissing()) {
                // The CLI no longer knows the stored session: start a new one with a limited recent history.
                note = "sesiune nouă (cea veche nu mai există)";
                Prompts.Built again = Prompts.build(store, thread, name, project, root.toString(), seq, text,
                    recipients, true, 0);
                r = agent.run(null, again.text(), root, sid -> exclude(name, sid));
            }
        } catch (Exception e) {
            r = new Result(false, null, null, String.valueOf(e.getMessage()), false);
        }
        try {
            if (r.ok()) {
                int reply = store.append(thread, name, "user", seq, "ok", r.text(), r.sessionId());
                // Advance only after a successful turn: the session now holds everything up to #seq.
                store.saveState(thread, name, r.sessionId(), seq);
                printReply(reply, name, seq, true, r.text(), note);
            } else {
                int reply = store.append(thread, name, "user", seq, "error", r.error(), r.sessionId());
                printReply(reply, name, seq, false, r.error(), note);
            }
        } catch (Exception e) {
            printReply(0, name, seq, false, "nu am putut salva răspunsul: " + e.getMessage()
                + (r.ok() ? "\n" + r.text() : ""), note);
        }
    }

    /** Keep `ingest` from re-importing the CLI's native transcript (it holds the injected history). */
    private void exclude(String agent, String sessionId) {
        try {
            store.excludeFromImport(agent.equals("codex") ? "codex:" + sessionId : sessionId);
        } catch (Exception e) {
            System.err.println("aibrain-chat: nu am putut exclude sesiunea " + sessionId + ": " + e.getMessage());
        }
    }
}
