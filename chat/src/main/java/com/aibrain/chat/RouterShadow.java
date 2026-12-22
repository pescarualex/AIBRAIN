package com.aibrain.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The router's place in a turn. {@code shadow}: it records what it would choose and changes nothing.
 * {@code adaptive}: each lot of work runs on the cheaper model when {@link Router#applicable} allows
 * it, with the tools the user's own model has; anything in doubt runs as the user set it. No error of
 * its own reaches the turn.
 */
final class RouterShadow {

    private static final ObjectMapper JSON = new ObjectMapper()
        .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);   // rows of older versions

    /**
     * A recipient's turn: the microseconds routing took, the CLI flags (none = the user's model).
     * {@code renew}: the tokens its session has grown to when this turn starts a new one (0: it does not).
     * {@code adaptive}: false when only leaving the router. {@code routed}: the turn runs on a model the router chose
     * (flags that only take a session back to the user's model do not count).
     */
    record Routed(long micros, List<String> flags, String label, boolean escalated, long renew, boolean adaptive, boolean routed) {}

    /**
     * A session above this many tokens ends with its lot of work. Every call reads the whole session
     * again: measured on 9 847 Codex calls (2026-12-14..17) that was 74% of the cost, at a median of 217k.
     */
    static volatile long renewAt = 100_000;   // changed only by tests

    /**
     * Above this many times {@link #renewAt} a session is renewed even inside a piece of work ("continuă") or for a
     * question: the journal and the last exchanges carry the work on. Without it a thread of "continuă" never ended its
     * session (seen: a Codex session at 194k, 18M input tokens in 13 turns, each cut short).
     */
    static volatile double hardRenew = 1.5;   // changed only by tests

    /** One ordinary lot of work in this many runs on the user's model, to compare the cheaper one with. */
    static final int CONTROL = 4;

    /** The mode of a project where the user chose none. AIBRAIN_CHAT_ROUTER changes it (the test suites turn it off). */
    static volatile String byDefault = known(System.getenv("AIBRAIN_CHAT_ROUTER"), "adaptive");

    private static String known(String mode, String otherwise) {
        return mode != null && mode.matches("off|shadow|adaptive") ? mode : otherwise;
    }

    static String mode(ChatStore store, String project) throws Exception {
        return known(store.setting(project, "router"), byDefault);
    }

    /** Whether the user chose the project's mode; else it has the default one. */
    static boolean chosen(ChatStore store, String project) throws Exception {
        return known(store.setting(project, "router"), null) != null;
    }

    static void setMode(ChatStore store, String project, String mode) throws Exception {
        if (!mode.matches("off|shadow|adaptive")) throw new IllegalArgumentException("router: off, shadow sau adaptive, nu " + mode);
        // Sessions that run meanwhile must not be taken later for ones the router started. Those it did
        // start stay marked: their next turn leaves the router's model (see route).
        if (!mode.equals(mode(store, project)))
            store.run("DELETE FROM chat_route_sessions WHERE thread_id IN (SELECT id FROM chat_threads WHERE project=?) "
                + "AND coalesce(json_extract(json,'$.adaptive'),0)=0", project);
        store.saveSetting(project, "router", mode);
    }

    /** Claude keeps a session's model when resumed: only a new session leaves it. */
    private static final String LEFT = "router: sesiune nouă, pe modelul tău";

    /**
     * Codex keeps a session's model when resumed too: {@code codex exec resume} without {@code -m} goes on with the
     * model of the session's last turn, not the configured one (seen on 0.179: a session the router put on terra stayed
     * on terra for 13 turns the router had given back to the user's model). Taken back with the model named.
     */
    private static final String BACK = "router: înapoi pe modelul tău";

    /** Route this message for each recipient and record it; empty when the router is off and was never applied. */
    static Map<String, Routed> route(ChatStore store, String project, long thread, Path cwd, int seq, String message,
                                     boolean plan, List<String> recipients) throws LotReader.Stopped {
        Map<String, Routed> out = new HashMap<>();
        try {
            Boolean verdict = Router.verdict(message);
            String mode = mode(store, project);
            for (String agent : recipients) {
                if (verdict != null) Telemetry.feedback(store, thread, seq, agent, verdict);
                long began = System.nanoTime();
                Router.Session prev = load(store, thread, agent);
                boolean was = prev != null && prev.adaptive();
                if (mode.equals("off")) {
                    List<String> back = ownModelBack(store, thread, agent);
                    if (!was && back.isEmpty()) continue;
                    boolean left = leave(store, thread, agent);
                    store.run("DELETE FROM chat_route_sessions WHERE thread_id=? AND agent=?", thread, agent);
                    if (left || !back.isEmpty())
                        out.put(agent, new Routed((System.nanoTime() - began) / 1000, back, left ? LEFT : BACK, false, 0, false, false));
                    continue;
                }
                boolean adaptive = mode.equals("adaptive");
                Choice c = choose(store, project, thread, cwd, seq, agent, message, plan, adaptive, prev);
                boolean left = c.step() == null && was && c.renew() == 0 && leave(store, thread, agent);
                boolean escalated = c.step() != null && was && c.session().step() > prev.ran();
                save(store, thread, seq, agent, new Router.Turn(c.session().running(c.step() != null), c.transition()), c);
                String label = c.step() != null ? "router: " + c.step().model() + " " + c.step().effort()
                    : left ? LEFT : adaptive ? "router: modelul tău" : null;
                if ("control".equals(c.group())) label += ", pentru comparație";
                if (label != null && c.lot().why() != null) label += " · " + c.lot().why();
                if (adaptive && c.harder() != null)
                    label += " · pare grea: pentru " + c.harder().model() + " scrie „continuă cu " + name(c.harder()) + "”";
                List<String> flags = new ArrayList<>();
                if (c.step() != null) {
                    flags.addAll(model(agent, c.step()));
                    flags.addAll(withoutVirtualLab(agent));
                } else if (c.renew() == 0) {
                    // A resumed Codex session that last ran on another model of the router's stays on it unless told.
                    List<String> back = ownModelBack(store, thread, agent);
                    if (!back.isEmpty()) {
                        flags.addAll(back);
                        if (adaptive && !left) label = label.replace("router: modelul tău", BACK);
                    }
                }
                out.put(agent, new Routed((System.nanoTime() - began) / 1000, flags, label, escalated, c.renew(), adaptive, c.step() != null));
            }
        } catch (LotReader.Stopped s) {
            throw s;
        } catch (Exception e) {
            System.err.println("aibrain-chat: routerul nu a rulat: " + e.getMessage());
        }
        return out;
    }

    /** {@code step}: what the turn runs on, null = the user's model; {@code harder}: a dearer one to propose;
     *  {@code renew}: see {@link Routed}; {@code group}: "cheap" or "control" for work that counts in the comparison. */
    private record Choice(Router.Lot lot, Router.Session session, String transition, Router.Step step, Router.Step harder,
                          long renew, String group) {}

    private static Choice choose(ChatStore store, String project, long thread, Path cwd, int seq, String agent, String message,
                                 boolean plan, boolean adaptive, Router.Session prev) throws Exception {
        var context = store.rows("SELECT * FROM chat_task_context WHERE thread_id=?", thread);
        Map<String, Object> task = context.isEmpty() ? Map.of() : context.get(0);
        String cli = store.state(thread, agent).sessionId();
        boolean was = prev != null && prev.adaptive();
        long size = size(store, thread, agent, cli);
        boolean large = size > renewAt;
        // A resumed Claude session keeps its model, so one that started on the user's is never moved;
        // a large Codex session would pay for reading all of it again on the other model.
        boolean movable = cli == null || was || agent.equals("codex") && !large;
        // Routed work that failed goes one step up, whatever the message asks: nothing to read.
        boolean unhappy = Boolean.FALSE.equals(Router.verdict(message)), decided = was && (unhappy || prev.step() > prev.ran());
        Router.Lot lot = LotReader.read(store, thread, seq, agent, message, plan, task, adaptive && (movable || large) && !decided);
        boolean huge = size > renewAt * hardRenew;
        boolean renew = adaptive && large && !decided && !unhappy && lot.read()
            && (huge || !lot.unfinished() && Router.work(lot.kind()))
            && (seq == Integer.MAX_VALUE || Journal.ready(store, thread, agent, seq));   // a preview writes nothing
        boolean fresh = cli == null || renew;
        Router.Catalog catalog = Router.catalog(agent);
        Router.Turn turn = Router.session(prev, (String) task.get("task_key"), lot, fresh, unhappy, catalog);
        Router.Step own = Agents.configured(agent);
        Router.Step step = adaptive && (movable || renew || lot.asked() != null)
            ? Router.applicable(turn.session(), catalog, own, ThreadChecks.command(store, project, cwd) != null) : null;
        String group = null;
        if (step != null && lot.asked() == null && Router.work(lot.kind())) {
            // Only where the model is being chosen anyway: a comparison must not cost a change of model.
            boolean control = !decided && (fresh || !was) && controlIsDue(store, project, agent);
            group = control ? "control" : "cheap";
            if (control) step = null;
        }
        return new Choice(lot, turn.session(), turn.transition(), step, step == null ? Router.harder(turn.session(), lot, own) : null,
            renew ? size : 0, group);
    }

    /** The tokens in the agent's current CLI session after its last turn; 0 when not known. */
    private static long size(ChatStore store, long thread, String agent, String session) throws Exception {
        ChatEngine.AgentUsage u = session == null ? null : store.usage(thread, agent);
        return u == null || u.last() == null || !session.equals(u.sessionId()) ? 0 : u.last().contextUsed();
    }

    private static boolean controlIsDue(ChatStore store, String project, String agent) throws Exception {
        var n = store.rows("SELECT coalesce(sum(json_extract(r.json,'$.group')='cheap'),0) AS cheap, "
            + "coalesce(sum(json_extract(r.json,'$.group')='control'),0) AS control FROM chat_routes r "
            + "JOIN chat_threads t ON t.id=r.thread_id WHERE t.project=? AND r.agent=?", project, agent).get(0);
        return ((Number) n.get("control")).longValue() < ((Number) n.get("cheap")).longValue() / (CONTROL - 1);
    }

    /** "astra" for gpt-6.2-astra: what the user writes to choose it. */
    private static String name(Router.Step s) {
        return s.model().substring(s.model().lastIndexOf('-') + 1);
    }

    /**
     * The flags that put a resumed Codex session back on the user's model: empty when there is no session, when it is
     * new this turn, or when its last turn ran on the user's model or on one the router does not know (a test mock).
     */
    static List<String> ownModelBack(ChatStore store, long thread, String agent) throws Exception {
        if (!agent.equals("codex")) return List.of();
        String cli = store.state(thread, agent).sessionId();
        ChatEngine.AgentUsage u = cli == null ? null : store.usage(thread, agent);
        String ran = u == null || u.last() == null || !cli.equals(u.sessionId()) ? null : u.last().model();
        Router.Step own = Agents.configured(agent);
        if (ran == null || ran.equals(own.model()) || !Router.catalog(agent).models().containsKey(ran)) return List.of();
        return model(agent, own);
    }

    private static boolean leave(ChatStore store, long thread, String agent) throws Exception {
        if (!agent.equals("claude") || store.state(thread, agent).sessionId() == null) return false;
        store.dropSession(thread, agent);
        return true;
    }

    /** What adaptive mode would do with this message now, per recipient. Nothing is stored. */
    static String preview(ChatStore store, long thread, String project, Path cwd, String typed) throws Exception {
        ChatEngine.Route route = ChatEngine.parse(typed);
        String message = route == null ? typed : route.text();
        StringBuilder out = new StringBuilder("Preview router (mod curent: " + mode(store, project) + "), în adaptive:");
        for (String agent : route == null ? ChatStore.AGENTS : route.recipients()) {
            Choice c = choose(store, project, thread, cwd, Integer.MAX_VALUE, agent, message, route != null && route.plan(), true,
                load(store, thread, agent));
            out.append("\n  ").append(agent).append(": ")
                .append(c.step() != null ? c.step().model() + " " + c.step().effort() : "modelul tău")
                .append(" (").append(c.lot().why() == null ? "" : c.lot().why() + "; ")
                .append("tip ").append(c.lot().kind().name().toLowerCase(Locale.ROOT))
                .append(", risc ").append(c.lot().risk().name().toLowerCase(Locale.ROOT)).append(')')
                .append(c.renew() > 0 ? ", în sesiune nouă (acum are " + UsageText.tokens(c.renew()) + " tokeni)" : "");
        }
        if (ThreadChecks.command(store, project, cwd) == null)
            out.append("\n  Proiectul nu are teste cunoscute: lucrul care schimbă fișiere rămâne pe modelul tău (/check COMANDĂ le setează).");
        return out.toString();
    }

    private static List<String> model(String agent, Router.Step step) {
        return agent.equals("claude") ? List.of("--model", step.model(), "--effort", step.effort())
            : List.of("-m", step.model(), "-c", "model_reasoning_effort=\"" + step.effort() + "\"");
    }

    /** A routed run has the user's tools, except a Virtual Lab server (see {@link Router#VIRTUAL_LAB_ENABLED}). */
    private static List<String> withoutVirtualLab(String agent) throws Exception {
        List<String> out = new ArrayList<>();
        for (String server : Agents.servers(agent)) {
            if (Router.toolAllowed(server)) continue;
            if (agent.equals("claude")) out.addAll(List.of("--disallowedTools", Agents.CLAUDE_DISALLOWED + ",mcp__" + server));
            else out.addAll(List.of("-c", "mcp_servers." + server + ".enabled=false"));
        }
        return out;
    }

    /** A check failed after this agent's answer: the next step, which an adaptive session takes next turn. */
    static void failed(ChatStore store, long thread, int seq, String agent) throws Exception {
        Router.Session s = load(store, thread, agent);
        if (s == null) return;
        Router.Turn turn = Router.failure(s, "verificare picată");
        if (turn.transition() != null) save(store, thread, seq, agent, turn, null);
    }

    private static Router.Session load(ChatStore store, long thread, String agent) throws Exception {
        var rows = store.rows("SELECT json FROM chat_route_sessions WHERE thread_id=? AND agent=?", thread, agent);
        return rows.isEmpty() ? null : JSON.readValue((String) rows.get(0).get("json"), Router.Session.class);
    }

    /** The session's route, and the line of this message: the decision plus the step in use and why it changed. */
    private static void save(ChatStore store, long thread, int seq, String agent, Router.Turn turn, Choice c)
            throws Exception {
        Router.Session s = turn.session();
        store.run("INSERT OR REPLACE INTO chat_route_sessions(thread_id,agent,json,updated_at) VALUES(?,?,?,?)",
            thread, agent, JSON.writeValueAsString(s), ChatStore.now());
        ObjectNode line = JSON.valueToTree(s.decision());
        if (c == null) {
            // A failed check: the message's own line stays, with the lot it was read as.
            var had = store.rows("SELECT json FROM chat_routes WHERE thread_id=? AND seq=? AND agent=?", thread, seq, agent);
            if (!had.isEmpty()) line.setAll((ObjectNode) JSON.readTree((String) had.get(0).get("json")).deepCopy());
        } else {
            line.put("lot", c.lot().kind().name());
            line.put("lotRisk", c.lot().risk().name());
            line.put("why", c.lot().why());
            line.put("group", c.group());
            if (c.renew() > 0) line.put("renewed", c.renew());
        }
        line.put("step", s.step());
        line.put("task", s.task());
        line.put("transition", turn.transition());
        line.put("adaptive", s.adaptive());
        store.saveRoute(thread, seq, agent, s.decision().policy(), JSON.writeValueAsString(line));
    }

    private RouterShadow() {}
}
