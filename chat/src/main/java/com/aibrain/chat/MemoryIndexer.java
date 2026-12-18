package com.aibrain.chat;

import com.aibrain.memory.ChatBridge;
import com.aibrain.memory.ChatBridge.Message;
import com.aibrain.memory.ChatBridge.Pending;
import com.aibrain.memory.ChatBridge.Topic;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The memory kept up to date without anyone asking: the sessions of Claude Code, Codex and the chat are
 * imported, the small model (Luna, on Codex's quota) splits the new ones into topics, and local Ollama
 * makes their vectors. It runs once an hour while no agent works, or at once from the card's button.
 *
 * <p>The desktop app and the phone's service may both run it: a lock on {@code ~/.aibrain/index.lock}
 * lets one at a time, and its state is kept in the database's meta table, so each card shows it.
 *
 * <p>Topics are redone only from where a session changed, and a long one goes to the model in windows:
 * of each window but the last, the last topic is left out and the next window starts with it.
 */
public final class MemoryIndexer {

    static final String KEY = "chat.index";
    static final Duration EVERY = Duration.ofHours(1);
    /** Sessions per run: a long backlog goes over several runs. */
    static final int PER_RUN = 40;
    /** About 6k tokens of conversation per call. */
    static final int WINDOW = 24_000;
    private static final int USER_CHARS = 700, ANSWER_CHARS = 350, FAILURES = 3;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final AtomicBoolean RUNNING = new AtomicBoolean();
    private static final java.util.concurrent.atomic.AtomicLong CHANGES = new java.util.concurrent.atomic.AtomicLong();

    /** Grows at every step of a run in this process: the phone's page redraws the card when it moves. */
    public static long changes() {
        return CHANGES.get();
    }
    private static ScheduledExecutorService timer;

    static final String PROMPT = """
        You split one conversation into topics. Below are the messages of %s (the user), each with its [seq], and after \
        each one the start of the assistant's last answer before %s wrote again. Split the conversation into its topics, \
        in order. A topic is a stretch about one subject or one piece of work; a new topic starts where %s moves to a \
        different subject or task, not at every follow-up. For each topic give:
        - topic: a short title (3-8 words)
        - summary: one sentence that says what was done or decided and how it ended (what was found, built, fixed, \
        left open), from the assistant's answers, not only what was asked. Call the user %s and write about the \
        assistant in the third person, never as "I" or "we".
        Write the titles and summaries in the language %s writes in, never in another one.
        - start_seq: the [seq] of the user's first message of the topic
        Answer with a JSON array only: [{"topic":"...","summary":"...","start_seq":0}, ...]

        <conversation>
        %s</conversation>
        """;

    // ---------------------------------------------------------------- when

    /** Start the hourly runs of this process (once; AIBRAIN_AUTO_INDEX=off: never). */
    public static synchronized void schedule() {
        if (timer != null || "off".equalsIgnoreCase(System.getenv("AIBRAIN_AUTO_INDEX"))) return;
        timer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "aibrain-memory-index");
            t.setDaemon(true);
            return t;
        });
        timer.scheduleWithFixedDelay(() -> {
            try {
                if (due() && idle()) run(false);
            } catch (Throwable ignore) {
                // the next check tries again
            }
        }, 2, 5, TimeUnit.MINUTES);
    }

    /** The button: a run now, in the background. Says what happened, for the card's line. */
    public static String start() {
        if (running()) return "Indexarea rulează deja.";
        Thread t = new Thread(() -> {
            try {
                run(true);
            } catch (Throwable ignore) {
                // its state says what went wrong
            }
        }, "aibrain-memory-index-now");
        t.setDaemon(true);
        t.start();
        return "Indexarea a pornit.";
    }

    static boolean due() throws Exception {
        String last = state().path("started").asText("");
        return last.isEmpty() || Duration.between(Instant.parse(last), Instant.now()).compareTo(EVERY) >= 0;
    }

    /** No agent works, in any of the apps. */
    static boolean idle() {
        try (Connection c = ChatBridge.open(); Statement st = c.createStatement();
             ResultSet r = st.executeQuery("SELECT count(*) FROM chat_running")) {
            return r.next() && r.getLong(1) == 0;
        } catch (Exception e) {
            return true;   // no chat tables yet
        }
    }

    /** This process or another one runs it. */
    public static boolean running() {
        if (RUNNING.get()) return true;
        try (FileChannel ch = FileChannel.open(lockFile(), StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            FileLock l = ch.tryLock();
            if (l == null) return true;
            l.release();
            return false;
        } catch (OverlappingFileLockException e) {
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static Path lockFile() throws Exception {
        Path dir = ChatBridge.dbPath().toAbsolutePath().getParent();
        Files.createDirectories(dir);
        return dir.resolve("index.lock");
    }

    // ---------------------------------------------------------------- the run

    /** One run; false when another one holds the lock. */
    static boolean run(boolean byHand) throws Exception {
        if (!RUNNING.compareAndSet(false, true)) return false;
        try (FileChannel ch = FileChannel.open(lockFile(), StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            FileLock lock;
            try {
                lock = ch.tryLock();
            } catch (OverlappingFileLockException e) {
                lock = null;
            }
            if (lock == null) return false;
            try {
                work(byHand);
            } finally {
                lock.release();
            }
            return true;
        } finally {
            RUNNING.set(false);
        }
    }

    private static void work(boolean byHand) throws Exception {
        ObjectNode s = JSON.createObjectNode();
        s.put("started", Instant.now().toString());
        s.put("byHand", byHand);
        step(s, "import");
        int added = 0, topics = 0, done = 0, failed = 0;
        String error = null;
        try {
            added = ChatBridge.ingest()[0];
            List<Pending> todo = ChatBridge.pending(PER_RUN);
            s.put("total", todo.size());
            for (Pending p : todo) {
                step(s.put("done", done), "subiecte " + (done + 1) + "/" + todo.size());
                try {
                    topics += split(p);
                    failed = 0;
                } catch (Exception e) {
                    error = "sesiunea " + p.session() + ": " + e.getMessage();
                    if (++failed >= FAILURES) break;   // the model is out of reach or of quota
                }
                done++;
            }
            s.put("done", done);
            s.put("semantic", semantic(s));
        } catch (Exception e) {
            error = String.valueOf(e.getMessage());
        }
        s.put("added", added);
        s.put("topics", topics);
        if (error != null) s.put("error", error.length() > 300 ? error.substring(0, 299) + "…" : error);
        s.put("finished", Instant.now().toString());
        s.remove("step");
        ChatBridge.meta(KEY, s.toString());
        CHANGES.incrementAndGet();
    }

    private static void step(ObjectNode s, String step) throws Exception {
        s.put("step", step);
        ChatBridge.meta(KEY, s.toString());
        CHANGES.incrementAndGet();
    }

    /** The vectors: only with Ollama up and memory to spare (a heavy job at a time on this laptop). */
    private static String semantic(ObjectNode s) throws Exception {
        if ("off".equalsIgnoreCase(System.getenv("AIBRAIN_INDEX_SEMANTIC"))) return "oprit";
        long free = freeGb();
        long need = Long.parseLong(System.getenv().getOrDefault("AIBRAIN_INDEX_MIN_FREE_GB", "8"));
        if (free >= 0 && free < need) return "amânat: " + free + " GB liberi, cere " + need;
        step(s, "index semantic");
        try {
            int n = ChatBridge.semanticSync();
            return n == 0 ? "la zi" : "la zi (" + n + " subiecte noi)";
        } catch (Exception e) {
            return "amânat: Ollama nu răspunde";
        }
    }

    /** MemAvailable in GB; -1 when unknown. */
    static long freeGb() {
        try {
            for (String l : Files.readAllLines(Path.of("/proc/meminfo")))
                if (l.startsWith("MemAvailable:")) return Long.parseLong(l.replaceAll("\\D", "")) / (1024 * 1024);
        } catch (Exception ignore) {
            // not Linux
        }
        return -1;
    }

    // ---------------------------------------------------------------- topics

    /** A session's topics, redone from where it changed; how many were written. */
    static int split(Pending p) throws Exception {
        List<Message> msgs = ChatBridge.messages(p.session());
        List<Topic> kept = new ArrayList<>();
        int from = 0;
        List<Topic> old = ChatBridge.topics(p.session());
        if (p.dirtyFrom() > 0 && !old.isEmpty() && old.stream().allMatch(t -> t.start() != null)) {
            for (Topic t : old) if (t.start() < p.dirtyFrom()) kept.add(t);
            // The last one may go on in what is new.
            if (!kept.isEmpty()) from = kept.remove(kept.size() - 1).start();
        }
        while (true) {
            Window w = window(msgs, from);
            if (w.first() < 0) break;
            List<Topic> got = ask(w);
            if (w.end() < 0 || got.size() == 1) {
                kept.addAll(got);
                if (w.end() < 0) break;
                from = w.end();
            } else {
                kept.addAll(got.subList(0, got.size() - 1));
                from = got.get(got.size() - 1).start();
            }
        }
        if (kept.isEmpty())   // nothing the user wrote: one topic, so the session is not asked for again
            kept.add(new Topic("Sesiune fără mesaje", "Sesiunea nu are mesaje ale utilizatorului de împărțit pe subiecte.", 0));
        ChatBridge.setTopics(p.session(), p.revision(), kept);
        return kept.size();
    }

    /**
     * The conversation from {@code from}, for the model: {@code first} = the seq of its first user message
     * (-1: none), {@code end} = the seq the next window starts at (-1: this is the last one).
     */
    record Window(String text, int first, int end) {}

    static Window window(List<Message> msgs, int from) {
        StringBuilder b = new StringBuilder();
        String answer = null;
        int first = -1;
        for (Message m : msgs) {
            if (m.seq() < from) continue;
            // A Claude Code transcript keeps tool results as the user's: "[tool-result] …" (as the spine skips).
            boolean user = "user".equals(m.role()) && m.text() != null && !m.text().startsWith("[");
            if (user) {
                if (answer != null) b.append("   → ").append(clip(answer, ANSWER_CHARS)).append('\n');
                answer = null;
                if (first >= 0 && b.length() >= WINDOW) return new Window(b.toString(), first, m.seq());
                if (first < 0) first = m.seq();
                b.append('[').append(m.seq()).append("] ").append(name()).append(": ").append(clip(m.text(), USER_CHARS)).append('\n');
            } else if ("assistant".equals(m.role()) && m.text() != null && !m.text().isBlank() && !m.text().startsWith("[tool")
                    && first >= 0) {   // "[tool:Bash] …": a call, not an answer
                answer = m.text();
            }
        }
        if (answer != null) b.append("   → ").append(clip(answer, ANSWER_CHARS)).append('\n');
        return new Window(b.toString(), first, -1);
    }

    private static String clip(String s, int n) {
        String t = s == null ? "" : s.replaceAll("\\s+", " ").strip();
        return t.length() <= n ? t : t.substring(0, n) + "…";
    }

    /** What the summaries call the user: the account's name, capitalized. */
    static String name() {
        String u = System.getenv().getOrDefault("USER", System.getProperty("user.name", ""));
        return u.isBlank() ? "the user" : Character.toUpperCase(u.charAt(0)) + u.substring(1);
    }

    static List<Topic> ask(Window w) throws Exception {
        String n = name();
        String said = LotReader.call("codex", 0, 180_000, PROMPT.formatted(n, n, n, n, n, w.text()));
        return topics(said, w.first());
    }

    /** The model's answer: topics in order, each starting after the previous one, the first at {@code first}. */
    static List<Topic> topics(String said, int first) throws Exception {
        int a = said == null ? -1 : said.indexOf('['), z = said == null ? -1 : said.lastIndexOf(']');
        if (a < 0 || z < a) throw new IllegalStateException("răspuns fără listă de subiecte");
        JsonNode list = JSON.readTree(said.substring(a, z + 1));
        List<Topic> out = new ArrayList<>();
        int last = first - 1;
        for (JsonNode t : list) {
            String topic = t.path("topic").asText("").strip(), summary = t.path("summary").asText("").strip();
            int start = t.path("start_seq").asInt(-1);
            if (topic.isEmpty() || summary.isEmpty()) continue;
            if (out.isEmpty()) start = first;
            else if (start <= last) continue;
            out.add(new Topic(topic, summary, start));
            last = start;
        }
        if (out.isEmpty()) throw new IllegalStateException("niciun subiect în răspuns");
        return out;
    }

    // ---------------------------------------------------------------- the card

    /** The card at the top of the panel, on the desktop and on the phone. */
    public record Card(RouterCard.State state, List<RouterCard.Row> rows, boolean running) {}

    static JsonNode state() throws Exception {
        String v = ChatBridge.meta(KEY);
        return v == null ? JSON.createObjectNode() : JSON.readTree(v);
    }

    public static Card card() {
        try {
            JsonNode s = state();
            ChatBridge.Stats st = ChatBridge.stats();
            boolean on = running();
            Locale ro = Locale.forLanguageTag("ro");
            String auto = "Se face singură o dată pe oră, când nu lucrează niciun agent; subiectele le scrie Luna, din cota Codex.";
            RouterCard.State head;
            if (on) head = new RouterCard.State(true, "Indexează: " + s.path("step").asText("pornește"), auto);
            else if (s.has("error") && s.has("finished"))
                head = new RouterCard.State(false, "Ultima indexare a avut o problemă", s.path("error").asText());
            else if (st.pending() > 0)
                head = new RouterCard.State(false, st.pending() + (st.pending() == 1 ? " sesiune așteaptă" : " sesiuni așteaptă"), auto);
            else head = new RouterCard.State(true, "La zi", auto);
            List<RouterCard.Row> rows = new ArrayList<>();
            rows.add(new RouterCard.Row("În memorie", String.format(ro, "%,d sesiuni · %,d mesaje · %,d subiecte",
                st.sessions(), st.messages(), st.topics()), "Sesiunile Claude Code, Codex și ale chatului, cu subiectele lor."));
            String finished = s.path("finished").asText("");
            rows.add(new RouterCard.Row("Ultima indexare", finished.isEmpty() ? "încă niciuna"
                : ago(finished) + ": " + s.path("added").asInt() + " sesiuni importate, " + s.path("done").asInt()
                    + " împărțite pe subiecte" + (s.path("byHand").asBoolean() ? " (pornită de tine)" : ""),
                "Importul aduce sesiunile noi sau schimbate; Luna le împarte pe subiecte."));
            if (s.has("semantic"))
                rows.add(new RouterCard.Row("Index semantic", s.path("semantic").asText(),
                    "Vectorii pentru căutarea după sens, făcuți local de Ollama (bge-m3), doar cu cel puțin 8 GB liberi."));
            return new Card(head, rows, on);
        } catch (Exception e) {
            return new Card(new RouterCard.State(false, "Memoria nu poate fi citită", String.valueOf(e.getMessage())), List.of(), false);
        }
    }

    static String ago(String at) {
        long min = Duration.between(Instant.parse(at), Instant.now()).toMinutes();
        if (min < 1) return "acum câteva secunde";
        if (min < 60) return "acum " + min + " min";
        long h = min / 60;
        return h < 24 ? "acum " + h + (h == 1 ? " oră" : " ore") : "acum " + h / 24 + (h / 24 == 1 ? " zi" : " zile");
    }

    private MemoryIndexer() {}
}
