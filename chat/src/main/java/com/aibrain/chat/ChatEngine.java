package com.aibrain.chat;

import com.aibrain.chat.Agents.Agent;
import com.aibrain.chat.Agents.Result;
import com.aibrain.chat.ChatStore.AgentState;
import com.aibrain.chat.ChatStore.Message;
import com.aibrain.memory.ChatBridge;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The chat without a user interface: one project thread, routing, agent turns, /new and
 * agent state. The terminal ({@link ChatMain}) and the desktop Chat tab both drive it.
 *
 * <p>{@link #send} blocks until every addressed agent has finished; call it off the UI
 * thread. Listener callbacks arrive on worker threads.
 */
public final class ChatEngine implements AutoCloseable {

    public static final List<String> AGENTS = ChatStore.AGENTS;

    /** One thread line, as shown to the user. author: user, claude, codex or system. */
    public record Entry(int seq, String author, String recipients, Integer replyTo, boolean ok, String text, String note) {
        public boolean isUser() { return author.equals("user"); }
        public boolean isSystem() { return author.equals(ChatStore.SYSTEM); }
        public boolean isBoth() { return recipients.contains(","); }
    }

    /** Who a message goes to, and its text without the @prefix. */
    public record Route(List<String> recipients, String text) {
        public static Route to(String target, String text) {
            String t = target.toLowerCase(Locale.ROOT);
            return new Route(t.equals("both") ? AGENTS : List.of(t), text.strip());
        }
    }

    public record AgentStatus(String agent, String sessionId, int deliveredSeq) {
        /** Romanian, one line, as /status prints it. */
        public String describe() {
            if (sessionId != null) return agent + ": sesiune " + sessionId + ", istoric livrat până la #" + deliveredSeq;
            if (deliveredSeq > 0) return agent + ": sesiune nouă la următorul mesaj (după #" + deliveredSeq + ")";
            return agent + ": fără sesiune";
        }
    }

    /**
     * What a turn cost, as the CLI reports it. {@code contextUsed} is the size of the session's
     * context at the end of the turn (input of the last model call, cache included, plus its output).
     * Any field may be unknown (0, null). {@code costUsd} is Claude's list-price figure. Tokens are
     * for this turn, or session totals when {@code cumulative} (Codex reports totals).
     */
    public record Usage(String model, long contextUsed, long contextWindow, long inputTokens, long outputTokens,
                        Double costUsd, Limits limits, boolean cumulative) {}

    /** Plan limits in percent used, per window (Codex reports a 5-hour and a weekly one). */
    public record Limits(Window primary, Window secondary, String plan) {}

    /** One plan-limit window; {@code resetsAt} in epoch seconds. */
    public record Window(double usedPercent, int windowMinutes, long resetsAt) {}

    /**
     * An agent's consumption in this thread: the last turn of its current session
     * ({@code last}), and totals over that session (turns, tokens, cost).
     */
    public record AgentUsage(String agent, String sessionId, Usage last, int sessionTurns, long sessionInput,
                             long sessionOutput, double sessionCost, String updatedAt) {}

    /** A project thread, for pickers. */
    public record ThreadInfo(String project, String root, String updatedAt, int messages) {}

    public interface Listener {
        /** The user message is stored as #seq and the agents start. */
        default void sent(Entry message) {}
        /** One agent finished (ok or failed); its answer is stored. */
        void reply(Entry reply);
    }

    private static final Pattern ROUTE = Pattern.compile("^@(claude|codex|both)\\b[\\s,:]*(.*)$",
        Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private final ChatStore store;
    private final long thread;
    private final String project;
    private final Path root;

    private ChatEngine(ChatStore store, long thread, String project, Path root) {
        this.store = store;
        this.thread = thread;
        this.project = project;
        this.root = root;
    }

    /** Open the thread of the project (git work tree) that contains {@code dir}. */
    public static ChatEngine open(Path dir) throws Exception {
        Path root = projectRoot(dir);
        String project = ChatBridge.projectKey(root.toString());
        ChatStore store = new ChatStore(ChatBridge.open());
        try {
            return new ChatEngine(store, store.thread(project, root.toString()), project, root);
        } catch (Exception e) {
            store.close();
            throw e;
        }
    }

    /** Apply the chat schema (additive, repeatable) and return the database path. */
    public static Path migrate() throws Exception {
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            return ChatBridge.dbPath();
        }
    }

    /** Known project threads, most recently used first. */
    public static List<ThreadInfo> threads() throws Exception {
        try (ChatStore s = new ChatStore(ChatBridge.open())) {
            return s.threads();
        }
    }

    /** The enclosing git work tree, so a chat opened from a subdirectory joins the project thread. */
    public static Path projectRoot(Path dir) throws Exception {
        Path real = dir.toRealPath();
        for (Path p = real; p != null; p = p.getParent())
            if (Files.exists(p.resolve(".git"))) return p;
        return real;
    }

    /** "@claude text" → Route; null when there is no valid @target or no text. */
    public static Route parse(String input) {
        Matcher m = ROUTE.matcher(input.strip());
        if (!m.matches() || m.group(2).isBlank()) return null;
        return Route.to(m.group(1), m.group(2));
    }

    public String project() { return project; }
    public Path root() { return root; }

    public int count() throws Exception { return store.maxSeq(thread); }

    public List<Entry> last(int n) throws Exception { return entries(store.last(thread, n)); }

    public List<Entry> after(int seq) throws Exception { return entries(store.range(thread, seq, Integer.MAX_VALUE)); }

    /** Up to {@code n} entries older than {@code seq}, oldest first. */
    public List<Entry> before(int seq, int n) throws Exception {
        return entries(store.range(thread, Math.max(0, seq - n - 1), seq));
    }

    private static List<Entry> entries(List<Message> msgs) {
        List<Entry> out = new ArrayList<>();
        for (Message m : msgs) out.add(entry(m, null));
        return out;
    }

    private static Entry entry(Message m, String note) {
        return new Entry(m.seq(), m.author(), m.recipients(), m.replyTo(), m.ok(), m.text(), note);
    }

    /** /new: both agents start new CLI sessions at their next turn; returns the marker entry. */
    public Entry newSessions() throws Exception {
        if (!working().isEmpty())
            throw new BusyException("Așteaptă să termine agenții înainte de o sesiune nouă (sau apasă Stop).");
        int marker = store.newSessions(thread);
        return entry(store.range(thread, marker - 1, marker + 1).get(0), null);
    }

    /**
     * Stop the agents of the running turn (and anything they started). Their answers are
     * stored as failed, so the delivered position does not move and nothing is lost.
     */
    public static void cancel() {
        Agents.cancelAll();
    }

    public List<AgentStatus> status() throws Exception {
        List<AgentStatus> out = new ArrayList<>();
        for (String a : AGENTS) {
            AgentState s = store.state(thread, a);
            out.add(new AgentStatus(a, s.sessionId(), s.deliveredSeq()));
        }
        return out;
    }

    /** Usage per agent (claude, codex); an entry is null until the agent's first measured turn. */
    public List<AgentUsage> usage() throws Exception {
        List<AgentUsage> out = new ArrayList<>();
        for (String a : AGENTS) out.add(store.usage(thread, a));
        return out;
    }

    /** A message to an agent that is still working on an earlier one: its CLI session runs one turn at a time. */
    public static final class BusyException extends Exception {
        public BusyException(String message) { super(message); }
    }

    /**
     * Agents working, per thread, across every engine of this process (the desktop tab and the web
     * server it runs share it). Another agent of the same thread can take a message meanwhile.
     */
    private static final Map<Long, Set<String>> WORKING = new HashMap<>();

    private static synchronized void claim(long thread, List<String> agents) throws BusyException {
        Set<String> working = WORKING.computeIfAbsent(thread, k -> new HashSet<>());
        String why = busyMessage(working, agents);
        if (why != null) throw new BusyException(why);
        working.addAll(agents);
    }

    private static synchronized void release(long thread, String agent) {
        Set<String> working = WORKING.get(thread);
        if (working != null) working.remove(agent);
    }

    /** Agents of this thread working on a turn started in this process. */
    public List<String> working() {
        synchronized (ChatEngine.class) {
            Set<String> w = WORKING.get(thread);
            List<String> out = new ArrayList<>();
            for (String a : AGENTS) if (w != null && w.contains(a)) out.add(a);
            return out;
        }
    }

    /** Why a message to {@code recipients} cannot go now (Romanian), or null when it can. */
    public String busyMessage(List<String> recipients) {
        synchronized (ChatEngine.class) {
            return busyMessage(WORKING.getOrDefault(thread, Set.of()), recipients);
        }
    }

    private static String busyMessage(Set<String> working, List<String> recipients) {
        List<String> busy = new ArrayList<>();
        for (String a : recipients) if (working.contains(a)) busy.add(a);
        if (busy.isEmpty()) return null;
        String who = busy.size() == 2 ? "Claude și Codex lucrează" : name(busy.get(0)) + " lucrează";
        if (recipients.size() > busy.size()) {
            String free = recipients.stream().filter(a -> !busy.contains(a)).findFirst().orElse("");
            return who + " încă la mesajul anterior: trimite acum doar @" + free + ", sau așteaptă.";
        }
        return who + " încă la mesajul anterior: așteaptă răspunsul sau apasă Stop.";
    }

    private static String name(String agent) {
        return agent.equals("claude") ? "Claude" : agent.equals("codex") ? "Codex" : agent;
    }

    /**
     * One user message to one or both agents. Every prompt is built before any agent
     * starts, from messages older than this one, so {@code @both} agents get the same history.
     * An agent of the thread that is not among the recipients may be working on an earlier message
     * meanwhile; a recipient that is still working makes this throw {@link BusyException} before
     * anything is stored.
     */
    public void send(Route route, Listener listener) throws Exception {
        List<String> recipients = route.recipients();
        claim(thread, recipients);
        try {
            sendClaimed(route, listener);
        } finally {
            for (String a : recipients) release(thread, a);   // no-op for agents already released
        }
    }

    private void sendClaimed(Route route, Listener listener) throws Exception {
        List<String> recipients = route.recipients();
        String text = route.text();
        int seq = store.append(thread, "user", String.join(",", recipients), null, "ok", text, null);
        List<Runnable> tasks = new ArrayList<>();
        Exception failed = null;
        try {
            for (String name : recipients) {
                Agent agent = Agents.byName(name);
                AgentState state = store.state(thread, name);
                boolean fresh = state.sessionId() == null;
                Prompts.Built built = Prompts.build(store, thread, name, project, root.toString(), seq, text,
                    recipients, fresh, state.deliveredSeq());
                tasks.add(() -> {
                    Entry reply = runAgent(agent, seq, text, recipients, state, built);
                    // Shown first, then free: a message to this agent sent right after its answer is accepted.
                    try {
                        listener.reply(reply);
                    } finally {
                        release(thread, name);
                    }
                });
            }
        } catch (Exception e) {
            failed = e;
        }
        listener.sent(new Entry(seq, "user", String.join(",", recipients), null, true, text, null));
        if (failed != null) {
            // The message is stored: answer it with a failure per agent, so the thread never has a silent gap.
            String why = "nu am putut pregăti mesajul pentru agent: " + failed.getMessage();
            for (String name : recipients) {
                int reply = store.append(thread, name, "user", seq, "error", why, null);
                listener.reply(new Entry(reply, name, "user", seq, false, why, null));
            }
            return;
        }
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

    private Entry runAgent(Agent agent, int seq, String text, List<String> recipients, AgentState state, Prompts.Built built) {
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
                if (r.usage() != null) {
                    try {
                        store.saveUsage(thread, name, r.sessionId(), r.usage());
                    } catch (Exception e) {
                        System.err.println("aibrain-chat: consumul nu a fost salvat: " + e.getMessage());
                    }
                }
                return new Entry(reply, name, "user", seq, true, r.text(), note);
            }
            int reply = store.append(thread, name, "user", seq, "error", r.error(), r.sessionId());
            return new Entry(reply, name, "user", seq, false, r.error(), note);
        } catch (Exception e) {
            return new Entry(0, name, "user", seq, false, "nu am putut salva răspunsul: " + e.getMessage()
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

    @Override
    public void close() throws Exception {
        store.close();
    }
}
