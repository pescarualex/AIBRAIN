package com.aibrain.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What each turn consumed (from the CLI's own output, no extra call), what only the user knows about
 * a task (acceptance, their minutes, escaped defects) and the report over both. A number that was not
 * measured is NULL and reads "indisponibil". No prompt or answer is stored here. Recording never
 * breaks a turn.
 */
final class Telemetry {

    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * Tokens of one turn, or running totals of the session ({@code cumulative}). Input is split so
     * nothing counts twice; {@code reasoning} is part of {@code output}. {@code turn}: beside Claude's
     * totals, the main loop's figures for this turn alone. {@code models}: the same figures by model, each as new input,
     * cache read, cache write and output; null when they were not told apart.
     */
    record Tokens(String model, String effort, Long uncached, Long cacheRead, Long cacheWrite, Long output,
                  Long reasoning, Double apiCostEstimate, boolean cumulative, String source, Tokens turn, Map<String, long[]> models) {
        Tokens(String model, String effort, Long uncached, Long cacheRead, Long cacheWrite, Long output,
               Long reasoning, Double apiCostEstimate, boolean cumulative, String source, Tokens turn) {
            this(model, effort, uncached, cacheRead, cacheWrite, output, reasoning, apiCostEstimate, cumulative, source, turn, null);
        }
    }

    // ---- reading the CLIs ----

    /**
     * From Claude's result. modelUsage covers every model used (subagents too), but in a resumed
     * session it and total_cost_usd are usually the session's running totals (seen with 2.1.346:
     * turn two reported both turns); {@code usage} is this turn's main loop only. Both are kept, and
     * {@link #turn} decides what the turn's own share is. The cost is the API list price.
     */
    static Tokens claude(JsonNode result) {
        String model = null;
        long most = -1;
        Long[] sum = {0L, 0L, 0L, 0L};
        String[] names = {"inputTokens", "cacheReadInputTokens", "cacheCreationInputTokens", "outputTokens"};
        JsonNode models = result.path("modelUsage");
        Map<String, long[]> split = new LinkedHashMap<>();
        boolean complete = models.size() > 0;
        for (var fields = models.fields(); fields.hasNext(); ) {
            var f = fields.next();
            long[] each = split.computeIfAbsent(f.getKey(), k -> new long[4]);
            for (int i = 0; i < names.length; i++) {
                each[i] = f.getValue().path(names[i]).asLong();
                if (f.getValue().has(names[i])) sum[i] += f.getValue().path(names[i]).asLong();
                else complete = false;
            }
            long out = f.getValue().path("outputTokens").asLong(0);
            if (out > most) {
                most = out;
                model = f.getKey();
            }
        }
        Double cost = result.has("total_cost_usd") ? result.path("total_cost_usd").asDouble() : null;
        JsonNode u = result.path("usage");
        Long in = number(u, "input_tokens"), read = number(u, "cache_read_input_tokens"),
            write = number(u, "cache_creation_input_tokens"), out = number(u, "output_tokens");
        Tokens main = new Tokens(model, null, in, read, write, out, null, cost, false,
            in == null && out == null ? null : "measured:usage", null);
        return complete ? new Tokens(model, null, sum[0], sum[1], sum[2], sum[3], null, cost, true, "measured:modelUsage", main, split)
            : main;
    }

    /** From a Codex session's total_token_usage: cached and cache-write tokens are inside input_tokens. */
    static Tokens codex(String model, String effort, JsonNode total) {
        if (total == null || !total.has("input_tokens"))
            return new Tokens(model, effort, null, null, null, null, null, null, true, null, null);
        Long read = number(total, "cached_input_tokens"), write = number(total, "cache_write_input_tokens");
        long uncached = total.path("input_tokens").asLong() - (read == null ? 0 : read) - (write == null ? 0 : write);
        return new Tokens(model, effort, uncached, read, write, number(total, "output_tokens"),
            number(total, "reasoning_output_tokens"), null, true, "measured:rollout", null);
    }

    private static Long number(JsonNode n, String field) {
        return n.has(field) ? n.path(field).asLong() : null;
    }

    // ---- recording a turn ----

    /** The turn's row, before the CLI runs, so a turn that never ends still counts as unmeasured. */
    static long start(ChatStore store, String project, long thread, int seq, String agent, String session, Long routeUs) {
        return start(store, project, thread, seq, agent, session, routeUs, null);
    }

    /** What the turn was meant to run on: {@code assignment} null = none; {@code launched}: as given to the CLI, "" = the configuration. */
    record Meant(Long assignment, String requested, String selected, String launched) {}

    static long start(ChatStore store, String project, long thread, int seq, String agent, String session, Long routeUs, Meant meant) {
        try {
            var task = store.rows("SELECT task_key FROM chat_task_context WHERE thread_id=?", thread);
            var others = store.rows("SELECT count(*) AS n FROM chat_running WHERE NOT (thread_id=? AND agent=?)", thread, agent);
            return store.run("INSERT INTO chat_turn_metrics(project,thread_id,seq,agent,task_key,session_id,started_at,"
                    + "concurrent,route_us,assignment,requested,selected,launched) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)", project, thread, seq, agent,
                task.isEmpty() ? null : task.get(0).get("task_key"), session, ChatStore.now(),
                others.get(0).get("n"), routeUs, meant == null ? null : meant.assignment(), meant == null ? null : meant.requested(),
                meant == null ? null : meant.selected(), meant == null ? "" : meant.launched());
        } catch (Exception e) {
            warn(e);
            return 0;
        }
    }

    static void finish(ChatStore store, long row, String agent, Agents.Result r, long ms, boolean retried,
                       boolean resumed, Integer files, int escalations) {
        if (row == 0) return;
        try {
            Tokens t = r.tokens();
            String cumulative = null;
            if (t != null && t.cumulative() && t.source() != null) {
                cumulative = JSON.writeValueAsString(t);
                t = turn(store, row, agent, r.sessionId(), t, resumed);
            } else if (t != null && resumed) {
                // Without totals to compare, a resumed session's cost may cover earlier turns too.
                t = withoutCost(t);
            }
            String quota = r.usage() == null || r.usage().limits() == null ? null : JSON.writeValueAsString(r.usage().limits());
            store.run("UPDATE chat_turn_metrics SET session_id=coalesce(?,session_id),duration_ms=?,outcome=?,model=?,effort=?,"
                    + "input_uncached=?,cache_read=?,cache_write=?,output=?,reasoning=?,api_cost_estimate=?,token_source=?,"
                    + "models=?,cumulative_json=?,quota_json=?,retries=?,escalations=?,files_changed=? WHERE id=?",
                r.sessionId(), ms, r.ok() ? "ok" : "error", t == null ? null : t.model(), t == null ? null : t.effort(),
                t == null ? null : t.uncached(), t == null ? null : t.cacheRead(), t == null ? null : t.cacheWrite(),
                t == null ? null : t.output(), t == null ? null : t.reasoning(), t == null ? null : t.apiCostEstimate(),
                t == null ? null : t.source(), t == null || t.models() == null ? null : JSON.writeValueAsString(t.models()), cumulative, quota, retried ? 1 : 0, escalations, files, row);
        } catch (Exception e) {
            warn(e);
        }
    }

    /**
     * This turn's share of running totals: all of them for a new session, else the growth since the
     * session's previous turn. Claude does not always carry the totals over a resume: they are taken
     * as carried only when they grew by at least this turn's own usage, else they are the turn's.
     * Without the previous totals, Claude gives its main loop's usage (no cost) and Codex nothing.
     */
    private static Tokens turn(ChatStore store, long row, String agent, String session, Tokens now, boolean resumed)
            throws Exception {
        if (!resumed) return now;
        var before = store.rows("SELECT cumulative_json FROM chat_turn_metrics WHERE agent=? AND session_id=? AND id<? "
            + "ORDER BY id DESC LIMIT 1", agent, session, row);
        String json = before.isEmpty() ? null : (String) before.get(0).get("cumulative_json");
        Tokens was = json == null ? null : JSON.readValue(json, Tokens.class);
        if (agent.equals("claude")) {
            if (was == null || now.turn() == null) return now.turn() == null ? null : withoutCost(now.turn());
            boolean carried = covers(now.uncached(), was.uncached(), now.turn().uncached())
                && covers(now.cacheRead(), was.cacheRead(), now.turn().cacheRead())
                && covers(now.cacheWrite(), was.cacheWrite(), now.turn().cacheWrite())
                && covers(now.output(), was.output(), now.turn().output());
            if (!carried) return now;
        }
        if (was != null) {
            Long in = minus(now.uncached(), was.uncached()), out = minus(now.output(), was.output()),
                read = minus(now.cacheRead(), was.cacheRead());
            boolean grew = (in != null && in > 0) || (out != null && out > 0) || (read != null && read > 0);
            Double cost = now.apiCostEstimate() == null || was.apiCostEstimate() == null ? null
                : now.apiCostEstimate() - was.apiCostEstimate();
            if (grew)
                return new Tokens(now.model(), now.effort(), in, read, minus(now.cacheWrite(), was.cacheWrite()), out,
                    minus(now.reasoning(), was.reasoning()), cost, false, now.source() + "-delta", null, since(was.models(), now.models()));
        }
        return new Tokens(now.model(), now.effort(), null, null, null, null, null, null, false, null, null);
    }

    /** What each model spent since; null when it is not known for the earlier totals. */
    private static Map<String, long[]> since(Map<String, long[]> was, Map<String, long[]> now) {
        if (was == null || now == null) return null;
        Map<String, long[]> out = new LinkedHashMap<>();
        for (var m : now.entrySet()) {
            long[] before = was.getOrDefault(m.getKey(), new long[4]), spent = new long[4];
            for (int i = 0; i < 4; i++) spent[i] = m.getValue()[i] - before[i];
            if (java.util.Arrays.stream(spent).anyMatch(n -> n != 0)) out.put(m.getKey(), spent);
        }
        return out;
    }

    private static boolean covers(Long now, Long was, Long turn) {
        return now != null && was != null && turn != null && now >= was + turn;
    }

    private static Tokens withoutCost(Tokens t) {
        return new Tokens(t.model(), t.effort(), t.uncached(), t.cacheRead(), t.cacheWrite(), t.output(), t.reasoning(),
            null, t.cumulative(), t.source(), t.turn(), t.models());
    }

    private static Long minus(Long a, Long b) {
        return a == null || b == null ? null : a - b;
    }

    static void replied(ChatStore store, long row, int reply) {
        if (row == 0) return;
        try {
            store.run("UPDATE chat_turn_metrics SET reply_seq=? WHERE id=?", reply, row);
        } catch (Exception e) {
            warn(e);
        }
    }

    /** What the user's next message says of this agent's last turn before it. */
    static void feedback(ChatStore store, long thread, int seq, String agent, boolean pleased) {
        try {
            store.run("UPDATE chat_turn_metrics SET feedback=? WHERE id=(SELECT id FROM chat_turn_metrics WHERE thread_id=? "
                + "AND agent=? AND seq<? AND outcome='ok' ORDER BY id DESC LIMIT 1)", pleased ? "good" : "bad", thread, agent, seq);
        } catch (Exception e) {
            warn(e);
        }
    }

    /** How the CLI ended, where that left the work, and whether it ran on what it was given. */
    static void judged(ChatStore store, long row, TurnOutcome o, Execution.Checked ran) {
        if (row == 0) return;
        try {
            // The session's totals name the model of its last measured turn: only this turn's own record says what it ran on.
            Execution.Seen s = ran.seen();
            store.run("UPDATE chat_turn_metrics SET ending=?, work=?, verified=?, effort=?, model=? WHERE id=?",
                o.ending().name(), o.state().name(), ran.verdict(), s == null ? null : s.effort(), s == null ? null : s.model(), row);
        } catch (Exception e) {
            warn(e);
        }
    }

    /** The turn's new input, cache writes and output; null when they were not measured. */
    static Long used(ChatStore store, long row) {
        try {
            var r = store.rows("SELECT coalesce(input_uncached,0)+coalesce(cache_write,0)+coalesce(output,0) AS n FROM chat_turn_metrics "
                + "WHERE id=? AND (input_uncached IS NOT NULL OR output IS NOT NULL)", row);
            return r.isEmpty() ? null : ((Number) r.get(0).get("n")).longValue();
        } catch (Exception e) {
            return null;
        }
    }

    /** The project's check after answer #reply: a verified gate; {@code passed} null: it ran out of time, which says nothing of the work. */
    static void gate(ChatStore store, long thread, int reply, Boolean passed) {
        try {
            store.run("UPDATE chat_turn_metrics SET gate=? WHERE thread_id=? AND reply_seq=?", passed == null ? "timeout" : passed ? "pass" : "fail",
                thread, reply);
            for (var row : store.rows("SELECT agent, seq, assignment FROM chat_turn_metrics WHERE thread_id=? AND reply_seq=?", thread, reply)) {
                Assignment a = row.get("assignment") == null ? null : Assignment.load(store, Long.parseLong(String.valueOf(row.get("assignment"))));
                if (a != null && !Assignment.REPLACED.equals(a.status) && !Assignment.RESET.equals(a.status)) {
                    a.checks = passed == null ? TurnOutcome.Checks.INCONCLUSIVE : passed ? TurnOutcome.Checks.PASS : TurnOutcome.Checks.FAIL;
                    Assignment latest = Assignment.current(store, thread, a.agent);
                    if (Boolean.FALSE.equals(passed) && a.outcome == TurnOutcome.State.COMPLETED && latest != null && latest.id == a.id) {
                        // Said to be done, but the project's check fails: it is not.
                        a.outcome = TurnOutcome.State.PARTIAL;
                        a.status = Assignment.ACTIVE;
                        a.explain = "verificarea proiectului pică";
                    }
                    a.save(store);
                }
                if (Boolean.FALSE.equals(passed)) RouterShadow.failed(store, thread, ((Number) row.get("seq")).intValue(), (String) row.get("agent"));
            }
        } catch (Exception e) {
            warn(e);
        }
    }

    private static void warn(Exception e) {
        System.err.println("aibrain-chat: telemetria nu a fost salvată: " + e.getMessage());
    }

    // ---- thread commands ----

    private static final Pattern COMMAND = Pattern.compile(
        "/(task|accept|reject|reopen|human|wait|defect|kpi|router)(\\s+(.*))?", Pattern.DOTALL);

    static boolean isCommand(String input) {
        return COMMAND.matcher(input).matches();
    }

    /** Runs a command and returns the line to show (Romanian). */
    static String command(ChatStore store, String project, long thread, Path dir, String input) throws Exception {
        Matcher m = COMMAND.matcher(input);
        if (!m.matches()) throw new IllegalArgumentException("nu e o comandă: " + input);
        String name = m.group(1);
        List<String> args = new ArrayList<>(List.of(m.group(3) == null || m.group(3).isBlank()
            ? new String[0] : m.group(3).strip().split("\\s+")));
        switch (name) {
            case "kpi" -> {
                int days = args.isEmpty() ? 30 : Math.max(1, positive(args.get(0), "/kpi [zile]").intValue());
                return report(store, project, days, Instant.now());
            }
            case "router" -> {
                String mode = args.isEmpty() ? "status" : args.get(0);
                if (mode.equals("preview")) {
                    String typed = input.strip().replaceFirst("^/router\\s+preview\\s*", "");
                    if (typed.isBlank()) throw new IllegalArgumentException("/router preview MESAJ");
                    return RouterShadow.preview(store, thread, project, dir, typed);
                }
                if (mode.startsWith("continuari=") || mode.startsWith("continuări=")) {
                    String n = mode.substring(mode.indexOf('=') + 1);
                    if (!n.matches("off|\\d{1,2}|implicit")) throw new IllegalArgumentException("/router continuari=3 | off | implicit");
                    store.saveSetting(project, "router_times", n.equals("implicit") ? null : n.equals("off") ? "0" : n);
                } else if (mode.startsWith("buget=")) {
                    Long n = tokens(mode.substring(6));
                    store.saveSetting(project, "router_tokens", n == null ? null : String.valueOf(n));
                } else if (!mode.equals("status")) RouterShadow.setMode(store, project, mode);
                Recovery.Limits limits = RouterShadow.limits(store, project);
                return work(store, thread) + "Router (" + project + "): " + RouterShadow.mode(store, project)
                    + (RouterShadow.chosen(store, project) ? "" : " (implicit)") + ". off: mereu modelul tău. shadow: doar înregistrează ce ar alege. adaptive: lucrul obișnuit coboară singur pe un model mai ieftin,"
                    + " verificat cu testele proiectului (" + (ThreadChecks.command(store, project, dir) == null ? "negăsite: rămâne pe modelul tău"
                    : ThreadChecks.command(store, project, dir)) + "); ce e greu sau riscant rămâne pe modelul tău."
                    + " Un model mai scump pornește doar dacă îl numești, de exemplu „continuă cu astra high”; ține cât lucrarea, „revino la selecția automată” îl scoate."
                    + " O lucrare rămasă neterminată continuă singură de cel mult " + limits.times() + " ori (/router continuari=N), în " + limits.tokens() + " tokeni (/router buget=N).";
            }
            case "task" -> {
                return task(store, project, thread, args);
            }
            default -> {}
        }
        String key = !args.isEmpty() && DevTrack.KEY.matcher(args.get(0)).matches() ? key(args.remove(0)) : null;
        if (key == null) {
            var current = store.rows("SELECT task_key FROM chat_task_context WHERE thread_id=?", thread);
            if (current.isEmpty()) throw new IllegalArgumentException("Firul nu are task: /task TASK-12 sau /" + name + " TASK-12 …");
            key = (String) current.get(0).get("task_key");
        }
        Double minutes = null;
        String severity = null;
        if (name.equals("human") || name.equals("wait")) {
            minutes = positive(args.isEmpty() ? "" : args.remove(0), "/" + name + " [TASK-12] minute [motiv]");
        }
        if (name.equals("defect")) {
            severity = args.isEmpty() ? "" : args.remove(0).toLowerCase(Locale.ROOT);
            if (!severity.matches("critical|major|minor|trivial"))
                throw new IllegalArgumentException("/defect [TASK-12] critical|major|minor|trivial [notă]");
        }
        event(store, project, key, name, minutes, severity, args.isEmpty() ? null : String.join(" ", args), Instant.now());
        return key + ": " + switch (name) {
            case "accept" -> "acceptat.";
            case "reject" -> "respins.";
            case "reopen" -> "redeschis: acceptarea nu mai contează până la un nou /accept.";
            case "human" -> number(minutes) + " minute de lucru ale tale.";
            case "wait" -> number(minutes) + " minute de așteptare (separat de lucrul activ).";
            default -> "defect " + severity + " notat.";
        };
    }

    static void event(ChatStore store, String project, String key, String type, Double minutes, String severity,
                      String note, Instant at) throws Exception {
        store.run("INSERT INTO chat_task_events(project,task_key,type,minutes,severity,note,created_at) VALUES(?,?,?,?,?,?,?)",
            project, key, type, minutes, severity, note, at.toString());
    }

    // ---- a task's token budget ----

    /** Why a message must not be sent: the thread's task has used up its budget. Null: it may go. */
    static String overBudget(ChatStore store, String project, long thread) throws Exception {
        var current = store.rows("SELECT task_key FROM chat_task_context WHERE thread_id=?", thread);
        if (current.isEmpty()) return null;
        String key = (String) current.get(0).get("task_key");
        Long budget = budget(store, project, key);
        if (budget == null || spent(store, project, key)[0] < budget) return null;
        return "bugetul task-ului " + key + " e atins (" + used(store, project, key, budget) + "). Mesajul nu a fost trimis: "
            + "/task " + key + " buget=N îl ridică, buget=off îl scoate.";
    }

    private static Long budget(ChatStore store, String project, String key) throws Exception {
        var rows = store.rows("SELECT tokens FROM chat_task_budget WHERE project=? AND task_key=?", project, key);
        return rows.isEmpty() ? null : ((Number) rows.get(0).get("tokens")).longValue();
    }

    /** {tokens, turns without figures}: new input, cache writes and output; cache reads are not counted. */
    private static long[] spent(ChatStore store, String project, String key) throws Exception {
        var row = store.rows("SELECT sum(coalesce(input_uncached,0)+coalesce(cache_write,0)+coalesce(output,0)) AS n, "
            + "sum(input_uncached IS NULL AND output IS NULL) AS missing FROM chat_turn_metrics WHERE project=? AND task_key=?",
            project, key).get(0);
        return new long[] {row.get("n") == null ? 0 : ((Number) row.get("n")).longValue(),
            row.get("missing") == null ? 0 : ((Number) row.get("missing")).longValue()};
    }

    private static String used(ChatStore store, String project, String key, long budget) throws Exception {
        long[] s = spent(store, project, key);
        return s[0] + " din " + budget + " tokeni" + (s[1] == 0 ? "" : ", plus " + s[1] + " tururi nemăsurate");
    }

    /** "200000", "200k", "1.5m"; null for "off". */
    private static Long tokens(String typed) {
        if (typed.equals("off")) return null;
        Matcher m = Pattern.compile("(\\d+(?:[.,]\\d+)?)([km]?)").matcher(typed);
        if (m.matches()) {
            double n = Double.parseDouble(m.group(1).replace(',', '.'))
                * (m.group(2).equals("m") ? 1_000_000 : m.group(2).equals("k") ? 1_000 : 1);
            if (n >= 1 && n < 1e12) return (long) n;
        }
        throw new IllegalArgumentException("buget=200k | 1.5m | off");
    }

    /** Each agent's work in the thread and what its last turn ran on. */
    private static String work(ChatStore store, long thread) throws Exception {
        StringBuilder b = new StringBuilder();
        for (String agent : ChatStore.AGENTS) {
            Assignment a = Assignment.current(store, thread, agent);
            var last = store.rows("SELECT requested, selected, launched, model, effort, verified FROM chat_turn_metrics WHERE thread_id=? AND agent=? "
                + "AND verified IS NOT NULL ORDER BY id DESC LIMIT 1", thread, agent);
            if (a == null && last.isEmpty()) continue;
            b.append(ThreadHtml.name(agent)).append(": ").append(a == null ? "nicio lucrare deschisă" : a.line());
            if (!last.isEmpty()) {
                var r = last.get(0);
                b.append(" · ultimul tur: cerut ").append(r.get("requested") == null ? "nimic" : r.get("requested"))
                    .append(", ales de router ").append(r.get("selected") == null ? "nimic" : r.get("selected"))
                    .append(", pornit pe ").append("".equals(r.get("launched")) || r.get("launched") == null ? "configurația ta" : r.get("launched"))
                    .append(", observat ").append(r.get("model") == null ? "necunoscut" : r.get("model") + (r.get("effort") == null ? " (efort necunoscut)" : " " + r.get("effort")))
                    .append(" (").append(r.get("verified")).append(")");
            }
            b.append(".\n");
        }
        return b.toString();
    }

    private static String task(ChatStore store, String project, long thread, List<String> args) throws Exception {
        if (args.isEmpty()) {
            var now = store.rows("SELECT * FROM chat_task_context WHERE thread_id=?", thread);
            if (now.isEmpty()) return "Firul nu are task. /task TASK-12 [risc=low|medium|high] [buget=200k] [obiectiv]";
            String key = (String) now.get(0).get("task_key");
            Long budget = budget(store, project, key);
            return "Task: " + key + ", risc " + (now.get(0).get("risk") == null ? "dedus din text" : now.get(0).get("risk"))
                + (budget == null ? ", fără buget." : ", buget: " + used(store, project, key, budget) + ".");
        }
        if (args.get(0).equals("off")) {
            store.run("DELETE FROM chat_task_context WHERE thread_id=?", thread);
            return "Firul nu mai are task.";
        }
        if (!DevTrack.KEY.matcher(args.get(0)).matches()) throw new IllegalArgumentException("/task TASK-12 sau BUG-12");
        String key = key(args.remove(0));
        String risk = null;
        Long budget = null;
        boolean budgeted = false;
        while (!args.isEmpty()) {
            String option = args.get(0).toLowerCase(Locale.ROOT);
            if (option.startsWith("risc=")) {
                risk = option.substring(5).toUpperCase(Locale.ROOT);
                if (!risk.matches("LOW|MEDIUM|HIGH")) throw new IllegalArgumentException("risc=low|medium|high");
            } else if (option.startsWith("buget=")) {
                budget = tokens(option.substring(6));
                budgeted = true;
            } else break;
            args.remove(0);
        }
        // The budget belongs to the task, not the thread: it stays until changed.
        if (budgeted && budget == null) store.run("DELETE FROM chat_task_budget WHERE project=? AND task_key=?", project, key);
        else if (budgeted) store.run("INSERT OR REPLACE INTO chat_task_budget(project,task_key,tokens) VALUES(?,?,?)",
            project, key, budget);
        DevTrack.Task found = DevTrack.find(key);
        store.run("INSERT OR REPLACE INTO chat_task_context(thread_id,task_key,text,requirement,objective,risk,updated_at) "
                + "VALUES(?,?,?,?,?,?,?)", thread, key, found == null ? null : found.text(),
            found == null ? null : found.requirement(), args.isEmpty() ? null : String.join(" ", args), risk, ChatStore.now());
        Long now = budget(store, project, key);
        return "Task: " + key + (found == null ? " (nu l-am găsit în DevTrack: rămâne doar cheia)" : " · " + found.title()) + "."
            + (now == null ? "" : " Buget: " + used(store, project, key, now) + ".");
    }

    private static String key(String typed) {
        Matcher m = DevTrack.KEY.matcher(typed);
        return m.matches() ? m.group(1).toUpperCase(Locale.ROOT) + "-" + Long.parseLong(m.group(2)) : typed;
    }

    private static Double positive(String s, String usage) {
        try {
            double v = Double.parseDouble(s.replace(',', '.'));
            if (v > 0 && v < 100000) return v;
        } catch (NumberFormatException e) {
            // reported below
        }
        throw new IllegalArgumentException(usage);
    }

    // ---- the report ----

    static final Duration FOLLOW_UP = Duration.ofDays(14);

    /** A task's history: when it was accepted (null = not now), rework, the user's minutes, defects since. */
    record Outcome(Instant accepted, boolean reworked, Double human, double waiting, boolean escaped, Instant last) {}

    private static Map<String, Outcome> outcomes(ChatStore store, String project) throws Exception {
        Map<String, Outcome> out = new LinkedHashMap<>();
        for (var e : store.rows("SELECT * FROM chat_task_events WHERE project=? ORDER BY id", project)) {
            String key = (String) e.get("task_key"), type = (String) e.get("type");
            Instant at = Instant.parse((String) e.get("created_at"));
            Outcome o = out.getOrDefault(key, new Outcome(null, false, null, 0, false, at));
            Instant accepted = o.accepted();
            boolean reworked = o.reworked(), escaped = o.escaped();
            Double human = o.human();
            double wait = o.waiting();
            double minutes = e.get("minutes") == null ? 0 : ((Number) e.get("minutes")).doubleValue();
            switch (type) {
                case "accept" -> accepted = accepted == null ? at : accepted;   // accepting twice counts once
                case "reject", "reopen" -> {
                    accepted = null;
                    reworked = true;
                }
                case "human" -> human = (human == null ? 0 : human) + minutes;
                case "wait" -> wait += minutes;
                case "defect" -> escaped |= accepted != null;                    // found after acceptance
                default -> {}
            }
            out.put(key, new Outcome(accepted, reworked, human, wait, escaped, at));
        }
        return out;
    }

    /** The KPIs of the last {@code days} days; a provider's usage is never added to the other's. */
    static String report(ChatStore store, String project, int days, Instant now) throws Exception {
        Instant since = now.minus(Duration.ofDays(days));
        Map<String, Outcome> outcomes = outcomes(store, project);
        var turns = store.rows("SELECT * FROM chat_turn_metrics WHERE project=? ORDER BY id", project);
        StringBuilder out = new StringBuilder("KPI, ultimele " + days + " zile · " + project);

        // Tasks of the window: accepted in it, or not accepted and touched in it.
        Set<String> cohort = new LinkedHashSet<>();
        Map<String, Instant> touched = new LinkedHashMap<>();
        outcomes.forEach((k, o) -> touched.put(k, o.last()));
        for (var t : turns)
            if (t.get("task_key") != null)
                touched.merge((String) t.get("task_key"), OffsetDateTime.parse((String) t.get("started_at")).toInstant(),
                    (a, b) -> a.isAfter(b) ? a : b);
        touched.forEach((k, at) -> {
            Outcome o = outcomes.get(k);
            if (!(o != null && o.accepted() != null ? o.accepted() : at).isBefore(since)) cohort.add(k);
        });
        long accepted = cohort.stream().filter(k -> outcomes.containsKey(k) && outcomes.get(k).accepted() != null).count();
        List<Double> minutes = cohort.stream().map(k -> outcomes.containsKey(k) ? outcomes.get(k).human() : null).toList();
        double recorded = minutes.stream().filter(v -> v != null).mapToDouble(v -> v).sum();
        long unknown = minutes.stream().filter(v -> v == null).count();
        double waiting = cohort.stream().filter(outcomes::containsKey).mapToDouble(k -> outcomes.get(k).waiting()).sum();
        out.append("\nTaskuri: ").append(accepted).append(" acceptate, ").append(cohort.size() - accepted).append(" nerezolvate")
            .append("\nTaskuri acceptate pe zi: ").append(number((double) accepted / days))
            .append("\nTimp uman activ pe task acceptat: ")
            .append(accepted > 0 && unknown == 0 ? number(recorded / accepted) + " min" : "indisponibil")
            .append(" (înregistrate ").append(number(recorded)).append(" min; fără înregistrare: ").append(unknown)
            .append(" taskuri) · așteptare la aprobare: ").append(number(waiting)).append(" min");

        for (String agent : ChatStore.AGENTS) {
            var mine = turns.stream().filter(t -> agent.equals(t.get("agent"))).toList();
            var inWindow = mine.stream().filter(t -> !OffsetDateTime.parse((String) t.get("started_at")).toInstant().isBefore(since)
                || cohort.contains((String) t.get("task_key"))).toList();
            out.append("\n\n").append(agent).append(": ");
            if (inWindow.isEmpty()) {
                out.append("niciun tur măsurat");
                continue;
            }
            Set<String> tasks = new LinkedHashSet<>();
            for (var t : inWindow)
                if (t.get("task_key") != null && cohort.contains((String) t.get("task_key"))) tasks.add((String) t.get("task_key"));
            long unassigned = inWindow.stream().filter(t -> t.get("task_key") == null).count();
            long errors = inWindow.stream().filter(t -> !"ok".equals(t.get("outcome"))).count();
            out.append(inWindow.size()).append(" tururi (").append(errors).append(" eșuate sau întrerupte, ")
                .append(unassigned).append(" fără task)");

            Function<String, RouterKpi.Kpi> kpi = column -> RouterKpi.compute(agent, tasks.stream().map(k -> {
                Outcome o = outcomes.get(k);
                boolean ok = o != null && o.accepted() != null;
                return new RouterKpi.Entry(k, agent, ok,
                    total(mine.stream().filter(t -> k.equals(t.get("task_key"))).toList(), column),
                    o == null ? null : o.human(), o == null ? 0 : o.waiting(),
                    ok && !o.accepted().isAfter(now.minus(FOLLOW_UP)), ok && o.escaped());
            }).toList(), days);
            RouterKpi.Kpi any = kpi.apply("output");
            out.append("\n  tokeni măsurați pe task acceptat (").append(any.accepted()).append(" acceptate): input nou ")
                .append(number(kpi.apply("input_uncached").usagePerAccepted()))
                .append(", cache scris ").append(number(kpi.apply("cache_write").usagePerAccepted()))
                .append(", cache citit ").append(number(kpi.apply("cache_read").usagePerAccepted()))
                .append(", output ").append(number(any.usagePerAccepted()));
            out.append("\n  tokeni în toate tururile: input nou ").append(number(total(inWindow, "input_uncached")))
                .append(", cache scris ").append(number(total(inWindow, "cache_write")))
                .append(", cache citit ").append(number(total(inWindow, "cache_read")))
                .append(", output ").append(number(total(inWindow, "output")))
                .append(", din care raționament ").append(number(total(inWindow, "reasoning")));
            out.append("\n  cost API (estimare la preț de listă, nu cotă de abonament): ")
                .append(number(total(inWindow, "api_cost_estimate"))).append(" USD")
                .append("\n  cotă de abonament pe task: indisponibil (cifrele planului sunt pe tot contul)");
            long clean = tasks.stream().filter(k -> {
                Outcome o = outcomes.get(k);
                return o != null && o.accepted() != null && !o.reworked()
                    && mine.stream().noneMatch(t -> k.equals(t.get("task_key")) && "fail".equals(t.get("gate")));
            }).count();
            out.append("\n  reușite din prima: ").append(any.accepted() == 0 ? "indisponibil" : clean + " din " + any.accepted())
                .append("\n  defecte scăpate (urmărire 14 zile): ")
                .append(any.escapeRate() == null ? "indisponibil" : number(any.escapeRate() * 100) + "%")
                .append(", ").append(any.followUpPending()).append(" taskuri încă în urmărire")
                .append("\n  reîncercări ").append(number(total(inWindow, "retries")))
                .append(", escaladări ").append(number(total(inWindow, "escalations")))
                .append(", durată ").append(number(divide(total(inWindow, "duration_ms"), 1000))).append(" s")
                .append(", overhead rutare ").append(number(divide(total(
                    inWindow.stream().filter(t -> t.get("route_us") != null).toList(), "route_us"), 1000))).append(" ms");
            Map<String, Integer> models = new LinkedHashMap<>();
            for (var t : inWindow)
                models.merge((t.get("model") == null ? "model indisponibil" : t.get("model"))
                    + " / effort " + (t.get("effort") == null ? "indisponibil" : t.get("effort")), 1, Integer::sum);
            out.append("\n  modele: ").append(models);
        }
        out.append(works(store, project, since));
        out.append(comparison(store, project, since));
        return out.toString();
    }

    /** The figures of one agent's pieces of work begun since a moment. {@code cost} null: some turn has no figures. */
    record Works(int count, int completed, int turns, int continuations, int escalations, int switches, int messages, Double cost, int unpriced,
                 Map<String, Integer> states, Map<String, Integer> checks, Double fresh, Double cached, Double minutes) {
        /** All that was spent, also on what did not end, over what was completed; null when not known. */
        Double perCompleted() { return cost == null || completed == 0 ? null : cost / completed; }
    }

    static Works works(ChatStore store, String project, String agent, Instant since) throws Exception {
        int count = 0, completed = 0, turns = 0, continuations = 0, escalations = 0, switches = 0, unpriced = 0;
        double cost = 0;
        List<Map<String, Object>> all = new ArrayList<>();
        Map<String, Integer> states = new java.util.TreeMap<>(), checks = new java.util.TreeMap<>();
        for (var row : store.rows("SELECT id FROM chat_assignments WHERE project=? AND agent=? AND julianday(created_at)>=julianday(?) ORDER BY id",
                project, agent, since.toString())) {
            Assignment a = Assignment.load(store, ((Number) row.get("id")).longValue());
            var mine = store.rows("SELECT * FROM chat_turn_metrics WHERE project=? AND agent=? AND CAST(assignment AS INTEGER)=? ORDER BY id", project, agent, a.id);
            if (mine.isEmpty()) continue;
            count++;
            if (a.outcome == TurnOutcome.State.COMPLETED) completed++;
            continuations += a.continuations;
            escalations += a.escalations;
            states.merge(TurnOutcome.name(a.outcome), 1, Integer::sum);
            checks.merge(a.checks.name().toLowerCase(Locale.ROOT), 1, Integer::sum);
            Object was = null;
            for (var t : mine) {
                turns++;
                double[] c = RouterCard.cost(t);
                if (c == null) unpriced++; else cost += c[0];
                if (was != null && t.get("model") != null && !was.equals(t.get("model"))) switches++;
                if (t.get("model") != null) was = t.get("model");
            }
            all.addAll(mine);
        }
        return new Works(count, completed, turns, continuations, escalations, switches, turns - continuations, unpriced > 0 || count == 0 ? null : cost, unpriced,
            states, checks, total(all, "input_uncached"), total(all, "cache_read"), divide(total(all, "duration_ms"), 60_000));
    }

    /** By piece of work: what a cheap turn that must be done again really costs. */
    private static String works(ChatStore store, String project, Instant since) throws Exception {
        StringBuilder b = new StringBuilder();
        for (String agent : ChatStore.AGENTS) {
            Works w = works(store, project, agent, since);
            if (w.count() == 0) continue;
            b.append("\n  ").append(agent).append(": ").append(w.count()).append(w.count() == 1 ? " lucrare " : " lucrări ").append(w.states()).append(", ").append(w.turns()).append(" tururi, din care ")
                .append(w.messages()).append(" cerute de tine și ").append(w.continuations()).append(" pornite automat; escaladări ").append(w.escalations())
                .append(", schimbări de model ").append(w.switches()).append("; verificare ").append(w.checks())
                .append("\n    cost la preț de listă (nu cotă de abonament): ").append(w.cost() == null ? "indisponibil (" + w.unpriced() + " tururi fără cifre)" : number(w.cost()) + " USD")
                .append(", pe lucrare terminată ").append(number(w.perCompleted())).append(w.perCompleted() == null ? "" : " USD")
                .append("; input nou ").append(number(w.fresh())).append(", cache citit ").append(number(w.cached())).append(", ").append(number(w.minutes())).append(" min");
        }
        return b.isEmpty() ? "" : "\n\nPe lucrare (terminată = spusă de agent și necontrazisă de verificare, nu acceptată de tine):" + b;
    }

    /** Each kind of work by the model it ran on, so the same work is compared; empty without routed messages. */
    private static String comparison(ChatStore store, String project, Instant since) throws Exception {
        var rows = store.rows("SELECT json_extract(r.json,'$.lot') AS lot, m.model AS model, m.effort AS effort, count(*) AS n, "
            + "avg(m.input_uncached) AS input, avg(m.cache_read) AS read, avg(m.output) AS output, avg(m.duration_ms) AS ms, "
            + "sum(m.feedback='good') AS good, sum(m.feedback='bad') AS bad, sum(m.gate='pass') AS pass, sum(m.gate='fail') AS fail "
            + "FROM chat_turn_metrics m JOIN chat_routes r USING(thread_id,seq,agent) WHERE m.project=? AND m.outcome='ok' "
            + "AND julianday(m.started_at)>=julianday(?) AND json_extract(r.json,'$.lot') IS NOT NULL "
            + "GROUP BY 1,2,3 ORDER BY 1,4 DESC", project, since.toString());
        if (rows.isEmpty()) return "";
        StringBuilder b = new StringBuilder("\n\nPe fel de lucru și model (medii pe tur):");
        for (var r : rows)
            b.append("\n  ").append(String.valueOf(r.get("lot")).toLowerCase(Locale.ROOT)).append(" · ").append(r.get("model")).append(' ')
                .append(r.get("effort") == null ? "" : r.get("effort")).append(": ").append(r.get("n")).append(" tururi, input nou ")
                .append(whole(r.get("input"))).append(", cache citit ").append(whole(r.get("read"))).append(", output ")
                .append(whole(r.get("output"))).append(", ").append(number(divide((Double) r.get("ms"), 60_000))).append(" min; mulțumit ")
                .append(whole(r.get("good"))).append(", nemulțumit ").append(whole(r.get("bad"))).append("; teste trecute ")
                .append(whole(r.get("pass"))).append(", picate ").append(whole(r.get("fail")));
        return b.toString();
    }

    /** A sum over rows without a value is NULL: here that is none. */
    private static String whole(Object v) {
        return v == null ? "0" : String.valueOf(Math.round(((Number) v).doubleValue()));
    }

    private static Double divide(Double v, double by) {
        return v == null ? null : v / by;
    }

    /** The sum of a column, or null when any row lacks it (or there is no row). */
    private static Double total(List<Map<String, Object>> rows, String column) {
        if (rows.isEmpty()) return null;
        double sum = 0;
        for (var r : rows) {
            if (r.get(column) == null) return null;
            sum += ((Number) r.get(column)).doubleValue();
        }
        return sum;
    }

    private static String number(Double v) {
        if (v == null) return "indisponibil";
        return v == Math.rint(v) ? String.valueOf(v.longValue()) : String.format(Locale.ROOT, "%.3f", v);
    }

    private Telemetry() {}
}
