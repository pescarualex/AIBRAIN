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
import java.util.function.Consumer;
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

    /**
     * One thread line, as shown to the user. author: user, claude, codex or system. {@code steps}: what
     * the agent did for this answer (tools, commands), oldest first; empty for other lines.
     */
    public record Entry(int seq, String author, String recipients, Integer replyTo, boolean ok, String text, String note,
                        List<Step> steps, Changes changes) {
        public Entry(int seq, String author, String recipients, Integer replyTo, boolean ok, String text, String note) {
            this(seq, author, recipients, replyTo, ok, text, note, List.of(), null);
        }
        public Entry(int seq, String author, String recipients, Integer replyTo, boolean ok, String text, String note,
                     List<Step> steps) {
            this(seq, author, recipients, replyTo, ok, text, note, steps, null);
        }
        public boolean isUser() { return author.equals("user"); }
        public boolean isSystem() { return author.equals(ChatStore.SYSTEM); }
        public boolean isBoth() { return recipients.contains(","); }
    }

    /**
     * One thing an agent did during a turn. kind: read, edit, write, run, search, web, agent, plan,
     * think, note or tool; text: its object (a path, a command, a short thought), already shortened.
     */
    public record Step(String kind, String text) {}

    /**
     * What a turn changed in the project: git trees before and after it, and the diff's size.
     * {@code overlap}: another agent worked at the same time, so the diff may include its changes too.
     */
    public record Changes(String before, String after, int files, int added, int removed, boolean overlap, boolean reverted,
                          String file, List<String> big) {
        /** With the turn's saved diff file (null: not saved) and its big untracked files left out. */
        Changes with(String file, List<String> big) {
            return new Changes(before, after, files, added, removed, overlap, reverted, file, big);
        }
    }

    /** Where each turn's diff is kept: ~/.aibrain/turns/<thread>/<seq>.diff (and .big, the files left out). */
    static Path turnsDir() {
        return Path.of(System.getenv().getOrDefault("HOME", System.getProperty("user.home")), ".aibrain", "turns");
    }

    /** Saved diffs are kept this long, then deleted (the turn's buttons then say so). */
    static final java.time.Duration KEEP_DIFFS = java.time.Duration.ofDays(90);

    /** A saved diff bigger than this is not kept (shown and undone from git while its objects last). */
    static final int MAX_SAVED_DIFF = 20_000_000;

    private static final java.util.concurrent.atomic.AtomicBoolean DIFFS_CLEANED = new java.util.concurrent.atomic.AtomicBoolean();

    /** Once per process, in the background: drop saved diffs older than {@link #KEEP_DIFFS}. */
    private static void cleanDiffs() {
        if (!DIFFS_CLEANED.compareAndSet(false, true)) return;
        Thread t = new Thread(() -> {
            java.nio.file.attribute.FileTime limit = java.nio.file.attribute.FileTime.from(java.time.Instant.now().minus(KEEP_DIFFS));
            try (java.util.stream.Stream<Path> s = java.nio.file.Files.walk(turnsDir())) {
                s.filter(java.nio.file.Files::isRegularFile).forEach(f -> {
                    try {
                        if (java.nio.file.Files.getLastModifiedTime(f).compareTo(limit) < 0) java.nio.file.Files.delete(f);
                    } catch (Exception ignore) {
                        // gone
                    }
                });
            } catch (Exception ignore) {
                // no diffs yet
            }
        }, "aibrain-turn-diffs");
        t.setDaemon(true);
        t.start();
    }

    private Path diffFile(int seq) { return turnsDir().resolve(String.valueOf(thread)).resolve(seq + ".diff"); }

    private Path bigFile(int seq) { return turnsDir().resolve(String.valueOf(thread)).resolve(seq + ".big"); }

    /** A stored turn's changes with what is saved next to it. */
    private Changes saved(int seq, Changes ch) {
        if (ch == null) return null;
        Path d = diffFile(seq), b = bigFile(seq);
        List<String> big = List.of();
        try {
            if (java.nio.file.Files.exists(b))
                big = java.nio.file.Files.readAllLines(b, java.nio.charset.StandardCharsets.UTF_8).stream()
                    .filter(l -> !l.isBlank()).toList();
        } catch (Exception ignore) {
            // shown without them
        }
        return ch.with(java.nio.file.Files.exists(d) ? d.toString() : null, big);
    }

    /** An agent working on #seq right now, with the steps so far. */
    public record Live(String agent, int seq, long elapsedMs, List<Step> steps) {}

    /** Who a message goes to, and its text without the @prefix. */
    /** Who gets a message, its text, and whether it is in plan mode (the agent only proposes). */
    public record Route(List<String> recipients, String text, boolean plan) {
        public Route(List<String> recipients, String text) {
            this(recipients, text, false);
        }

        public static Route to(String target, String text) {
            String t = target.toLowerCase(Locale.ROOT);
            return new Route(t.equals("both") ? AGENTS : List.of(t), text.strip());
        }
    }

    /** Note of a message in plan mode and of its answers. */
    public static final String PLAN = "plan";

    /** What the agent gets with a message in plan mode, before the message itself. */
    static final String PLAN_NOTE = "[PLAN MODE] Do not change any file and do not run anything that changes state:"
        + " read and investigate as needed, then answer with a concrete plan (what to change, in which files, in what"
        + " order, how to check it, risks and open questions). The user approves it before you implement it.\n\n";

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
    /** A thread: a project's main one (topic '') or one of its topics. */
    public record ThreadInfo(long id, String project, String topic, String root, String updatedAt, int messages) {
        /** "Simbo" or "Simbo · cache". */
        public String label() {
            Path name = Path.of(root).getFileName();
            return (name == null ? root : name.toString()) + (topic.isEmpty() ? "" : " · " + topic);
        }
    }

    /**
     * Told about every answer of every thread in this process (desktop tab or web server), after it
     * is stored and shown: the web server sends the phone notification from here.
     */
    public interface Finished {
        void finished(ChatEngine engine, Entry reply);
    }

    private static final List<Finished> FINISHED = new java.util.concurrent.CopyOnWriteArrayList<>();

    /** Watch every answer; close the returned handle to stop. */
    public static AutoCloseable onFinished(Finished f) {
        FINISHED.add(f);
        return () -> FINISHED.remove(f);
    }

    private void finished(Entry reply) {
        for (Finished f : FINISHED) {
            try {
                f.finished(this, reply);
            } catch (RuntimeException e) {
                System.err.println("aibrain-chat: " + e);
            }
        }
    }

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

    private ChatEngine(ChatStore store, long thread, String project, String topic, Path root, Path workdir, String branch) {
        this.store = store;
        this.thread = thread;
        this.project = project;
        this.topic = topic;
        this.root = root;
        this.workdir = workdir;
        this.branch = branch;
    }

    /** Where the agents work: the topic thread's own worktree, or the project itself. */
    private final Path workdir;
    /** The topic thread's branch; null for the main thread (or a project that is not git). */
    private final String branch;

    public Path workdir() { return workdir; }

    public String branch() { return branch; }

    private final String topic;

    /** '' for the project's main thread. */
    public String topic() { return topic; }

    public long threadId() { return thread; }

    /** Open the thread of the project (git work tree) that contains {@code dir}. */
    public static ChatEngine open(Path dir) throws Exception {
        return open(dir, "");
    }

    /**
     * The thread of the project around {@code dir} on {@code topic} ('' = the main one), created
     * when missing. Each thread has its own agent sessions and history; the project memory is shared.
     */
    public static ChatEngine open(Path dir, String topic) throws Exception {
        Path root = projectRoot(dir);
        String project = ChatBridge.projectKey(root.toString());
        String t = ChatStore.topic(topic);
        ChatStore store = new ChatStore(ChatBridge.open());
        cleanDiffs();
        try {
            long thread = store.thread(project, t, root.toString());
            Path workdir = root;
            String branch = null;
            if (!t.isEmpty() && ThreadTree.usable(root)) {
                String[] w = store.worktree(thread);
                Path wt = w[0] != null ? Path.of(w[0]) : ThreadTree.dir(root, thread);
                branch = w[1] != null ? w[1] : ThreadTree.branch(t, thread);
                workdir = ThreadTree.ensure(root, wt, branch);
                if (w[0] == null) store.saveWorktree(thread, workdir.toString(), branch);
            }
            return new ChatEngine(store, thread, project, t, root, workdir, branch);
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
        String t = input.strip();
        boolean plan = t.startsWith("/plan ") || t.startsWith("/plan\n");
        if (plan) t = t.substring("/plan".length()).strip();
        Matcher m = ROUTE.matcher(t);
        if (!m.matches() || m.group(2).isBlank()) return null;
        Route r = Route.to(m.group(1), m.group(2));
        return plan ? new Route(r.recipients(), r.text(), true) : r;
    }

    public String project() { return project; }
    public Path root() { return root; }

    public int count() throws Exception { return store.maxSeq(thread); }

    public List<Entry> last(int n) throws Exception { return entries(store.last(thread, n)); }

    public List<Entry> after(int seq) throws Exception { return entries(store.range(thread, seq, Integer.MAX_VALUE)); }

    /** Entry #seq, or null. */
    public Entry entry(int seq) throws Exception {
        List<Entry> l = entries(store.range(thread, seq - 1, seq + 1));   // range is exclusive at both ends
        return l.isEmpty() ? null : l.get(0);
    }

    /** Up to {@code n} entries older than {@code seq}, oldest first. */
    public List<Entry> before(int seq, int n) throws Exception {
        return entries(store.range(thread, Math.max(0, seq - n - 1), seq));
    }

    private List<Entry> entries(List<Message> msgs) throws Exception {
        List<Entry> out = new ArrayList<>();
        if (msgs.isEmpty()) return out;
        int from = msgs.get(0).seq() - 1, to = msgs.get(msgs.size() - 1).seq();
        Map<Integer, List<Step>> steps = store.steps(thread, from, to);
        Map<Integer, Changes> changes = store.changes(thread, from, to);
        java.util.Set<Integer> plans = store.plans(thread);
        for (Message m : msgs) {
            boolean plan = plans.contains(m.seq()) || (m.replyTo() != null && plans.contains(m.replyTo()));
            Entry e = entry(m, plan ? PLAN : null);
            List<Step> s = steps.getOrDefault(m.seq(), List.of());
            Changes ch = saved(m.seq(), changes.get(m.seq()));
            out.add(s.isEmpty() && ch == null ? e
                : new Entry(e.seq(), e.author(), e.recipients(), e.replyTo(), e.ok(), e.text(), e.note(), s, ch));
        }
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
        synchronized (ChatEngine.class) {
            // What waited would start as soon as the stopped agents are free: Stop drops it too.
            for (List<QueuedMessage> l : QUEUES.values()) l.removeIf(q -> !q.starting);
            QUEUES.values().removeIf(List::isEmpty);
        }
        Agents.cancelAll();
    }

    // ---- the queue: messages to agents that work, sent by themselves when they are free ----

    /** A message waiting in the queue: its id, recipients, text; starting once its agents are taken. */
    public record Queued(int id, List<String> recipients, String text, boolean starting) {}

    private static final class QueuedMessage {
        final int id;
        final Route route;
        final Path root;
        final String topic;
        final Path workdir;
        boolean starting;

        QueuedMessage(int id, Route route, Path root, String topic, Path workdir) {
            this.id = id;
            this.route = route;
            this.root = root;
            this.topic = topic;
            this.workdir = workdir;
        }
    }

    /** Waiting messages of each thread (this process), in order; guarded by ChatEngine.class. */
    private static final Map<Long, List<QueuedMessage>> QUEUES = new HashMap<>();
    private static final java.util.concurrent.atomic.AtomicInteger QUEUE_IDS = new java.util.concurrent.atomic.AtomicInteger();

    /** A recipient works, or has an earlier message waiting. */
    private static boolean mustWait(long thread, List<String> recipients) {
        Map<String, Run> w = WORKING.getOrDefault(thread, Map.of());
        for (String a : recipients) if (w.containsKey(a)) return true;
        for (QueuedMessage q : QUEUES.getOrDefault(thread, List.of()))
            for (String a : recipients) if (q.route.recipients().contains(a)) return true;
        return false;
    }

    /** Start every waiting message whose agents are free and have nothing waiting before it. */
    private static synchronized void dispatch(long thread) {
        List<QueuedMessage> l = QUEUES.get(thread);
        if (l == null) return;
        Set<String> before = new java.util.HashSet<>();
        Map<String, Run> w = WORKING.getOrDefault(thread, Map.of());
        for (QueuedMessage q : l) {
            List<String> to = q.route.recipients();
            boolean free = !q.starting && to.stream().noneMatch(a -> w.containsKey(a) || before.contains(a));
            before.addAll(to);
            if (!free) continue;
            Map<String, Run> runs;
            try {
                runs = claim(thread, q.workdir, to);
            } catch (BusyException e) {
                continue;   // not free after all
            }
            q.starting = true;
            Thread t = new Thread(() -> sendQueued(thread, q, runs), "aibrain-queued");
            t.setDaemon(true);
            t.start();
        }
    }

    /** A waiting message goes now, through an engine of its own (the one that queued it may be closed). */
    private static void sendQueued(long thread, QueuedMessage q, Map<String, Run> runs) {
        try (ChatEngine e = open(q.root, q.topic)) {
            e.sendClaimed(q.route, new Listener() {
                @Override public void sent(Entry message) { unqueue(thread, q); }
                @Override public void reply(Entry reply) {}
            }, runs);
        } catch (Exception ex) {
            System.err.println("aibrain-chat: mesajul din coadă nu a plecat: " + ex.getMessage());
        } finally {
            unqueue(thread, q);
            for (Map.Entry<String, Run> r : runs.entrySet()) release(thread, r.getKey(), r.getValue());
        }
    }

    private static synchronized void unqueue(long thread, QueuedMessage q) {
        List<QueuedMessage> l = QUEUES.get(thread);
        if (l != null && l.remove(q) && l.isEmpty()) QUEUES.remove(thread);
    }

    /** This thread's waiting messages, in order. */
    public List<Queued> queued() {
        synchronized (ChatEngine.class) {
            List<Queued> out = new ArrayList<>();
            for (QueuedMessage q : QUEUES.getOrDefault(thread, List.of()))
                out.add(new Queued(q.id, q.route.recipients(), q.route.text(), q.starting));
            return out;
        }
    }

    /** Take a waiting message out of the queue; false when it is not there (sent or dropped already). */
    public boolean cancelQueued(int id) throws BusyException {
        synchronized (ChatEngine.class) {
            List<QueuedMessage> l = QUEUES.getOrDefault(thread, List.of());
            for (QueuedMessage q : l) {
                if (q.id != id) continue;
                if (q.starting) throw new BusyException("Mesajul pleacă deja.");
                unqueue(thread, q);
                dispatch(thread);   // a later message may have waited only behind this one
                return true;
            }
            return false;
        }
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
    private static final Map<Long, Map<String, Run>> WORKING = new HashMap<>();

    /**
     * The project directory of each thread in WORKING: the threads of one project (topics) share
     * its files, so their turns overlap and undoing changes waits for all of them.
     */
    private static final Map<Long, Path> ROOTS = new HashMap<>();

    /** Most steps kept per turn; a long turn keeps its first ones and says how many came after. */
    static final int MAX_STEPS = 400;

    /** A turn in progress: its message (0 until stored), start time and steps so far. */
    private static final class Run {
        volatile int seq;
        /** Another agent of the thread worked at the same time (its changes may show in this turn's diff). */
        volatile boolean overlap;
        final long start = System.currentTimeMillis();
        final List<Step> steps = new ArrayList<>();
        int dropped;

        synchronized void add(Step s) {
            if (steps.size() < MAX_STEPS) steps.add(s); else dropped++;
        }

        synchronized List<Step> snapshot() {
            List<Step> out = new ArrayList<>(steps);
            if (dropped > 0) out.add(new Step("note", "încă " + dropped + " pași, neafișați"));
            return out;
        }

        /** The steps to keep with the answer: without a last note that is the answer's own beginning. */
        synchronized List<Step> finished(String answer) {
            List<Step> out = snapshot();
            if (!out.isEmpty() && answer != null) {
                Step last = out.get(out.size() - 1);
                String t = last.text().endsWith("…") ? last.text().substring(0, last.text().length() - 1) : last.text();
                // Steps are one line: compare with the answer's whitespace collapsed the same way.
                String a = answer.strip().replaceAll("\\s+", " ");
                if (last.kind().equals("note") && !t.isBlank() && a.startsWith(t.strip())) out.remove(out.size() - 1);
            }
            return out;
        }
    }

    private static synchronized Map<String, Run> claim(long thread, Path root, List<String> agents) throws BusyException {
        Map<String, Run> working = WORKING.computeIfAbsent(thread, k -> new HashMap<>());
        String why = busyMessage(working.keySet(), agents);
        if (why != null) throw new BusyException(why);
        ROOTS.put(thread, root);
        List<Run> project = projectRuns(root);
        boolean together = !project.isEmpty() || agents.size() > 1;
        if (together) for (Run r : project) r.overlap = true;
        Map<String, Run> mine = new HashMap<>();
        for (String a : agents) {
            Run r = new Run();
            r.overlap = together;
            working.put(a, r);
            mine.put(a, r);
        }
        return mine;
    }

    /** Turns in progress in any thread of the project at {@code root} (this process only). */
    private static synchronized List<Run> projectRuns(Path root) {
        List<Run> out = new ArrayList<>();
        for (Map.Entry<Long, Map<String, Run>> e : WORKING.entrySet())
            if (root.equals(ROOTS.get(e.getKey()))) out.addAll(e.getValue().values());
        return out;
    }

    /** The agent is free again, if {@code run} is still its turn; a message waiting for it starts now. */
    private static synchronized void release(long thread, String agent, Run run) {
        Map<String, Run> working = WORKING.get(thread);
        if (working != null && working.remove(agent, run)) dispatch(thread);
    }

    private static synchronized Run run(long thread, String agent) {
        Map<String, Run> working = WORKING.get(thread);
        return working == null ? null : working.get(agent);
    }

    /** Agents of this thread working on a turn started in this process. */
    public List<String> working() {
        synchronized (ChatEngine.class) {
            Map<String, Run> w = WORKING.get(thread);
            List<String> out = new ArrayList<>();
            for (String a : AGENTS) if (w != null && w.containsKey(a)) out.add(a);
            return out;
        }
    }

    /** What the working agents of this thread have done so far (turns started in this process). */
    public List<Live> live() {
        List<Live> out = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (String a : AGENTS) {
            Run r = run(thread, a);
            if (r != null && r.seq > 0) out.add(new Live(a, r.seq, now - r.start, r.snapshot()));
        }
        synchronized (ChatEngine.class) {
            for (CheckRun c : CHECKS.getOrDefault(thread, List.of()))
                out.add(new Live(CHECK, c.id(), now - c.start(), List.of(new Step("note", c.label()))));
        }
        return out;
    }

    /** Why a message to {@code recipients} cannot go now (Romanian), or null when it can. */
    public String busyMessage(List<String> recipients) {
        synchronized (ChatEngine.class) {
            Map<String, Run> w = WORKING.get(thread);
            return busyMessage(w == null ? Set.of() : w.keySet(), recipients);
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
        send(new Claim(0, claim(thread, workdir, route.recipients())), route, listener);
    }

    /** The agents taken for a message ({@link #claimOrQueue}), or the id of the message put in the queue. */
    public static final class Claim {
        private final int queued;
        private final Map<String, Run> runs;

        private Claim(int queued, Map<String, Run> runs) {
            this.queued = queued;
            this.runs = runs;
        }

        /** The queue id when the message waits (it starts by itself); 0 when the agents are taken. */
        public int queued() { return queued; }
    }

    /**
     * Take the recipients for a message now, or put it in the thread's queue when one of them works or
     * has a message waiting already (the order to each agent stays the order they were written).
     */
    public Claim claimOrQueue(Route route) throws BusyException {
        synchronized (ChatEngine.class) {
            if (mustWait(thread, route.recipients())) {
                QueuedMessage q = new QueuedMessage(QUEUE_IDS.incrementAndGet(), route, root, topic, workdir);
                QUEUES.computeIfAbsent(thread, k -> new ArrayList<>()).add(q);
                return new Claim(q.id, null);
            }
            return new Claim(0, claim(thread, workdir, route.recipients()));
        }
    }

    /** Send a message whose agents {@link #claimOrQueue} took; frees them at the end. */
    public void send(Claim claim, Route route, Listener listener) throws Exception {
        if (claim.queued > 0) throw new IllegalStateException("mesajul e în coadă");
        try {
            sendClaimed(route, listener, claim.runs);
        } finally {
            for (Map.Entry<String, Run> e : claim.runs.entrySet()) release(thread, e.getKey(), e.getValue());   // no-op when already free
        }
    }

    private void sendClaimed(Route route, Listener listener, Map<String, Run> runs) throws Exception {
        List<String> recipients = route.recipients();
        String text = route.text();
        // Marked with the message: every screen shows it as a plan from the start.
        int seq = store.atomically(() -> {
            int s = store.append(thread, "user", String.join(",", recipients), null, "ok", text, null);
            if (route.plan()) store.markPlan(thread, s);
            return s;
        });
        String asked = route.plan() ? PLAN_NOTE + text : text;
        for (String name : recipients) {
            Run r = run(thread, name);
            if (r != null) r.seq = seq;
        }
        List<Runnable> tasks = new ArrayList<>();
        Exception failed = null;
        try {
            for (String name : recipients) {
                Agent agent = Agents.byName(name);
                AgentState state = store.state(thread, name);
                boolean fresh = state.sessionId() == null;
                Prompts.Built built = Prompts.build(store, thread, name, project, root.toString(), worktreeNote(), branch, seq, asked,
                    recipients, fresh, state.deliveredSeq());
                Run mine = runs.get(name);
                tasks.add(() -> {
                    Entry reply = runAgent(agent, seq, asked, recipients, state, built, route.plan());
                    // Counted as running before the agent is free: "nobody works" comes with the check's line.
                    Runnable check = reply.changes() != null && reply.seq() > 0 ? checkAfter(reply.seq()) : null;
                    // Shown first, then free: a message to this agent sent right after its answer is accepted.
                    try {
                        listener.reply(reply);
                    } finally {
                        release(thread, name, mine);
                    }
                    finished(reply);
                    if (check != null) CHECK_POOL.execute(check);
                });
            }
        } catch (Exception e) {
            failed = e;
        }
        listener.sent(new Entry(seq, "user", String.join(",", recipients), null, true, text, route.plan() ? PLAN : null));
        if (failed != null) {
            // The message is stored: answer it with a failure per agent, so the thread never has a silent gap.
            String why = "nu am putut pregăti mesajul pentru agent: " + failed.getMessage();
            for (String name : recipients) {
                int reply = store.append(thread, name, "user", seq, "error", why, null);
                Entry e = new Entry(reply, name, "user", seq, false, why, null);
                listener.reply(e);
                finished(e);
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

    private Entry runAgent(Agent agent, int seq, String text, List<String> recipients, AgentState state, Prompts.Built built,
                           boolean plan) {
        String name = agent.name();
        String note = null;
        Result r;
        Run live = run(thread, name);
        Run steps = live != null ? live : new Run();
        Consumer<Step> onStep = steps::add;
        TurnGit.Snap before = TurnGit.snapshot(workdir);
        try {
            r = agent.run(state.sessionId(), built.text(), workdir, sid -> exclude(name, sid), onStep, plan);
            if (!r.ok() && r.sessionMissing()) {
                // The CLI no longer knows the stored session: start a new one with a limited recent history.
                note = "sesiune nouă (cea veche nu mai există)";
                Prompts.Built again = Prompts.build(store, thread, name, project, root.toString(), worktreeNote(), branch, seq, text,
                    recipients, true, 0);
                r = agent.run(null, again.text(), workdir, sid -> exclude(name, sid), onStep, plan);
            }
        } catch (Exception e) {
            r = new Result(false, null, null, String.valueOf(e.getMessage()), false);
        }
        List<Step> done = steps.finished(r.ok() ? r.text() : null);
        Turn turn = changes(before, steps.overlap);
        Changes changes = turn == null ? null : turn.changes();
        try {
            final Result res = r;
            // One transaction: another screen sees the answer with its steps, changes and saved diff.
            Object[] saved = store.atomically(() -> {
                int reply = store.append(thread, name, "user", seq, res.ok() ? "ok" : "error",
                    res.ok() ? res.text() : res.error(), res.sessionId());
                saveSteps(reply, done);
                Changes ch = saveChanges(reply, turn);
                if (res.ok()) {
                    // Advance only after a successful turn: the session now holds everything up to #seq.
                    store.saveState(thread, name, res.sessionId(), seq);
                    if (res.usage() != null) {
                        try {
                            store.saveUsage(thread, name, res.sessionId(), res.usage());
                        } catch (Exception e) {
                            System.err.println("aibrain-chat: consumul nu a fost salvat: " + e.getMessage());
                        }
                    }
                }
                return new Object[]{reply, ch};
            });
            int reply = (Integer) saved[0];
            changes = (Changes) saved[1];
            String shown = plan ? (note == null ? PLAN : PLAN + " · " + note) : note;
            return new Entry(reply, name, "user", seq, r.ok(), r.ok() ? r.text() : r.error(), shown, done, changes);
        } catch (Exception e) {
            return new Entry(0, name, "user", seq, false, "nu am putut salva răspunsul: " + e.getMessage()
                + (r.ok() ? "\n" + r.text() : ""), note);
        }
    }

    /** A finished turn's changes and its diff, to save with the answer. */
    private record Turn(Changes changes, byte[] diff) {}

    /**
     * The turn's changes: the project now against {@code before}; null when nothing changed (or not
     * git). Big untracked files are left out of both sides; the ones the turn made big are listed.
     */
    private Turn changes(TurnGit.Snap before, boolean overlap) {
        if (before == null) return null;
        TurnGit.Snap after = TurnGit.snapshot(workdir);
        if (after == null) return null;
        // Left out on either side; the turn's are those it created, changed (size, time) or deleted.
        java.util.Set<String> out = new java.util.TreeSet<>(before.big().keySet());
        out.addAll(after.big().keySet());
        List<String> big = new ArrayList<>();
        for (String p : out)
            if (!java.util.Objects.equals(before.big().get(p), after.big().get(p))) big.add(p);
        if (after.tree().equals(before.tree()) && big.isEmpty()) return null;
        try {
            TurnGit.Stat st = TurnGit.stat(workdir, before.tree(), after.tree(), out);
            byte[] diff = TurnGit.diffBytes(workdir, before.tree(), after.tree(), out);
            if (st.files() == 0 && big.isEmpty()) return null;
            return new Turn(new Changes(before.tree(), after.tree(), st.files(), st.added(), st.removed(), overlap, false,
                null, List.copyOf(big)), diff);
        } catch (Exception e) {
            return null;
        }
    }

    /** Store the turn's changes with answer #reply and save its diff; returns them as shown. */
    private Changes saveChanges(int reply, Turn turn) {
        if (turn == null) return null;
        Changes ch = turn.changes();
        try {
            store.saveChanges(thread, reply, ch);
        } catch (Exception e) {
            System.err.println("aibrain-chat: modificările turului nu au fost salvate: " + e.getMessage());
            return null;
        }
        try {
            java.nio.file.Files.createDirectories(diffFile(reply).getParent());
            // Never keep an older file under this name (a database made anew reuses thread ids).
            if (turn.diff().length <= MAX_SAVED_DIFF) java.nio.file.Files.write(diffFile(reply), turn.diff());
            else java.nio.file.Files.deleteIfExists(diffFile(reply));
            if (!ch.big().isEmpty())
                java.nio.file.Files.writeString(bigFile(reply), String.join("\n", ch.big()) + "\n");
            else java.nio.file.Files.deleteIfExists(bigFile(reply));
        } catch (Exception e) {
            System.err.println("aibrain-chat: diff-ul turului nu a fost salvat: " + e.getMessage());
        }
        return saved(reply, ch);
    }

    private Changes stored(int seq) throws Exception {
        Changes ch = saved(seq, store.changes(thread, seq - 1, seq).get(seq));
        if (ch == null) throw new IllegalStateException("răspunsul #" + seq + " nu are modificări înregistrate");
        return ch;
    }

    /** The turn's diff: saved with its answer; for turns from before that, from git while its objects last. */
    private byte[] diffOf(int seq, Changes ch) throws Exception {
        if (ch.file() != null) return java.nio.file.Files.readAllBytes(Path.of(ch.file()));
        try {
            return TurnGit.diffBytes(workdir, ch.before(), ch.after(), null);
        } catch (IllegalStateException e) {
            throw new IllegalStateException("diff-ul turului #" + seq + " nu mai există (păstrat "
                + KEEP_DIFFS.toDays() + " de zile)");
        }
    }

    /** The unified diff of what the turn answered by #seq changed in the project. */
    public String diff(int seq) throws Exception {
        Changes ch = stored(seq);
        return TurnGit.shown(diffOf(seq, ch), 400_000);
    }

    /**
     * Undo in the project what the turn answered by #seq changed (its diff in reverse), only when
     * those files have not changed since. A marker in the thread records it, and the agents see it
     * as history. Throws with the reason (Romanian) when it cannot.
     */
    public Entry revert(int seq) throws Exception {
        Changes ch = stored(seq);
        if (ch.reverted()) throw new IllegalStateException("modificările turului #" + seq + " au fost deja anulate");
        if (!projectRuns(workdir).isEmpty())
            throw new BusyException("Așteaptă să termine agenții (de pe toate firele proiectului) înainte de a anula modificări.");
        String why = TurnGit.revert(workdir, diffOf(seq, ch));
        if (why != null) throw new IllegalStateException(why);
        String text = "Utilizatorul a anulat modificările făcute în proiect de răspunsul #" + seq
            + " (" + ch.files() + (ch.files() == 1 ? " fișier" : " fișiere") + ")"
            + (ch.big().isEmpty() ? "." : "; fișierele mari, neincluse în diff, au rămas: " + String.join(", ", ch.big()) + ".");
        int marker = store.atomically(() -> {
            store.markReverted(thread, seq);
            return store.append(thread, ChatStore.SYSTEM, REVERT, null, "ok", text, null);
        });
        return new Entry(marker, ChatStore.SYSTEM, REVERT, null, true, text, null);
    }

    /** A rewind: its line in the thread and the answers whose changes it undid. */
    public record Rewind(Entry marker, List<Integer> reverted) {}

    /**
     * Back to the project as it was before message #{@code before}: the changes of every later turn
     * not undone yet are undone, newest first. When one cannot be undone (its files changed since),
     * the ones already undone are put back and nothing changes. One line in the thread records it.
     */
    public Rewind rewind(int before) throws Exception {
        if (!projectRuns(workdir).isEmpty())
            throw new BusyException("Așteaptă să termine agenții (de pe toate firele proiectului) înainte de a reveni.");
        Map<Integer, Changes> all = store.changes(thread, before, Integer.MAX_VALUE);
        List<Integer> seqs = new ArrayList<>();
        for (Map.Entry<Integer, Changes> e : all.entrySet()) if (!e.getValue().reverted()) seqs.add(e.getKey());
        seqs.sort(java.util.Comparator.reverseOrder());
        if (seqs.isEmpty()) throw new IllegalStateException("nicio modificare de anulat după #" + before);
        // Every diff first: a missing one stops it before any file changes.
        Map<Integer, byte[]> diffs = new HashMap<>();
        for (int s : seqs) diffs.put(s, diffOf(s, saved(s, all.get(s))));
        List<Integer> undone = new ArrayList<>();
        for (int s : seqs) {
            byte[] d = diffs.get(s);
            String why = d.length == 0 ? null : TurnGit.revert(workdir, d);   // empty: only big files, nothing to undo
            if (why == null) {
                undone.add(s);
                continue;
            }
            List<Integer> stuck = new ArrayList<>();
            for (int i = undone.size() - 1; i >= 0; i--)
                if (TurnGit.apply(workdir, diffs.get(undone.get(i))) != null) stuck.add(undone.get(i));
            throw new IllegalStateException("nu pot anula modificările răspunsului #" + s + ": " + why
                + (stuck.isEmpty() ? (undone.isEmpty() ? "" : "\nCele anulate deja au fost puse la loc; proiectul a rămas cum era.")
                    : "\nATENȚIE: nu am putut pune la loc modificările răspunsurilor " + refs(stuck) + "; verifică proiectul."));
        }
        java.util.Set<String> big = new java.util.TreeSet<>();
        // The big files are kept next to the saved diff, not in the database: read them from there, as revert does.
        for (int s : undone) big.addAll(saved(s, all.get(s)).big());
        List<Integer> asc = new ArrayList<>(undone);
        java.util.Collections.sort(asc);
        String text = "Utilizatorul a revenit la starea proiectului de dinainte de #" + before
            + ": a anulat, de la cel mai nou, modificările răspunsurilor " + refs(asc)
            + (big.isEmpty() ? "." : "; fișierele mari, neincluse în diff, au rămas: " + String.join(", ", big) + ".");
        int marker = store.atomically(() -> {
            for (int s : asc) store.markReverted(thread, s);
            return store.append(thread, ChatStore.SYSTEM, REVERT, null, "ok", text, null);
        });
        return new Rewind(new Entry(marker, ChatStore.SYSTEM, REVERT, null, true, text, null), asc);
    }

    private static String refs(List<Integer> seqs) {
        List<String> out = new ArrayList<>();
        for (int s : seqs) out.add("#" + s);
        return String.join(", ", out);
    }

    /** Recipients of a revert marker: a system line the agents get as history (others they do not). */
    static final String REVERT = "revert";

    private void saveSteps(int reply, List<Step> steps) {
        try {
            store.saveSteps(thread, reply, steps);
        } catch (Exception e) {
            System.err.println("aibrain-chat: pașii nu au fost salvați: " + e.getMessage());
        }
    }

    /** Keep `ingest` from re-importing the CLI's native transcript (it holds the injected history). */
    private String worktreeNote() { return workdir.equals(root) ? null : workdir.toString(); }

    // ---- checks: the project's command after a turn that changed files, or one given with !cmd ----

    /** Recipients of a check's line: the agents get it as history (what failed, its last lines). */
    static final String CHECK = "check";
    /** Recipients of a settings line: for the user only. */
    static final String SETTING = "setting";
    private static final String CHECK_KEY = "check";

    /** A check started or waiting: its id (the answer's seq, or negative for !cmd) and what it runs. */
    private record CheckRun(int id, String label, long start) {}

    /** Checks of each thread (this process), guarded by ChatEngine.class. */
    private static final Map<Long, List<CheckRun>> CHECKS = new HashMap<>();
    private static final java.util.concurrent.atomic.AtomicInteger MANUAL = new java.util.concurrent.atomic.AtomicInteger();
    private static final ExecutorService CHECK_POOL = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "aibrain-check");
        t.setDaemon(true);
        return t;
    });

    /** The project's check command, or null. */
    public String checkCommand() throws Exception {
        return store.setting(project, CHECK_KEY);
    }

    /** Whether {@code input} is a thread command: {@code /check …} or {@code !command}. */
    public static boolean isCommand(String input) {
        String t = input.strip();
        return t.equals("/check") || t.startsWith("/check ") || t.startsWith("!");
    }

    /**
     * {@code /check} shows the check command, {@code /check off} removes it, {@code /check CMD} sets it;
     * {@code !CMD} runs CMD now in the thread's folder (its line comes when it ends, so this returns null).
     */
    public Entry command(String input) throws Exception {
        String t = input.strip();
        if (t.startsWith("!")) {
            String cmd = t.substring(1).strip();
            if (cmd.isEmpty()) throw new IllegalArgumentException("Scrie comanda după !, de exemplu !git status.");
            CHECK_POOL.execute(check(cmd, null));
            return null;
        }
        if (!isCommand(t)) throw new IllegalArgumentException("nu e o comandă: " + t);
        String arg = t.substring("/check".length()).strip();
        String text;
        if (arg.isEmpty()) {
            String c = checkCommand();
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
        int seq = store.append(thread, ChatStore.SYSTEM, SETTING, null, "ok", text, null);
        return new Entry(seq, ChatStore.SYSTEM, SETTING, null, true, text, null);
    }

    /** The check after answer #reply, registered as running; null when the project has none. */
    private Runnable checkAfter(int reply) {
        try {
            String cmd = checkCommand();
            return cmd == null ? null : check(cmd, reply);
        } catch (Exception e) {
            System.err.println("aibrain-chat: verificarea nu a pornit: " + e.getMessage());
            return null;
        }
    }

    /** Register a check (it shows as running from now) and return what runs it. */
    private Runnable check(String cmd, Integer after) {
        int id = after != null ? after : -MANUAL.incrementAndGet();
        CheckRun c = new CheckRun(id, (after != null ? "verificare după #" + after : "comanda") + ": " + cmd,
            System.currentTimeMillis());
        synchronized (ChatEngine.class) {
            CHECKS.computeIfAbsent(thread, k -> new ArrayList<>()).add(c);
        }
        return () -> {
            try {
                String text;
                String name = after != null ? after + ".check" : "cmd-" + System.currentTimeMillis() + "-" + (-id) + ".check";
                Path out = turnsDir().resolve(String.valueOf(thread)).resolve(name);
                String head = after != null ? "Verificare după #" + after : "Comanda " + cmd;
                try {
                    TurnCheck.Outcome o = TurnCheck.run(workdir, cmd, out);
                    String verdict = o.stopped() != null ? "❌ oprită (" + o.stopped() + ")"
                        : o.ok() ? (after != null ? "✅ trece" : "✅ cod 0") : "❌ " + (after != null ? "pică" : "eșuată") + " (cod " + o.code() + ")";
                    text = head + ": " + verdict + (after != null ? " · " + cmd : "") + " · " + TurnCheck.duration(o.ms())
                        + " · ieșirea: " + out;
                    // A check that passes says so in one line; anything else shows its last lines.
                    if ((!o.ok() || after == null) && !o.tail().isBlank()) text += "\n" + o.tail();
                } catch (Exception e) {
                    text = head + ": ❌ nu a pornit: " + e.getMessage();
                }
                store.append(thread, ChatStore.SYSTEM, CHECK, null, "ok", text, null);
            } catch (Exception e) {
                System.err.println("aibrain-chat: rezultatul verificării nu a fost salvat: " + e.getMessage());
            } finally {
                synchronized (ChatEngine.class) {
                    List<CheckRun> l = CHECKS.get(thread);
                    if (l != null) {
                        l.remove(c);
                        if (l.isEmpty()) CHECKS.remove(thread);
                    }
                    ChatEngine.class.notifyAll();
                }
            }
        };
    }

    /** Wait until no check of this thread runs (the terminal chat shows their lines in order). */
    public void awaitChecks() throws InterruptedException {
        synchronized (ChatEngine.class) {
            while (CHECKS.containsKey(thread)) ChatEngine.class.wait();
        }
    }

    // ---- the topic thread's git (its own worktree and branch) ----

    private void requireWorktree() {
        if (branch == null) throw new IllegalStateException("firul principal nu are branch propriu");
    }

    public ThreadTree.Status gitStatus() throws Exception {
        requireWorktree();
        return ThreadTree.status(root, workdir, branch);
    }

    /** A line in the thread for a git action: the agents get it as history (as an undo line). */
    private Entry gitNote(String text) throws Exception {
        int seq = store.append(thread, ChatStore.SYSTEM, GIT, null, "ok", text, null);
        return new Entry(seq, ChatStore.SYSTEM, GIT, null, true, text, null);
    }

    private void requireIdle(boolean project) throws BusyException {
        if (!projectRuns(workdir).isEmpty()) throw new BusyException("Așteaptă să termine agenții acestui fir.");
        if (project && !projectRuns(root).isEmpty())
            throw new BusyException("Așteaptă să termine agenții de pe firul principal: merge-ul schimbă fișierele lor.");
    }

    public Entry commit(String message) throws Exception {
        requireWorktree();
        requireIdle(false);
        String hash = ThreadTree.commit(workdir, message);
        return gitNote("Commit " + hash + " pe " + branch + ": " + message.strip());
    }

    public Entry update() throws Exception {
        requireWorktree();
        requireIdle(false);
        return gitNote(ThreadTree.update(root, workdir) + ".");
    }

    public Entry merge() throws Exception {
        requireWorktree();
        requireIdle(true);
        return gitNote(ThreadTree.merge(root, workdir, branch) + ".");
    }

    /** Recipients of a git action line (commit, update, merge of a topic thread). */
    static final String GIT = "git";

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
