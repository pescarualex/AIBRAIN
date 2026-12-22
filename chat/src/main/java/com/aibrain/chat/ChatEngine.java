package com.aibrain.chat;

import com.aibrain.chat.Agents.Agent;
import com.aibrain.chat.Agents.Result;
import com.aibrain.chat.ChatStore.AgentState;
import com.aibrain.chat.ChatStore.Message;
import com.aibrain.memory.ChatBridge;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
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

    /** Saved diffs are kept this long, then deleted (the turn's buttons then say so). */
    static final java.time.Duration KEEP_DIFFS = TurnFiles.KEEP;

    /** A saved diff bigger than this is not kept (shown and undone from git while its objects last). */
    static final int MAX_SAVED_DIFF = TurnFiles.maxDiff;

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

    /** One plan-limit window; {@code usedPercent} null: the CLI did not say, which is not 0; {@code resetsAt} in epoch seconds. */
    public record Window(Double usedPercent, int windowMinutes, long resetsAt) {}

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
        this.files = new TurnFiles(thread);
        this.checks = new ThreadChecks(store, project, thread, workdir, files);
        this.changes = new TurnChanges(store, thread, workdir, files);
        this.git = new ThreadGit(store, thread, root, workdir, branch);
    }

    /** The files kept next to this thread's messages: diffs, big-file lists, check outputs. */
    private final TurnFiles files;

    /** The thread's checks and commands. */
    private final ThreadChecks checks;

    /** What the thread's turns changed in the project, and undoing it. */
    private final TurnChanges changes;

    /** A topic thread's commit, update and merge. */
    private final ThreadGit git;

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
        TurnFiles.cleanOnce();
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
            recover(store, -1);
            return new ChatEngine(store, thread, project, t, root, workdir, branch);
        } catch (Exception e) {
            store.close();
            throw e;
        }
    }

    /** An agent's answer in any thread, for notifications: {@code id} grows with every message stored. */
    public record Answer(long id, long thread, String root, String topic, int seq, String agent, boolean ok, String text) {
        /** "Simbo" or "Simbo · cache". */
        public String label() {
            Path name = Path.of(root).getFileName();
            return (name == null ? root : name.toString()) + (topic.isEmpty() ? "" : " · " + topic);
        }
    }

    /**
     * The agents' answers as they are stored, from every thread and every AIBRAIN process (the phone
     * service, a terminal): {@link #next} returns those stored since the last call. Starts after the
     * answers already there. One database connection, kept until closed.
     */
    public static final class AnswerFeed implements AutoCloseable {
        private final ChatStore store;
        private long last;

        public AnswerFeed() throws Exception {
            store = new ChatStore(ChatBridge.open());
            last = store.lastMessageId();
        }

        /** Answers stored since the previous call, oldest first. */
        public List<Answer> next() throws Exception {
            List<Answer> l = store.answersSince(last, 50);
            if (!l.isEmpty()) last = l.get(l.size() - 1).id();
            return l;
        }

        @Override
        public void close() throws Exception {
            store.close();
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
        Map<Integer, String> notes = store.notes(thread);
        for (Message m : msgs) {
            boolean plan = plans.contains(m.seq()) || (m.replyTo() != null && plans.contains(m.replyTo()));
            String note = notes.get(m.seq());
            Entry e = entry(m, !plan ? note : note == null ? PLAN : PLAN + " · " + note);
            List<Step> s = steps.getOrDefault(m.seq(), List.of());
            Changes ch = files.withSaved(m.seq(), changes.get(m.seq()));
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
        Assignment.end(store, thread, null, Assignment.RESET);
        return entry(store.range(thread, marker - 1, marker + 1).get(0), null);
    }

    /**
     * Stop every agent turn of this process, in every thread (and anything they started): the app or
     * the server is closing. Their answers are stored as failed, so the delivered position does not move
     * and nothing is lost. The Stop button stops one thread: {@link #stop()}.
     */
    public static void cancel() {
        // What waited would start as soon as the stopped agents are free: Stop drops it too.
        Agenda.dropQueued();
        Agenda.stop(null, null);
        Agents.cancelAll();
    }

    /** Stop this thread's agents, checks and waiting messages; the other threads keep working. */
    public void stop() {
        stop(null);
    }

    /**
     * Stop {@code agent} (null: every agent and check) in this thread only, also when another AIBRAIN
     * process runs the turn (it notices within {@link TurnProgress#SAVE_MS}). Its answer is stored as failed.
     */
    public void stop(String agent) {
        boolean work = working().stream().anyMatch(a -> agent == null || agent.equals(a));
        Agenda.dropQueued(thread, agent);
        Agenda.stop(thread, agent);
        Agents.cancel(thread, agent);
        try {
            // Kept in the database: another process between two turns of the same work sees it too.
            if (work) Assignment.end(store, thread, agent, Assignment.CANCELLED);
            store.requestStop(thread, agent);
        } catch (Exception e) {
            System.err.println("aibrain-chat: oprirea nu a ajuns la celelalte procese: " + e.getMessage());
        }
    }

    // ---- turns cut short: the process that ran them is gone (see TurnProgress) ----

    /** The heading of an answer whose turn failed after the agent had finished. */
    static final String RECOVERED = "răspuns recuperat; modificările turului nu au fost măsurate";

    /** What a turn cut short answers, before its steps. */
    static final String INTERRUPTED = "Întrerupt: procesul AIBRAIN care rula tura s-a oprit (ultimul semn de viață la %s),"
        + " înainte ca agentul să răspundă. Pașii de mai jos sunt cei făcuți până atunci.%s";

    /**
     * Turn every saved turn whose process is gone ({@code thread < 0}: in any thread) into a failed answer
     * with the steps it had made. The agent's CLI session is kept, so a next message continues it; a CLI
     * left running without its process is stopped (nobody would read its answer). Returns how many.
     */
    static int recover(ChatStore store, long thread) {
        int n = 0;
        try {
            for (ChatStore.Running r : store.running(thread)) {
                if (TurnProgress.alive(r.owner())) continue;
                TurnProgress.find(r.cli()).ifPresent(h -> {
                    h.descendants().forEach(ProcessHandle::destroy);
                    h.destroy();
                });
                String when = lastSign(r.updatedAt());
                String text = String.format(INTERRUPTED, when, r.sessionId() == null ? ""
                    : " Sesiunea agentului e păstrată: scrie-i să continue și reia de unde a rămas.");
                Integer reply = store.atomically(() -> {
                    // Only one process takes it: the row goes in the same transaction as the answer.
                    String answer = store.savedAnswer(r.thread(), r.agent(), r.owner());
                    if (!store.endRunning(r.thread(), r.agent(), r.owner())) return null;
                    int s = store.append(r.thread(), r.agent(), "user", r.seq(), answer == null ? "error" : "ok",
                        answer == null ? text : answer, r.sessionId());
                    if (answer != null) store.saveNote(r.thread(), s, RECOVERED);
                    store.saveSteps(r.thread(), s, r.steps());
                    // The session got message #seq (its prompt held the history before it): continue it.
                    if (r.sessionId() != null) store.saveState(r.thread(), r.agent(), r.sessionId(), r.seq());
                    return s;
                });
                if (reply != null) {
                    n++;
                    Assignment.interrupted(store, r.thread(), r.agent());
                }
            }
        } catch (Exception e) {
            System.err.println("aibrain-chat: turele întrerupte nu au fost recuperate: " + e.getMessage());
        }
        return n;
    }

    /** "22:48" today, else "13.12 22:48", in local time; the raw value when unreadable. */
    private static String lastSign(String utc) {
        try {
            java.time.ZonedDateTime t = java.time.OffsetDateTime.parse(utc).atZoneSameInstant(java.time.ZoneId.systemDefault());
            boolean today = t.toLocalDate().equals(java.time.LocalDate.now());
            return t.format(java.time.format.DateTimeFormatter.ofPattern(today ? "HH:mm" : "dd.MM HH:mm"));
        } catch (Exception e) {
            return String.valueOf(utc);
        }
    }

    /** Turns of this thread that another living AIBRAIN process runs (cut-short ones are recovered first). */
    private List<ChatStore.Running> elsewhere() {
        recover(store, thread);
        List<ChatStore.Running> out = new ArrayList<>();
        try {
            for (ChatStore.Running r : store.running(thread))
                if (!r.owner().equals(TurnProgress.ME) && TurnProgress.alive(r.owner())) out.add(r);
        } catch (Exception e) {
            // unreadable now: this process's view only
        }
        return out;
    }

    /** Refuse a message to an agent that works in this thread from another process (its session runs one turn at a time). */
    private void refuseIfElsewhere(List<String> recipients) throws BusyException {
        for (ChatStore.Running r : elsewhere())
            if (recipients.contains(r.agent()))
                throw new BusyException((r.agent().equals("claude") ? "Claude" : "Codex") + " lucrează la acest fir din altă"
                    + " aplicație AIBRAIN (telefon, desktop sau terminal): așteaptă răspunsul sau apasă Stop.");
    }

    // ---- the queue: messages to agents that work, sent by themselves when they are free (see Agenda) ----

    /** A message waiting in the queue: its id, recipients, text; starting once its agents are taken. */
    public record Queued(int id, List<String> recipients, String text, boolean starting) {}

    /** A waiting message goes now, through an engine of its own (the one that queued it may be closed). */
    static void sendQueued(long thread, Agenda.QueuedMessage q, Map<String, TurnRun> runs) {
        try (ChatEngine e = open(q.root, q.topic)) {
            e.sendClaimed(q.route, new Listener() {
                @Override public void sent(Entry message) { Agenda.unqueue(thread, q); }
                @Override public void reply(Entry reply) {}
            }, runs);
        } catch (Exception ex) {
            System.err.println("aibrain-chat: mesajul din coadă nu a plecat: " + ex.getMessage());
        } finally {
            Agenda.unqueue(thread, q);
            for (Map.Entry<String, TurnRun> r : runs.entrySet()) Agenda.release(thread, r.getKey(), r.getValue());
        }
    }

    /** This thread's waiting messages, in order. */
    public List<Queued> queued() {
        return Agenda.queued(thread);
    }

    /** Take a waiting message out of the queue; false when it is not there (sent or dropped already). */
    public boolean cancelQueued(int id) throws BusyException {
        return Agenda.cancelQueued(thread, id);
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

    /** The router's figures for this project, shown under the usage cards. */
    public List<RouterCard.Section> routerCard() throws Exception {
        return RouterCard.of(store, project, java.time.Instant.now());
    }

    /** Whether the router works in this project, for the top of its card. */
    public RouterCard.State routerState() throws Exception {
        return RouterCard.state(store, project);
    }

    /** The thread's journal (what is open, decided and done), for the panel; empty until the router keeps one. */
    public List<RouterCard.Section> journalCard() throws Exception {
        return Journal.card(store, thread);
    }

    /** A message to an agent that is still working on an earlier one: its CLI session runs one turn at a time. */
    public static final class BusyException extends Exception {
        public BusyException(String message) { super(message); }
    }

    /** Most steps kept per turn; a long turn keeps its first ones and says how many came after. */
    static final int MAX_STEPS = 400;

    /** Agents of this thread working now: on a turn of this process or of another AIBRAIN process. */
    public List<String> working() {
        List<String> mine = Agenda.working(thread);
        List<ChatStore.Running> other = elsewhere();
        if (other.isEmpty()) return mine;
        List<String> out = new ArrayList<>();
        for (String a : AGENTS)
            if (mine.contains(a) || other.stream().anyMatch(r -> r.agent().equals(a))) out.add(a);
        return out;
    }

    /** Agents of this thread working on a turn of this process (they stop when it ends). */
    public List<String> workingHere() {
        return Agenda.working(thread);
    }

    /** What the working agents of this thread have done so far (turns started in this process). */
    public List<Live> live() {
        List<Live> out = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (String a : AGENTS) {
            TurnRun r = Agenda.run(thread, a);
            if (r != null && r.seq > 0) out.add(new Live(a, r.seq, now - r.start, r.snapshot()));
        }
        // Turns another process runs (the phone service, a terminal): as last saved.
        for (ChatStore.Running r : elsewhere()) {
            long since;
            try {
                since = java.time.OffsetDateTime.parse(r.startedAt()).toInstant().toEpochMilli();
            } catch (Exception e) {
                since = now;
            }
            out.add(new Live(r.agent(), r.seq(), Math.max(0, now - since), r.steps()));
        }
        for (Agenda.CheckRun c : Agenda.checks(thread))
            out.add(new Live(CHECK, c.id(), now - c.start(), List.of(new Step("note", c.label()))));
        return out;
    }

    /** Why a message to {@code recipients} cannot go now (Romanian), or null when it can. */
    public String busyMessage(List<String> recipients) {
        return Agenda.busyMessage(thread, recipients);
    }

    /**
     * One user message to one or both agents. Every prompt is built before any agent
     * starts, from messages older than this one, so {@code @both} agents get the same history.
     * An agent of the thread that is not among the recipients may be working on an earlier message
     * meanwhile; a recipient that is still working makes this throw {@link BusyException} before
     * anything is stored.
     */
    public void send(Route route, Listener listener) throws Exception {
        refuseIfElsewhere(route.recipients());
        send(new Claim(0, Agenda.claim(thread, workdir, route.recipients())), route, listener);
    }

    /** The agents taken for a message ({@link #claimOrQueue}), or the id of the message put in the queue. */
    public static final class Claim {
        private final int queued;
        private final Map<String, TurnRun> runs;

        private Claim(int queued, Map<String, TurnRun> runs) {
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
        refuseIfElsewhere(route.recipients());
        Agenda.Taken t = Agenda.claimOrQueue(thread, route, root, topic, workdir);
        return new Claim(t.queued(), t.runs());
    }

    /** Send a message whose agents {@link #claimOrQueue} took; frees them at the end. */
    public void send(Claim claim, Route route, Listener listener) throws Exception {
        if (claim.queued > 0) throw new IllegalStateException("mesajul e în coadă");
        try {
            sendClaimed(route, listener, claim.runs);
        } finally {
            for (Map.Entry<String, TurnRun> e : claim.runs.entrySet()) Agenda.release(thread, e.getKey(), e.getValue());   // no-op when already free
        }
    }

    private void sendClaimed(Route route, Listener listener, Map<String, TurnRun> runs) throws Exception {
        List<String> recipients = route.recipients();
        String text = route.text();
        // Marked with the message: every screen shows it as a plan from the start.
        int seq = store.atomically(() -> {
            int s = store.append(thread, "user", String.join(",", recipients), null, "ok", text, null);
            if (route.plan()) store.markPlan(thread, s);
            return s;
        });
        // A task over its budget: nothing is routed or started.
        String spent = Telemetry.overBudget(store, project, thread);
        if (spent != null) {
            listener.sent(new Entry(seq, "user", String.join(",", recipients), null, true, text, route.plan() ? PLAN : null));
            refuse(recipients, seq, spent, listener);
            return;
        }
        for (String name : recipients) {
            TurnRun r = Agenda.run(thread, name);
            if (r != null) r.seq = seq;
        }
        // Before the router: reading the message may take it a few seconds.
        listener.sent(new Entry(seq, "user", String.join(",", recipients), null, true, text, route.plan() ? PLAN : null));
        // What the router decided per agent; empty when it is off.
        Map<String, RouterShadow.Routed> routed;
        try {
            routed = RouterShadow.route(store, project, thread, workdir, seq, text, route.plan(), recipients);
        } catch (LotReader.Stopped stopped) {
            refuse(recipients, seq, stopped.getMessage(), listener);
            return;
        }
        String asked = route.plan() ? PLAN_NOTE + text : text;
        List<Runnable> tasks = new ArrayList<>();
        Exception failed = null;
        try {
            for (String name : recipients) {
                RouterShadow.Routed router = routed.get(name);
                if (router != null && router.refused() != null) {
                    refuse(List.of(name), seq, router.refused(), listener);
                    continue;
                }
                Agent agent = Agents.byName(name, router == null ? List.of() : router.flags());
                AgentState state = store.state(thread, name);
                boolean fresh = state.sessionId() == null;
                Prompts.Built built = Prompts.build(store, thread, name, project, root.toString(), worktreeNote(), branch, seq, asked,
                    recipients, fresh, state.deliveredSeq(), fresh ? journal(router, seq, name) : null);
                TurnRun mine = runs.get(name);
                Prompts.Built prompt = hinted(built, router);
                tasks.add(() -> {
                    Entry reply;
                    try {
                        reply = runAgent(agent, seq, asked, recipients, state, prompt, route.plan(), router, false);
                    } catch (Throwable t) {
                        // Errors too (out of memory): a message never stays without an answer.
                        reply = unstored(name, seq, t);
                    }
                    Went went = goOn(name, mine, reply, router, route.plan(), listener);
                    Entry done = went.last(), changed = went.changed();
                    // Counted as running before the agent is free: "nobody works" comes with the check's line.
                    Runnable check = changed != null ? checks.after(changed.seq(), went.routed()) : null;
                    // Shown first, then free: a message to this agent sent right after its answer is accepted.
                    try {
                        if (!went.shown()) listener.reply(done);
                        if (went.said() != null) listener.reply(went.said());
                    } finally {
                        Agenda.release(thread, name, went.run());
                    }
                    finished(done);
                    if (check != null) ThreadChecks.start(check);
                });
            }
        } catch (Exception e) {
            failed = e;
        }
        if (failed != null) {
            // The message is stored: answer it with a failure per agent, so the thread never has a silent gap.
            refuse(recipients, seq, "nu am putut pregăti mesajul pentru agent: " + failed.getMessage(), listener);
            return;
        }
        if (tasks.isEmpty()) return;     // every recipient was refused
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

    /** What came of a message: the last answer, the last one that changed files, whether a cheaper model wrote any, the
     *  turn that holds the agent now, and the line that says why the work stops here (null: nothing to say). */
    private record Went(Entry last, Entry changed, boolean routed, TurnRun run, Entry said, boolean shown) {}

    /** Recipients of the line before a turn AIBRAIN starts by itself; the agent's name follows. */
    static final String AUTO = "auto:";
    /** Longest it waits for the other agent to finish in the same folder. */
    private static final long WAIT_MS = 2 * 3600_000L;

    /**
     * After an answer that leaves the work unfinished the agent goes on, a few times and inside the work's budget (see
     * {@link Recovery}). It keeps the agent, so a message of the user waits its turn, and goes first.
     */
    private Went goOn(String name, TurnRun run, Entry reply, RouterShadow.Routed router, boolean plan, Listener listener) {
        Entry changed = reply.changes() != null && reply.seq() > 0 ? reply : null, said = null;
        boolean routed = router != null && router.routed(), shown = false;
        try {
            while (!plan && reply.seq() > 0 && router != null && router.adaptive() && router.counts() && router.work() != null) {
                Assignment a = Assignment.load(store, router.work().id);
                if (a == null) break;
                Recovery.Next next = Recovery.next(a, RouterShadow.limits(store, project), fullest(name), router.routed() && !a.preferred(), Recovery.destructive(reply.steps()));
                String spent = next.move() == Recovery.Move.STOP ? null : Telemetry.overBudget(store, project, thread);
                if (spent != null) next = new Recovery.Next(Recovery.Move.STOP, "Nu continui singur: " + spent);
                if (next.move() != Recovery.Move.STOP && (run.stopped || Agenda.awaits(thread, name))) break;
                if (next.reason() != null && !next.reason().equals(a.explain)) {
                    a.explain = next.reason();
                    a.saveUnlessStopped(store);
                }
                if (next.move() == Recovery.Move.STOP) {
                    if (next.reason() != null) said = line(SETTING, ThreadHtml.name(name) + ": " + next.reason());
                    break;
                }
                TurnRun following = new TurnRun();
                if (!Agenda.replace(thread, name, run, following)) break;
                run = following;
                listener.reply(reply);
                shown = true;
                if (!Agenda.alone(thread, name, workdir, run, WAIT_MS)) break;
                // A process that died here may have left its agent working: it is stopped before another one starts.
                recover(store, -1);
                // Read again: the user may have stopped the work meanwhile, from another process too.
                a = Assignment.load(store, a.id);
                Assignment now = Assignment.current(store, thread, name);
                if (a == null || !a.open() || now == null || now.id != a.id || run.stopped) break;
                if (next.move() == Recovery.Move.ESCALATE) RouterShadow.escalate(store, thread, reply.replyTo(), a);
                a.continuations++;
                a.saveUnlessStopped(store);
                Entry marker = line(AUTO + name, "Continuare automată " + a.continuations + " din " + RouterShadow.limits(store, project).times()
                    + " pentru " + ThreadHtml.name(name) + ": " + next.reason() + (a.remaining == null ? "." : ". Rămâne: " + a.remaining));
                run.seq = marker.seq();
                listener.reply(marker);
                String text = task(a);
                List<String> to = List.of(name);
                router = RouterShadow.route(store, project, thread, workdir, marker.seq(), text, false, to, true).get(name);
                if (router != null && router.refused() != null) {
                    said = line(SETTING, ThreadHtml.name(name) + ": " + router.refused());
                    break;
                }
                AgentState state = store.state(thread, name);
                boolean fresh = state.sessionId() == null;
                Prompts.Built built = Prompts.automatic(hinted(Prompts.build(store, thread, name, project, root.toString(), worktreeNote(), branch, marker.seq(), text,
                    to, fresh, state.deliveredSeq(), fresh ? journal(router, marker.seq(), name) : null), router), marker.seq());
                reply = runAgent(Agents.byName(name, router == null ? List.of() : router.flags()), marker.seq(), text, to, state, built, false, router, true);
                shown = false;
                if (reply.changes() != null && reply.seq() > 0) changed = reply;
                routed |= router != null && router.routed();
            }
        } catch (LotReader.Stopped | InterruptedException e) {
            // stopped by the user: the last answer stands
        } catch (java.io.IOException e) {
            // Whether another process works in the folder cannot be known: nothing starts by itself.
            said = quiet(name, "Nu continui singur: nu pot verifica dacă folderul e folosit de alt proces AIBRAIN (" + e.getMessage() + "). Scrie „continuă” ca să meargă mai departe.");
        } catch (Exception e) {
            System.err.println("aibrain-chat: lucrarea nu a continuat singură: " + e.getMessage());
        }
        return new Went(reply, changed, routed, run, said, shown);
    }

    /** What the agent is told when it goes on by itself. */
    private static String task(Assignment a) {
        return "Go on with the work under way until it is complete: " + a.objective + "\n"
            + (a.remaining == null ? "" : "Left, as you said: " + a.remaining + "\n")
            + (a.needs == null ? "" : "Not approved: " + a.needs + ". Do only this: " + a.can + "\n")
            + (a.orders.isEmpty() || a.needs != null ? "" : "Outside the project's files the user ordered only this, in these words: «" + String.join("»; «", a.orders) + "». Nothing else there, and no other target.\n")
            + (a.checks == TurnOutcome.Checks.PASS || a.checks == TurnOutcome.Checks.NONE ? "" : "Verification still required (" + a.checks + ").\n")
            + (a.limitClaimed ? "You named an execution limit; AIBRAIN saw your turn end normally and has no limit that stopped it.\n" : "")
            + "Look first at the state of the files. Do only what the user has authorized. Do not repeat a push, a deploy, an installation, a virtual machine run or"
            + " another operation outside the project before you check whether it has already happened, and do not start again a command that may still be running."
            + " If you need a permission or a decision, stop and name it.";
    }

    private Entry quiet(String name, String text) {
        try {
            return line(SETTING, ThreadHtml.name(name) + ": " + text);
        } catch (Exception e) {
            System.err.println("aibrain-chat: " + text);
            return null;
        }
    }

    private Entry line(String recipients, String text) throws Exception {
        return new Entry(store.append(thread, ChatStore.SYSTEM, recipients, null, "ok", text, null), ChatStore.SYSTEM, recipients, null, true, text, null);
    }

    /** The fullest window of the agent's plan, in percent; null when not known. */
    private Double fullest(String name) throws Exception {
        AgentUsage u = store.usage(thread, name);
        Limits l = u == null || u.last() == null ? null : u.last().limits();
        if (l == null) return null;
        Double most = null;
        for (Window w : new Window[]{l.primary(), l.secondary()})
            if (w != null && w.usedPercent() != null && (most == null || w.usedPercent() > most)) most = w.usedPercent();
        return most;
    }

    /** Answer a stored message with the same failure for every recipient. */
    private void refuse(List<String> recipients, int seq, String why, Listener listener) throws Exception {
        for (String name : recipients) {
            int reply = store.append(thread, name, "user", seq, "error", why, null);
            Entry e = new Entry(reply, name, "user", seq, false, why, null);
            listener.reply(e);
            finished(e);
        }
    }

    /** The turn broke before its answer was stored: the answer the agent had given, else what went wrong. */
    private Entry unstored(String name, int seq, Throwable why) {
        System.err.println("aibrain-chat: turul #" + seq + " (" + name + ") s-a oprit neașteptat: " + why);
        try {
            return store.atomically(() -> {
                String answer = store.savedAnswer(thread, name, TurnProgress.ME);
                String session = null;
                List<Step> steps = List.of();
                for (ChatStore.Running r : store.running(thread))
                    if (r.agent().equals(name) && r.owner().equals(TurnProgress.ME)) {
                        session = r.sessionId();
                        steps = r.steps();
                    }
                store.endRunning(thread, name, TurnProgress.ME);
                String text = answer != null ? answer : "eroare în AIBRAIN, nu în agent: " + why + ". Scrie-i să continue.";
                int reply = store.append(thread, name, "user", seq, answer != null ? "ok" : "error", text, session);
                saveSteps(reply, steps);
                if (answer != null) store.saveNote(thread, reply, RECOVERED);
                if (session != null) store.saveState(thread, name, session, seq);
                return new Entry(reply, name, "user", seq, answer != null, text, answer != null ? RECOVERED : null, steps, null);
            });
        } catch (Throwable t) {
            return new Entry(0, name, "user", seq, false, "nu am putut salva răspunsul: " + t, null);
        }
    }

    // ---- the model router and telemetry ----

    /** "adaptive" (the default), "shadow" or "off" for this project. */
    public String routerMode() throws Exception {
        return RouterShadow.mode(store, project);
    }

    public void setRouterMode(String mode) throws Exception {
        RouterShadow.setMode(store, project, mode);
    }

    /** The recorded shadow decisions of this thread, as JSON. */
    public List<String> shadowRoutes() throws Exception {
        return store.routes(thread);
    }

    private Entry runAgent(Agent agent, int seq, String text, List<String> recipients, AgentState state, Prompts.Built built,
                           boolean plan, RouterShadow.Routed router, boolean auto) {
        String name = agent.name();
        String note = router == null ? null : router.label();
        Result r;
        TurnRun live = Agenda.run(thread, name);
        TurnRun steps = live != null ? live : new TurnRun();
        Consumer<Step> onStep = s -> {
            String t = s.kind().equals("note") ? TurnOutcome.strip(s.text()) : s.text();
            if (!t.isBlank()) steps.add(t.equals(s.text()) ? s : new Step(s.kind(), t));
        };
        TurnGit.Snap before = TurnGit.snapshot(workdir);
        // Saved while it works: a turn cut short by the end of this process is not lost (see recover).
        Agents.Owner owner = new Agents.Owner(thread, name);
        owner.found = new Findings(workdir);
        TurnProgress progress = TurnProgress.start(store, thread, name, seq, steps, owner);
        String[] started = {null};
        Consumer<String> onSession = sid -> {
            exclude(name, sid);
            started[0] = sid;
            progress.session(sid);
        };
        long began = System.nanoTime();
        Agents.OWNER.set(owner);
        // The router ends a session that has grown large: the work goes on in a new one, from the thread's journal.
        boolean renewed = router != null && router.renew() > 0 && state.sessionId() != null;
        String session = renewed ? null : state.sessionId();
        if (renewed) {
            try {
                String shown = Journal.text(store, thread, false);
                steps.first(new Step(SESSION, "Sesiune nouă: cea veche ajunsese la " + UsageText.tokens(router.renew()) + " tokeni"
                    + (shown.isEmpty() ? "" : "\n" + shown)));
                built = hinted(Prompts.build(store, thread, name, project, root.toString(), worktreeNote(), branch, seq, text,
                    recipients, true, state.deliveredSeq(), journal(router, seq, name)), router);
                if (auto) built = Prompts.automatic(built, seq);
            } catch (Exception e) {
                // The prompt could not be built: the old session is still there, with its own.
                System.err.println("aibrain-chat: sesiunea nouă nu a pornit: " + e.getMessage());
                steps.first(new Step("note", "Sesiunea nouă nu a pornit; merg mai departe în cea veche."));
                renewed = false;
                session = state.sessionId();
            }
        }
        long measured = Telemetry.start(store, project, thread, seq, name, session,
            router == null ? null : router.micros(), router == null ? null : router.meant());
        int escalations = router != null && router.escalated() ? 1 : 0;
        boolean retried = false;
        long from = Execution.size(name, session);
        String sent = built.text();       // what tells this turn from every other in the session's file
        try {
            if (steps.stopped) throw new IllegalStateException(Agents.STOPPED_BY_USER);
            r = agent.run(session, sent, workdir, onSession, onStep, plan);
            if (!r.ok() && r.sessionMissing()) {
                // The CLI no longer knows the stored session: start a new one with a limited recent history.
                note = "sesiune nouă (cea veche nu mai există)" + (note == null ? "" : " · " + note);
                retried = true;
                Prompts.Built again = Prompts.build(store, thread, name, project, root.toString(), worktreeNote(), branch, seq, text,
                    recipients, true, 0, journal(router, seq, name));
                Prompts.Built whole = hinted(again, router);
                sent = (auto ? Prompts.automatic(whole, seq) : whole).text();
                r = agent.run(null, sent, workdir, onSession, onStep, plan);
            }
        } catch (Exception | OutOfMemoryError e) {
            r = new Result(false, null, null, String.valueOf(e.getMessage()), false);
        } finally {
            Agents.OWNER.remove();
            progress.close();
        }
        long took = (System.nanoTime() - began) / 1_000_000;
        String told = r.text();     // with the line for AIBRAIN, which nobody else sees
        if (told != null) {
            String clean = TurnOutcome.strip(told);
            if (!clean.equals(told)) r = new Result(r.ok(), r.sessionId(), clean.isBlank() ? Agents.EMPTY : clean, r.error(), r.sessionMissing(), r.usage(), r.tokens());
        }
        String in = r.sessionId() != null ? r.sessionId() : started[0];
        Execution.Checked ran = verified(name, router, Execution.ran(name, in, in != null && in.equals(session) ? from : 0, sent));
        Execution.Seen seen = ran.seen();
        if (Execution.MISMATCH.equals(ran.verdict()))
            note = (note == null ? "" : note + " · ") + "⚠ a rulat pe " + seen.model() + (seen.effort() == null ? "" : " " + seen.effort()) + ", nu pe ce era cerut";
        List<Step> done = steps.finished(r.ok() ? r.text() : null);
        if (r.ok()) {
            try {
                store.saveAnswer(thread, name, TurnProgress.ME, r.sessionId(), r.text());
            } catch (Exception e) {
                System.err.println("aibrain-chat: răspunsul nu a fost păstrat înainte de măsurare: " + e.getMessage());
            }
        }
        TurnChanges.Turn turn = changes.measure(before, steps.overlap);
        Changes changes = turn == null ? null : turn.changes();
        // Recorded after the answer is stored, so measuring never delays it.
        boolean resumed = session != null && !retried;
        boolean again = retried;
        Integer files = changes == null ? null : changes.files();
        Result outcome = r;
        // Cut short in its new session: what it did there is in that one, so the next turn goes on in it.
        String cut = renewed && !r.ok() && done.size() > 1 ? started[0] : null;
        Assignment work = router != null && router.counts() ? router.work() : null;
        TurnOutcome left = TurnOutcome.of(r.ok(), told, r.error(), plan, files != null && checked(router), work != null && work.kind == Router.Kind.REVIEW, work == null ? List.of() : work.orders);
        if (work != null && left.state() == TurnOutcome.State.PARTIAL) note = (note == null ? "" : note + " · ") + "lucrare neterminată";
        if (work != null && left.limitClaimed()) note = (note == null ? "" : note + " · ") + "limita invocată e neverificată: turul s-a încheiat normal";
        Runnable record = () -> {
            Telemetry.finish(store, measured, name, outcome, took, again, resumed, files, escalations);
            Telemetry.judged(store, measured, left, ran);
            if (work == null) return;
            try {
                java.util.Set<String> found = owner.found.seen();
                work.ended(left, told, files, Telemetry.used(store, measured), found == null ? null : new Assignment.Evidence(found, turn == null ? null : Assignment.change(turn.diff())));
                work.saveUnlessStopped(store);
            } catch (Exception e) {
                System.err.println("aibrain-chat: starea lucrării nu a fost salvată: " + e.getMessage());
            }
        };
        try {
            final Result res = r;
            final String said = note;
            // One transaction: another screen sees the answer with its steps, changes and saved diff.
            Object[] saved = store.atomically(() -> {
                store.endRunning(thread, name, TurnProgress.ME);
                int reply = store.append(thread, name, "user", seq, res.ok() ? "ok" : "error",
                    res.ok() ? res.text() : res.error(), res.sessionId());
                saveSteps(reply, done);
                if (said != null) store.saveNote(thread, reply, said);   // every screen reads it from here
                Changes ch = this.changes.save(reply, turn);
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
                } else if (cut != null) {
                    store.saveState(thread, name, cut, seq);
                }
                return new Object[]{reply, ch};
            });
            int reply = (Integer) saved[0];
            record.run();
            Telemetry.replied(store, measured, reply);
            if (router != null && router.adaptive()) Journal.later(thread, name);
            changes = (Changes) saved[1];
            String shown = plan ? (note == null ? PLAN : PLAN + " · " + note) : note;
            return new Entry(reply, name, "user", seq, r.ok(), r.ok() ? r.text() : r.error(), shown, done, changes);
        } catch (Exception e) {
            record.run();
            try {
                store.endRunning(thread, name, TurnProgress.ME);   // shown below; the next open would show it as cut short
            } catch (Exception ignore) {
                // the database is gone
            }
            return new Entry(0, name, "user", seq, false, "nu am putut salva răspunsul: " + e.getMessage()
                + (r.ok() ? "\n" + r.text() : ""), note);
        }
    }

    /** Whether the project's check runs after a turn that changes files. */
    private boolean checked(RouterShadow.Routed router) {
        try {
            return (router != null && router.routed() ? ThreadChecks.command(store, project, workdir) : checks.command()) != null;
        } catch (Exception e) {
            return false;
        }
    }

    private static Execution.Checked verified(String name, RouterShadow.Routed router, List<Execution.Seen> ran) {
        try {
            String launched = router == null || router.meant() == null ? "" : router.meant().launched();
            int at = launched.lastIndexOf(' ');
            Router.Step named = at < 0 ? null : new Router.Step(launched.substring(0, at), launched.substring(at + 1), false, false);
            String[] written = Agents.written(name);
            return Execution.check(named, named != null, written[0], written[1], ran);
        } catch (Exception e) {
            return new Execution.Checked(null, Execution.UNVERIFIED);
        }
    }

    /** What a new session starts from: the work under way and the thread's journal, where the router keeps one; else null. */
    private String journal(RouterShadow.Routed router, int seq, String agent) throws Exception {
        if (router == null || !router.adaptive()) return null;
        Assignment a = router.work();
        String work = a != null && a.turns > 0 && a.seq != seq ? a.handover() : "";
        if (work.isEmpty() && Journal.text(store, thread, true).isEmpty()) return null;
        int behind = Journal.behind(store, thread, seq);
        return work + (behind == 0 ? "" : "The journal below is " + behind + " answer(s) behind: the last exchanges and the files say more than it does.\n")
            + Journal.handover(store, thread, workdir, seq);
    }

    /** The router's hints for a turn it has a part in. */
    private static Prompts.Built hinted(Prompts.Built b, RouterShadow.Routed router) {
        if (router == null) return b;
        Prompts.Built out = router.adaptive() ? Prompts.thrifty(b) : b;
        if (router.adaptive() && router.counts() && router.work() != null) out = Prompts.followed(out);
        return router.routed() ? Prompts.routed(out) : out;
    }

    /** Kind of the first step of a turn that started a new session by itself: a title, then the journal it starts from. */
    static final String SESSION = "session";

    /** The unified diff of what the turn answered by #seq changed in the project. */
    public String diff(int seq) throws Exception {
        return changes.diff(seq);
    }

    /**
     * Undo in the project what the turn answered by #seq changed (its diff in reverse), only when
     * those files have not changed since. A marker in the thread records it, and the agents see it
     * as history. Throws with the reason (Romanian) when it cannot.
     */
    public Entry revert(int seq) throws Exception {
        return changes.revert(seq);
    }

    /** A rewind: its line in the thread and the answers whose changes it undid. */
    public record Rewind(Entry marker, List<Integer> reverted) {}

    /**
     * Back to the project as it was before message #{@code before}: the changes of every later turn
     * not undone yet are undone, newest first. When one cannot be undone (its files changed since),
     * the ones already undone are put back and nothing changes. One line in the thread records it.
     */
    public Rewind rewind(int before) throws Exception {
        return changes.rewind(before);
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
    /** The project's check command, or null. */
    public String checkCommand() throws Exception {
        return checks.command();
    }

    /** Whether {@code input} is a thread command: {@code /check …} or {@code !command}. */
    public static boolean isCommand(String input) {
        String t = input.strip();
        return t.equals("/check") || t.startsWith("/check ") || t.startsWith("!") || Telemetry.isCommand(t);
    }

    /**
     * {@code /check} shows the check command, {@code /check off} removes it, {@code /check CMD} sets it;
     * {@code !CMD} runs CMD now in the thread's folder (its line comes when it ends, so this returns null).
     */
    public Entry command(String input) throws Exception {
        if (!Telemetry.isCommand(input.strip())) return checks.command(input);
        String text = Telemetry.command(store, project, thread, workdir, input.strip());
        int seq = store.append(thread, ChatStore.SYSTEM, SETTING, null, "ok", text, null);
        return new Entry(seq, ChatStore.SYSTEM, SETTING, null, true, text, null);
    }

    /** Wait until no check of this thread runs (the terminal chat shows their lines in order). */
    public void awaitChecks() throws InterruptedException {
        checks.await();
    }

    // ---- the topic thread's git (its own worktree and branch, see ThreadGit) ----

    public ThreadTree.Status gitStatus() throws Exception {
        return git.status();
    }

    public Entry commit(String message) throws Exception {
        return git.commit(message);
    }

    public Entry update() throws Exception {
        return git.update();
    }

    public Entry merge() throws Exception {
        return git.merge();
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
