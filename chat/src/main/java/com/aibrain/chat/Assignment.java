package com.aibrain.chat;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.PropertyAccessor;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The work the user gave an agent in a thread, over as many messages, turns and sessions as it takes: what it is, how
 * hard and risky, the model the user asked for it, where it stands. One row per piece of work in {@code chat_assignments},
 * one open at a time per thread and agent, so Claude's never touches Codex's. {@code /task} helps, it is not needed.
 */
final class Assignment {

    /** What a message is to the work before it. */
    enum Relation {
        /** Another piece of work: nothing is inherited. */
        NEW,
        /** The same work goes on. */
        CONTINUE,
        /** The same work, after something went wrong. */
        RECOVERY,
        /** Something small on the side: judged by itself, the work stays as it was. */
        SUBTASK,
        /** A question about it. */
        STATUS,
        /** The user explains or answers something. */
        CLARIFY;

        boolean goesOn() { return this == CONTINUE || this == RECOVERY; }
    }

    static final String ACTIVE = "active", COMPLETED = "completed", CANCELLED = "cancelled", REPLACED = "replaced", RESET = "reset";
    /** {@link #step} when the work has moved up to the user's own model. */
    static final int OWN = 99;

    private static final ObjectMapper JSON = new ObjectMapper()
        .setVisibility(PropertyAccessor.ALL, JsonAutoDetect.Visibility.NONE)
        .setVisibility(PropertyAccessor.FIELD, JsonAutoDetect.Visibility.ANY)
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);   // rows of other versions

    @JsonIgnore long id, thread;
    @JsonIgnore String project, agent, status = ACTIVE;
    @JsonIgnore int seq;

    String objective, task, why;
    Router.Kind kind = Router.Kind.STANDARD;
    Router.Risk risk = Router.Risk.UNKNOWN;
    /** Whether a model has read what the work is; {@code large}: many items or steps, so it stays on the user's model. */
    boolean read, large;

    /** What the user asked for this work: a model and effort, or their own configuration ({@code own}); none = the router chooses. */
    String model, effort;
    boolean own;
    ModelRequest.Scope scope;

    /** "cheap" or "control" in the comparison; the escalation step it has reached. */
    String group;
    int step;

    /** Its last turn ran without the Virtual Lab server: nothing but a message of the user opens it again. */
    boolean closed;

    TurnOutcome.State outcome = TurnOutcome.State.UNKNOWN;
    TurnOutcome.Ending ending;
    TurnOutcome.Checks checks = TurnOutcome.Checks.NONE;
    String remaining, needs;
    /** Beside {@link #needs}: the part it can do meanwhile; {@code asks}: its words name an approval that is missing. */
    String can;
    boolean asks;
    /** Why it may not go on although it asked for nothing, for the user. */
    String held;
    /** What the user's own messages ordered outside the project's files for this work, in their words: see {@link Operation}. */
    List<String> orders = new ArrayList<>();
    /** What it declared cannot be relied on. */
    boolean unclear;
    boolean limitClaimed;
    /** The last answer left something running: what it did is not known yet. */
    boolean background;
    /** What that is, as the agent named it. */
    String running;

    int turns, continuations, stalled, escalations, unmeasured;
    /** New input, cache writes and output of its turns. */
    long tokens;
    String digest, explain;
    /** What its turns have looked at, got back and changed, newest last: seen again it is not progress. */
    List<String> found = new ArrayList<>();
    static final int FOUND = 500;

    boolean open() { return ACTIVE.equals(status); }

    boolean preferred() { return own || model != null; }

    /** The model and effort asked for, or null. */
    Router.Step preference() { return model == null ? null : new Router.Step(model, effort, false, false); }

    void prefer(Router.Step s, boolean own, ModelRequest.Scope scope) {
        model = s == null ? null : s.model();
        effort = s == null ? null : s.effort();
        this.own = own;
        this.scope = s == null && !own ? null : scope;
    }

    // ---- storage ----

    /** The agent's latest piece of work in the thread, open or not; null when there is none or it was reset. */
    static Assignment current(ChatStore store, long thread, String agent) throws Exception {
        var rows = store.rows("SELECT * FROM chat_assignments WHERE thread_id=? AND agent=? ORDER BY id DESC LIMIT 1", thread, agent);
        return rows.isEmpty() || RESET.equals(rows.get(0).get("status")) ? null : of(rows.get(0));
    }

    static Assignment load(ChatStore store, long id) throws Exception {
        var rows = store.rows("SELECT * FROM chat_assignments WHERE id=?", id);
        return rows.isEmpty() ? null : of(rows.get(0));
    }

    private static Assignment of(Map<String, Object> row) throws Exception {
        Assignment a = JSON.readValue((String) row.get("json"), Assignment.class);
        a.id = ((Number) row.get("id")).longValue();
        a.thread = ((Number) row.get("thread_id")).longValue();
        a.project = (String) row.get("project");
        a.agent = (String) row.get("agent");
        a.seq = ((Number) row.get("seq")).intValue();
        a.status = (String) row.get("status");
        return a;
    }

    static Assignment start(String project, long thread, String agent, int seq, String message) {
        Assignment a = new Assignment();
        a.project = project;
        a.thread = thread;
        a.agent = agent;
        a.seq = seq;
        a.objective = clip(message, 400);
        return a;
    }

    /** Store it; a new one takes the place of the one open before. */
    void save(ChatStore store) throws Exception {
        String json = JSON.writeValueAsString(this), now = ChatStore.now();
        if (id != 0) {
            store.run("UPDATE chat_assignments SET status=?, json=?, updated_at=? WHERE id=?", status, json, now, id);
            return;
        }
        id = store.atomically(() -> {
            store.run("UPDATE chat_assignments SET status=?, updated_at=? WHERE thread_id=? AND agent=? AND status=?",
                REPLACED, now, thread, agent, ACTIVE);
            return store.run("INSERT INTO chat_assignments(project,thread_id,agent,seq,status,json,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?)",
                project, thread, agent, seq, status, json, now, now);
        });
    }

    /** Store what a turn left, unless the user stopped the work meanwhile (also from another process). */
    void saveUnlessStopped(ChatStore store) throws Exception {
        store.run("UPDATE chat_assignments SET status=CASE WHEN status=? THEN status ELSE ? END, json=?, updated_at=? WHERE id=?",
            CANCELLED, status, JSON.writeValueAsString(this), ChatStore.now(), id);
    }

    /** The open work of a thread ({@code agent} null: of every agent) ends: stopped by the user, or /new. */
    static void end(ChatStore store, long thread, String agent, String status) throws Exception {
        store.run("UPDATE chat_assignments SET status=?, updated_at=? WHERE thread_id=? AND (? IS NULL OR agent=?) AND (status=? OR ?='" + RESET + "')",
            status, ChatStore.now(), thread, agent, agent, ACTIVE, status);
    }

    /** The process died in the middle of a turn: what it did is not known, so nothing goes on by itself. */
    static void interrupted(ChatStore store, long thread, String agent) throws Exception {
        Assignment a = current(store, thread, agent);
        if (a == null || !a.open()) return;
        a.outcome = TurnOutcome.State.UNKNOWN;
        a.explain = "turul s-a întrerupt odată cu procesul AIBRAIN";
        a.save(store);
    }

    // ---- what a message is to it ----

    private static final Pattern GO_ON = Pattern.compile("^(?:(?:ok(?:ay)?|da|yes|yep|super|perfect|bine|bun|bravo|excelent|nice|good|great|job|treaba|foarte|scuze|sorry|gata|acum|deci|te rog"
        + "|please|mersi|multumesc|thanks|inca o data|si|and|atunci|then|poti sa|poti|hai sa|hai|sa|just|doar|«»)[\\s,.!:]*)*"
        + "(?:(?:continuam|continuati|continua|continue|carry on|go on|go ahead|keep going|proceed|resume|mergi(?: mai departe| inainte)|mai departe|da-i(?: drumul| bataie)?|treci mai departe"
        + "|reia|reincearca|retry|try again|termina|finalizeaza|finish|do it|fa-o|foloseste|use|switch|treci|schimba|keep|pastreaza|revino|seteaza)"
        + "(?:[\\s,.!:]+(?:te rog|please|lucrul|lucrarea|munca|treaba|implementarea|remedierea|analiza|investigatia|asa|tot asa|mai departe|pana la capat|pana la final|de unde ai ramas|from where you left off|where you left off"
        + "|the work|the task|with it|task-?ul|asta|this|it|acum|now|si|and|cu|with|pe|la|to|the|by|pentru|for|toata|intreaga|whole|entire|sesiunea|session|until|gata|inapoi|back|but|dar|over|in|sa|a|rest(?:ul)?|cel|«»))*)?[\\s,.!:]*$");

    /** "Ok, continuă", "da", "mergi mai departe": nothing but going on. */
    static boolean goOn(String rest) {
        String t = Router.plain(rest);
        return t.length() <= 160 && GO_ON.matcher(t).matches();
    }

    private static final Pattern ABOUT = Pattern.compile("^(?:ok[, ]+)?(?:(?:care (?:e|este|mai e) |zi-mi |spune-mi |da-mi )?(?:un )?(?:statusul|status|stadiul|progresul)\\b|unde (?:ai ramas|esti|am ramas)"
        + "|ce (?:mai )?(?:a ramas|ai facut|ramane|mai e|e de facut)|cat mai (?:ai|dureaza)|what'?s (?:left|the status|remaining)|how far|where are (?:you|we))");

    /** A question that changes nothing. */
    static boolean question(String message) {
        String t = Router.plain(message);
        return ABOUT.matcher(t).find() && t.length() < 200
            || t.endsWith("?") && Router.readOnly(Router.classify(message, false).kind());
    }

    /**
     * What the words alone say of the message, without calling a model; null when they do not. {@code rest}: the message
     * without an order about the model. A "continuă" goes on also with work that had ended: the user says it had not.
     */
    static Relation relation(String message, String rest, Assignment a, String task) {
        if (a == null || task != null && a.task != null && !task.equals(a.task)) return Relation.NEW;
        if (goOn(rest)) return Relation.CONTINUE;
        if (question(message)) return Relation.STATUS;
        return a.open() && Boolean.FALSE.equals(Router.verdict(message)) ? Relation.RECOVERY : null;
    }

    /** Without a model to say it: new when the message names other items than the work did, or when the work had ended. */
    static Relation guess(String message, Assignment a) {
        if (!a.open()) return Relation.NEW;
        Set<String> now = items(message), was = items(a.objective == null ? "" : a.objective);
        return !now.isEmpty() && !was.isEmpty() && now.stream().noneMatch(was::contains) ? Relation.NEW : Relation.CONTINUE;
    }

    private static final Pattern RANGE = Pattern.compile("(TASK|BUG)-0*(\\d+)\\s*(?:-|–|—|\\.\\.|până la|pana la|to)\\s*(?:(?:TASK|BUG)-)?0*(\\d+)", Pattern.CASE_INSENSITIVE),
        STEP = Pattern.compile("(?m)^\\s*(?:\\d+[.)]|[-*•]|#{1,4})\\s+\\S");

    /** The tracker items a text names, ranges written out ("BUG-10–BUG-13"). */
    static Set<String> items(String text) {
        Set<String> out = new LinkedHashSet<>();
        Matcher m = DevTrack.KEY.matcher(text);
        while (m.find()) out.add(m.group(1).toUpperCase(java.util.Locale.ROOT) + "-" + Long.parseLong(m.group(2)));
        Matcher r = RANGE.matcher(text);
        while (r.find()) {
            long from = Long.parseLong(r.group(2)), to = Long.parseLong(r.group(3));
            if (to - from > 50) continue;      // two ends far apart are two items, or not a range at all
            for (long i = from; i <= to; i++) out.add(r.group(1).toUpperCase(java.util.Locale.ROOT) + "-" + i);
        }
        return out;
    }

    /** Several items, or a long request in steps: more than one lot of ordinary work. */
    static boolean large(String message) {
        if (items(message).size() >= 3) return true;
        Matcher m = STEP.matcher(message);
        int steps = 0;
        while (m.find()) steps++;
        return message.length() > 1200 && steps >= 5;
    }

    /** How hard a kind is; what goes on is never judged easier than it was. */
    private static int hard(Router.Kind k) {
        return switch (k) {
            case SUMMARY, EXPLORE, GIT -> 0;
            case SMALL_CHANGE -> 1;
            case STANDARD, TEST_GEN, REVIEW -> 2;
            case COMPLEX_DEBUG -> 3;
            case ARCHITECTURE -> 4;
            case CRITICAL -> 5;
        };
    }

    static Router.Kind harder(Router.Kind was, Router.Kind now) { return hard(now) >= hard(was) ? now : was; }

    /** UNKNOWN never hides a known risk. */
    static Router.Risk riskier(Router.Risk was, Router.Risk now) {
        if (was == Router.Risk.UNKNOWN || now == Router.Risk.UNKNOWN) return was == Router.Risk.UNKNOWN ? now : was;
        return now.ordinal() > was.ordinal() ? now : was;
    }

    // ---- a turn's result ----

    /**
     * What a turn did, apart from what it says: {@code seen}: the commands, reads and calls with their results ({@link Findings});
     * {@code change}: its diff as {@link #change} tells it apart, "" for one that only formats, null when it has none to read.
     */
    record Evidence(Set<String> seen, String change) {}

    void ended(TurnOutcome o, String answer, Integer files, Long used) {
        ended(o, answer, files, used, null);
    }

    /**
     * What a turn left of the work. {@code files}: how many it changed, null = not known. Progress is a change not made
     * before, something newly looked at or got back with another answer, or a check that now passes. How the answer or
     * "what is left" is worded counts only when the CLI did not say what it did ({@code evidence} null).
     */
    void ended(TurnOutcome o, String answer, Integer files, Long used, Evidence evidence) {
        turns++;
        if (used == null) unmeasured++; else tokens += used;
        String now = answer == null ? "" : Integer.toHexString(Router.plain(TurnOutcome.strip(answer)).replaceAll("\\s+", " ").hashCode());
        boolean said = !now.equals(digest), wrote = files != null && files > 0, moved;
        if (evidence == null) moved = said && (wrote || o.remaining() != null && !same(remaining, o.remaining()));
        else {
            boolean looked = false;
            for (String s : evidence.seen()) looked |= remember(s);
            boolean changed = wrote && (evidence.change() == null || !evidence.change().isEmpty() && remember("diff:" + evidence.change()));
            boolean passed = o.checks() == TurnOutcome.Checks.PASS && checks != TurnOutcome.Checks.PASS && evidence.seen().stream().anyMatch(s -> s.startsWith("run:") || s.startsWith("tool:"));
            moved = changed || passed || said && looked;
        }
        stalled = o.state() != TurnOutcome.State.PARTIAL || moved ? 0 : stalled + 1;
        digest = now;
        outcome = o.state();
        ending = o.ending();
        checks = o.checks() == TurnOutcome.Checks.NONE && checks == TurnOutcome.Checks.PENDING ? checks : o.checks();   // a check still due is not forgotten
        remaining = o.remaining();
        needs = o.needs();
        can = o.can();
        asks = o.asks();
        held = o.held();
        unclear = o.unclear();
        limitClaimed = o.limitClaimed();
        background = o.background();
        running = o.running();
        status = switch (o.state()) {
            case COMPLETED -> COMPLETED;
            case CANCELLED -> CANCELLED;
            default -> ACTIVE;
        };
    }

    /** True when the work had not seen it before. */
    private boolean remember(String what) {
        String h = hash(what);
        boolean fresh = !found.remove(h);
        found.add(h);
        if (found.size() > FOUND) found.remove(0);
        return fresh;
    }

    static String hash(String s) {
        try {
            byte[] h = java.security.MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(h, 0, 6);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A diff by what it changes, wherever the lines are: "" when only spaces and line ends differ, null without a diff. */
    static String change(byte[] diff) {
        if (diff == null) return null;
        if (diff.length > 5_000_000) return Integer.toHexString(java.util.Arrays.hashCode(diff)) + diff.length;     // too big to read by line
        StringBuilder all = new StringBuilder(), out = new StringBuilder(), in = new StringBuilder();
        boolean body = false, only = true;
        for (String l : (new String(diff, StandardCharsets.UTF_8) + "\ndiff --git").split("\n")) {
            if (l.startsWith("diff --git")) {
                // Each file by itself: text moved from one to another is a change.
                only &= out.compareTo(in) == 0 && (body || all.isEmpty());
                all.append(out).append('>').append(in).append('\n').append(l).append('\n');
                out.setLength(0);
                in.setLength(0);
                body = false;
            } else if (l.startsWith("@@")) body = true;
            else if (!body) {
                if (!l.startsWith("index ")) all.append(l).append('\n');
            } else if (l.startsWith("-")) out.append(l.substring(1).replaceAll("\\s", ""));
            else if (l.startsWith("+")) in.append(l.substring(1).replaceAll("\\s", ""));
        }
        return only ? "" : hash(all.toString());
    }

    private static final Set<String> SMALL = Set.of("and", "si", "the", "for", "pentru", "of", "de", "la", "in", "to", "then", "apoi", "doar", "only", "still", "inca", "mai");

    /** The same things left in another order, form or (mostly) language; fewer of them is not the same. */
    private static boolean same(String was, String now) {
        Set<String> a = words(was), b = words(now), both = new LinkedHashSet<>(a), all = new LinkedHashSet<>(a);
        both.retainAll(b);
        all.addAll(b);
        return !(both.equals(b) && b.size() < a.size()) && both.size() * 2 >= all.size();
    }

    private static Set<String> words(String s) {
        Set<String> out = new LinkedHashSet<>();
        for (String w : Router.plain(s == null ? "" : s).split("[^\\p{L}\\p{N}]+")) if (!w.isEmpty() && !SMALL.contains(w)) out.add(w.substring(0, Math.min(4, w.length())));
        return out;
    }

    // ---- as text ----

    /** For the small model that reads the next message: bounded. */
    String brief() {
        return "objective: " + objective + "\nread as: " + kind + ", risk " + risk + (large ? ", large" : "") + "\nstate: " + (open() ? "" : status + ", ") + outcome
            + (remaining == null ? "" : "\nremaining: " + remaining) + (needs == null ? "" : "\nneeds: " + needs)
            + (checks == TurnOutcome.Checks.NONE ? "" : "\nchecks: " + checks) + (preferred() ? "\nthe user chose its model" : "") + "\n";
    }

    /** For a new session of the agent: what it takes over, with what is known and what was only said. */
    String handover() {
        return "<assignment>\nThe work under way (message #" + seq + "): " + objective + "\n"
            + (task == null ? "" : "DevTrack task: " + task + "\n")
            + "State after the last turn: " + outcome + (remaining == null ? "" : "; left, as the agent said: " + remaining)
            + (needs == null ? "" : "; needs: " + needs) + "\n"
            + (checks == TurnOutcome.Checks.NONE ? "" : "Checks: " + checks + (checks == TurnOutcome.Checks.PASS ? "" : " (still required)") + "\n")
            + (limitClaimed ? "The last answer named an execution limit; AIBRAIN saw the turn end normally, so take it as unverified, not as a blocker.\n" : "")
            + (background ? "The last answer left a command running: look at how it ended before you start it again.\n" + (running == null ? "" : "It left running: " + running + "\n") : "")
            + (preferred() ? "The user chose the model for this work: " + (own ? "their own configuration" : model + " " + effort) + ".\n" : "")
            + "Before you repeat a push, a deploy, an installation or another operation outside the project, check whether it has already happened.\n</assignment>\n";
    }

    /** For the user: a line. */
    String line() {
        return "lucrarea din #" + seq + " (" + TurnOutcome.name(outcome) + "): " + objective + (preferred() ? " · " + chosen() : "")
            + (remaining == null ? "" : " · rămâne: " + remaining) + (needs == null ? "" : " · are nevoie de: " + needs)
            + (checks == TurnOutcome.Checks.NONE ? "" : " · verificare: " + checks.name().toLowerCase(java.util.Locale.ROOT))
            + (continuations == 0 ? "" : " · continuări automate: " + continuations) + (explain == null ? "" : " · " + explain);
    }

    String chosen() {
        return (own ? "modelul tău" : model + " " + effort) + ", cerut de tine " + (scope == ModelRequest.Scope.SESSION ? "pentru toată sesiunea" : "pentru lucrare");
    }

    static String clip(String s, int max) {
        String t = s.replaceAll("\\s+", " ").strip();
        return t.length() <= max ? t : t.substring(0, max - 1) + "…";
    }
}
