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
     * {@code work}: the assignment the turn goes on with, null when it is beside it; {@code counts}: its answer says where
     * the work stands (not one to a question). {@code meant}: for the telemetry. {@code refused}: why the turn must not
     * start (the user asked for a model that cannot be had); null = it may.
     */
    record Routed(long micros, List<String> flags, String label, boolean escalated, long renew, boolean adaptive, boolean routed,
                  Assignment work, boolean counts, Telemetry.Meant meant, String refused) {}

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
        return route(store, project, thread, cwd, seq, message, plan, recipients, false);
    }

    /** {@code auto}: AIBRAIN goes on with the work by itself; {@code message} is its own, not the user's. */
    static Map<String, Routed> route(ChatStore store, String project, long thread, Path cwd, int seq, String message,
                                     boolean plan, List<String> recipients, boolean auto) throws LotReader.Stopped {
        Map<String, Routed> out = new HashMap<>();
        Boolean verdict = auto ? null : Router.verdict(message);
        // Each agent by itself: neither its choice nor its error reaches the other.
        for (String agent : recipients) {
            long began = System.nanoTime();
            try {
                if (verdict != null) Telemetry.feedback(store, thread, seq, agent, verdict);
                Routed r = one(store, project, thread, cwd, seq, agent, message, plan, auto, recipients.size() > 1, began);
                if (r != null) out.put(agent, r);
            } catch (LotReader.Stopped s) {
                throw s;
            } catch (Exception e) {
                System.err.println("aibrain-chat: routerul nu a rulat: " + e.getMessage());
                Routed r = fallback(store, project, thread, seq, agent, message, auto, recipients.size() > 1, began);
                if (r != null) out.put(agent, r);
            }
        }
        return out;
    }

    /**
     * The router broke: what the user asks for now holds, else what they had asked for before, and a session left on another
     * model still goes back. An order that cannot be carried out starts nothing.
     */
    private static Routed fallback(ChatStore store, String project, long thread, int seq, String agent, String message, boolean auto, boolean both, long began) {
        ModelRequest order = auto ? NO_ORDER : ModelRequest.parse(message, agent);
        if (order.problem() != null && !(both && order.foreign())) return refused(notStarted(order), false, began);
        Assignment a = null;
        List<String> flags = List.of();
        boolean known = true;
        try {
            a = Assignment.current(store, thread, agent);
            if (a != null && !a.open()) a = null;
        } catch (Exception e) {
            known = false;     // its row cannot be read either
        }
        String lost = known || order.any() ? "" : " · alegerea ta de dinainte nu poate fi citită";
        Router.Step asked = a == null ? null : a.preference();
        boolean own = false;
        try {
            if (order.any()) {
                Router.Step configured = Agents.configured(agent);
                asked = order.from(agent, asked, a != null && a.own ? configured : running(store, thread, agent, store.state(thread, agent).sessionId(), configured), configured);
                own = order.action() == ModelRequest.Action.CONFIGURED && asked == null;
                flags = Execution.flags(agent, asked == null ? configured : asked);
            } else flags = asked != null ? Execution.flags(agent, asked) : ownModelBack(store, thread, agent);
        } catch (Exception e) {
            if (order.any()) return refused("Mesajul nu a pornit: ai cerut " + order.said() + ", dar " + e.getMessage() + ". Nu am pus alt model în loc.", false, began);
            known = false;
            System.err.println("aibrain-chat: modelul sesiunii nu e cunoscut: " + e.getMessage());
        }
        Router.Step on = step(agent, flags);
        // A broken router gives nothing back that the work did not have; what is not known counts as closed.
        Guard guard = guard(agent, !known || asked != null || a != null && a.closed);
        if (guard.refused() != null) return refused(guard.refused(), false, began);
        String said = asked == null && !own ? "modelul tău" : order.any() ? (own ? "modelul tău" : asked.model() + " " + asked.effort()) + ", cerut de tine pentru mesajul acesta" : a.chosen();
        if (order.any() && order.scope() != ModelRequest.Scope.TURN) try {
            // Kept with the work, as always; a row that cannot be read is replaced, not erased.
            Assignment kept = a != null ? a : Assignment.start(project, thread, agent, seq, message);
            kept.prefer(asked, own, order.scope());
            kept.group = null;
            kept.closed = guard.closed();
            kept.save(store);
            a = kept;
            if (kept.preferred()) said = kept.chosen();
        } catch (Exception e) {
            System.err.println("aibrain-chat: alegerea nu a putut fi păstrată: " + e.getMessage());
        }
        return new Routed((System.nanoTime() - began) / 1000, guard.on(flags), "router: nu a putut decide · " + said + lost + guard.label() + (order.hint() == null ? "" : " · " + order.hint()),
            false, 0, false, false, a, false, new Telemetry.Meant(a == null ? null : a.id, asked != null ? asked.model() + " " + asked.effort() : own ? "configurația ta" : null,
                null, on == null ? "" : on.model() + " " + on.effort()), null);
    }

    private static String notStarted(ModelRequest order) {
        return "Mesajul nu a pornit: " + order.problem() + ". Nu am pus alt model în loc.";
    }

    private static Routed one(ChatStore store, String project, long thread, Path cwd, int seq, String agent, String message,
                              boolean plan, boolean auto, boolean both, long began) throws Exception {
        String mode = mode(store, project);
        boolean adaptive = mode.equals("adaptive");
        Router.Session prev = load(store, thread, agent);
        boolean was = prev != null && prev.adaptive();
        if (mode.equals("off")) {
            Assignment a = Assignment.current(store, thread, agent);
            // Off means no choice by the router. What the user asks for by name is not one.
            ModelRequest order = auto ? NO_ORDER : ModelRequest.parse(message, agent);
            if (!ordered(order, both) && (a == null || !a.preferred())) {
                boolean working = a != null && a.open();
                List<String> back = was && working ? Execution.flags(agent, Agents.configured(agent)) : ownModelBack(store, thread, agent);
                if (!was && back.isEmpty()) return order.hint() == null ? null : new Routed((System.nanoTime() - began) / 1000, List.of(), "router: " + order.hint(),
                    false, 0, false, false, null, false, new Telemetry.Meant(null, null, null, ""), null);
                boolean left = !working && leave(store, thread, agent);
                store.run("DELETE FROM chat_route_sessions WHERE thread_id=? AND agent=?", thread, agent);
                if (!left && back.isEmpty()) return null;
                Router.Step on = left ? null : step(agent, back);
                return new Routed((System.nanoTime() - began) / 1000, left ? List.of() : back, left ? LEFT : BACK, false, 0, false, false, null, false,
                    new Telemetry.Meant(null, null, null, on == null ? "" : on.model() + " " + on.effort()), null);
            }
        }
        Choice c = choose(store, project, thread, cwd, seq, agent, message, plan, adaptive, prev, auto, both);
        if (c.refused() != null) return refused(c.refused(), adaptive, began);
        Assignment a = c.work();
        // Going on by itself, also one step up on the user's own model, opens nothing: only the user's message does.
        Guard guard = guard(agent, c.step() != null || auto && a != null && a.closed);
        if (guard.refused() != null) return refused(guard.refused(), adaptive, began);
        if (a != null && c.counts()) a.closed = guard.closed();
        if (a != null) a.save(store);
        // Work under way keeps its session: the user's model is named in it. Without any, Claude starts a new one.
        boolean stays = a != null && a.seq != seq && a.turns > 0 || c.own();
        boolean left = c.step() == null && was && c.renew() == 0 && !stays && leave(store, thread, agent);
        boolean escalated = c.step() != null && was && !c.asked() && c.session().step() > prev.ran();
        save(store, thread, seq, agent, new Router.Turn(c.session().running(c.step() != null), c.transition()), c);
        String label = c.step() != null ? "router: " + c.step().model() + " " + c.step().effort()
            : left ? LEFT : adaptive || c.own() ? "router: modelul tău" : null;
        if (c.asked() || c.own())
            label += ", cerut de tine " + switch (c.scope()) {
                case TURN -> "pentru mesajul acesta";
                case ASSIGNMENT -> "pentru lucrare";
                case SESSION -> "pentru toată sesiunea";
            };
        if ("control".equals(c.group())) label += ", pentru comparație";
        if (label != null && !c.asked() && !c.own() && c.lot().why() != null) label += " · " + c.lot().why();
        if (adaptive && c.harder() != null)
            label += " · pare grea: pentru " + c.harder().model() + " scrie „continuă cu " + name(c.harder()) + "”";
        List<String> flags = new ArrayList<>();
        if (c.step() != null) {
            flags.addAll(Execution.flags(agent, c.step()));
        } else if (c.renew() == 0 && !left) {
            // A resumed session that last ran on something else stays on it unless told.
            List<String> back = was && stays ? Execution.flags(agent, Agents.configured(agent)) : ownModelBack(store, thread, agent);
            if (!back.isEmpty()) {
                flags.addAll(back);
                if (label != null && !c.own()) label = label.replace("router: modelul tău", BACK);
            }
        }
        // Not in silence: the user's own model would have it.
        if (!guard.label().isEmpty()) label = (label == null ? "router: modelul tău" : label) + guard.label();
        if (c.hint() != null) label = (label == null ? "router: " : label + " · ") + c.hint();
        Router.Step on = step(agent, flags);
        String requested = c.asked() ? c.step().model() + " " + c.step().effort() : c.own() ? "configurația ta" : null;
        String selected = requested != null || !adaptive ? null : c.step() == null ? "modelul tău" : c.step().model() + " " + c.step().effort();
        return new Routed((System.nanoTime() - began) / 1000, guard.on(flags), label, escalated, c.renew(), adaptive, c.step() != null, a, c.counts(),
            new Telemetry.Meant(a == null ? null : a.id, requested, selected, on == null ? "" : on.model() + " " + on.effort()), null);
    }

    private static Routed refused(String why, boolean adaptive, long began) {
        return new Routed((System.nanoTime() - began) / 1000, List.of(), null, false, 0, adaptive, false, null, false, null, why);
    }

    /** What a turn does without, on every way it can start: its flags and the words for the user; {@code refused}: it is not known. */
    private record Guard(boolean closed, List<String> flags, String label, String refused) {
        List<String> on(List<String> model) {
            List<String> all = new ArrayList<>(model);
            all.addAll(flags);
            return all;
        }
    }

    private static Guard guard(String agent, boolean closed) {
        if (!closed) return new Guard(false, List.of(), "", null);
        try {
            List<String> servers = closed(agent);
            return new Guard(true, without(agent, servers), servers.isEmpty() ? "" : " · fără " + String.join(", ", servers)
                + " (Virtual Lab e oprit în AIBRAIN pe modelele alese aici)", null);
        } catch (Exception e) {
            return new Guard(true, List.of(), "", "Mesajul nu a pornit: lista serverelor MCP din configurația " + (agent.equals("claude") ? "Claude" : "Codex")
                + " nu poate fi citită (" + e.getMessage() + "), deci nu pot opri Virtual Lab pentru acest tur.");
        }
    }

    /** Whether the message orders something this agent must answer to: a model meant for the other one is not. */
    private static boolean ordered(ModelRequest order, boolean both) {
        return order.any() || order.problem() != null && !(both && order.foreign());
    }

    /** The model and effort in the flags, null when they name none. */
    private static Router.Step step(String agent, List<String> flags) {
        int m = flags.indexOf(agent.equals("claude") ? "--model" : "-m");
        return m < 0 ? null : new Router.Step(flags.get(m + 1), flags.get(m + 3).replaceAll("^model_reasoning_effort=\"|\"$", ""), false, false);
    }

    /** {@code step}: what the turn runs on, null = the user's model; {@code harder}: a dearer one to propose;
     *  {@code renew}: see {@link Routed}; {@code group}: "cheap" or "control" for work that counts in the comparison.
     *  {@code asked}: the user named the step; {@code own}: they asked for their own configuration. {@code work}: the
     *  assignment, not stored yet; {@code counts}: the turn is about it. */
    private record Choice(Router.Lot lot, Router.Session session, String transition, Router.Step step, Router.Step harder,
                          long renew, String group, boolean asked, boolean own, ModelRequest.Scope scope, Assignment work, boolean counts,
                          String hint, String refused) {
        static Choice refuse(String why) {
            return new Choice(null, null, null, null, null, 0, null, false, false, null, null, false, null, why);
        }
    }

    private static final ModelRequest NO_ORDER = ModelRequest.parse("", "claude");

    private static Choice choose(ChatStore store, String project, long thread, Path cwd, int seq, String agent, String message,
                                 boolean plan, boolean adaptive, Router.Session prev, boolean auto, boolean both) throws Exception {
        var context = store.rows("SELECT * FROM chat_task_context WHERE thread_id=?", thread);
        Map<String, Object> task = context.isEmpty() ? Map.of() : context.get(0);
        String key = (String) task.get("task_key"), cli = store.state(thread, agent).sessionId();
        Router.Catalog catalog = Router.catalog(agent);
        Router.Step own = Agents.configured(agent);

        // 1. What the user orders about the model, before anything is routed.
        ModelRequest order = auto ? NO_ORDER : ModelRequest.parse(message, agent);
        if (order.problem() != null && !(both && order.foreign()))
            return Choice.refuse(notStarted(order));

        // 2. What the message is to the work under way.
        Assignment work = Assignment.current(store, thread, agent);
        Assignment.Relation relation = auto ? Assignment.Relation.CONTINUE : Assignment.relation(message, order.rest(), work, key);
        boolean goesOn = relation != null && relation.goesOn(), fromNew = relation == Assignment.Relation.NEW && work != null;
        if (fromNew) prev = prev == null ? null : prev.running(prev.adaptive());
        boolean was = prev != null && prev.adaptive();
        long size = size(store, thread, agent, cli);
        boolean large = size > renewAt, huge = size > renewAt * hardRenew;
        // A resumed Claude session on the user's model is not moved for a cheaper one (its cache would be rebuilt);
        // a large Codex session would pay for reading all of it again on the other model.
        boolean movable = cli == null || was || agent.equals("codex") && !large;
        // Routed work that failed goes one step up, whatever the message asks: nothing to read.
        boolean unhappy = !auto && Boolean.FALSE.equals(Router.verdict(message)),
            decided = was && !fromNew && !prev.decision().reason().equals(Router.ASKED) && (unhappy || prev.step() > prev.ran());
        // Known already: the work goes on, or the user has named the model and the rules know the rest.
        boolean pinned = order.any() || goesOn && work.preferred();
        boolean ask = adaptive && !auto && !decided && (relation == null ? movable || large || work.preferred()
            : goesOn ? !pinned && (movable && !work.read || large && !huge) : !pinned && (movable || large));
        if (relation == Assignment.Relation.NEW && order.any()) ask = false;
        Router.Lot lot = LotReader.read(store, thread, seq, agent, message, plan, task, ask, work);
        if (relation == null) relation = lot.relation() != null ? lot.relation() : Assignment.guess(message, work);
        goesOn = relation.goesOn();
        boolean isWork = Router.work(lot.kind()) || plan;
        // Another piece of work that is only a question or a commit does not take the place of the one under way.
        boolean fresh = cli == null, starts = relation == Assignment.Relation.NEW && (isWork && adaptive || order.any());
        boolean oneOff = lot.risk() == Router.Risk.HIGH && !lot.read() && (!auto || "HIGH".equals(task.get("risk")));     // a destructive command, or a risk set with /task: this turn's

        // 3. The assignment: goes on, starts, or stays as it is beside this message.
        Assignment a = work;
        if (starts) {
            a = Assignment.start(project, thread, agent, seq, message);
            a.task = key;
            if (work != null && work.scope == ModelRequest.Scope.SESSION) a.prefer(work.preference(), work.own, work.scope);
        } else if (goesOn) {
            a.status = Assignment.ACTIVE;
            a.explain = null;
            if (!auto && !Assignment.goOn(order.rest())) a.objective = Assignment.clip(a.objective.length() > 250 ? a.objective : a.objective + " → " + message, 400);
            if (lot.read() && isWork && !oneOff) {
                lot = new Router.Lot(Assignment.harder(a.kind, lot.kind()), Assignment.riskier(a.risk, lot.risk()), lot.why(), null, true, lot.unfinished(), relation, lot.large());
            } else if (a.read && !oneOff && (auto || !isWork && Assignment.goOn(order.rest()) || !lot.read())) {
                // Short, or not read: still the work it goes on with.
                lot = new Router.Lot(a.kind, a.risk, a.why, null, true, true, relation, a.large);
            }
        }
        if (a != null && (starts || goesOn)) {
            a.large |= lot.large() || !auto && Assignment.large(message);
            if (lot.read() && Router.work(lot.kind()) && !oneOff) {
                a.kind = lot.kind();
                a.risk = lot.risk();
                a.why = lot.why();
                a.read = true;
            }
        }

        // What the user orders outside the project's files stays with this work; also a message beside it can take it back.
        Assignment told = starts || goesOn ? a : work;
        if (!auto && told != null) {
            int had = told.orders.size();
            Operation.hear(told.orders, message, agent, (starts || goesOn) && !plan);
            if (!starts && !goesOn && told.orders.size() < had && seq != Integer.MAX_VALUE) told.save(store);
        }

        // 4. The user's choice: this message's, else the work's (or the session's).
        boolean holds = a != null && (starts || goesOn || a.open() || a.scope == ModelRequest.Scope.SESSION);
        Router.Step forced = holds ? a.preference() : null;
        boolean mine = holds && a.own;
        ModelRequest.Scope scope = holds ? a.scope : null;
        if (order.any()) {
            Router.Step now = forced != null ? forced : mine ? own : running(store, thread, agent, cli, own);
            try {
                forced = order.from(agent, forced, now, own);
            } catch (IllegalArgumentException e) {
                return Choice.refuse("Mesajul nu a pornit: " + e.getMessage() + ". Nu am schimbat efortul sau modelul în locul tău.");
            }
            mine = order.action() == ModelRequest.Action.CONFIGURED && forced == null;
            scope = order.scope();
            if (scope != ModelRequest.Scope.TURN && a != null) {
                a.prefer(forced, mine, scope);
                a.group = null;
            }
        }
        boolean asked = forced != null;

        // 5. A session grown too large ends between turns, also inside its work: the journal and the assignment carry it on.
        boolean between = lot.read() && !lot.unfinished() && Router.work(lot.kind());
        boolean renew = adaptive && large && (!decided && !unhappy && (huge || between) || size > renewAt * hardRenew * 4 / 3)
            && (seq == Integer.MAX_VALUE || ready(store, thread, agent, seq) || size > renewAt * hardRenew * 2);   // a preview writes nothing
        fresh |= renew;

        // 6. The route.
        Router.Session base = prev != null && prev.decision().reason().equals(Router.ASKED) && !asked ? null : prev;
        Router.Lot routed = asked ? new Router.Lot(lot.kind(), lot.risk(), lot.why(), forced, lot.read(), lot.unfinished()) : lot;
        Router.Turn turn = Router.session(base, key, routed, fresh, unhappy && !fromNew, catalog);
        Router.Session s = turn.session();
        boolean onWork = a != null && (starts || goesOn) && Router.work(lot.kind());
        if (goesOn && !asked && a.step > 0 && s.decision().action() == Router.Action.ROUTE && s.step() < a.step) {
            // What it has climbed to it keeps: "continuă" does not go back down.
            int to = Math.min(a.step, s.decision().chain().size() - 1);
            s = new Router.Session(s.task(), s.decision(), to, s.escalations(), s.adaptive(), Math.min(s.ran(), to));
        }
        if (onWork && !asked) {
            if (s.decision().action() == Router.Action.ROUTE) a.step = Math.max(a.step, s.step());
            else if (decided) a.step = Assignment.OWN;
        }
        boolean stays = mine || goesOn && ("control".equals(a.group) || a.step == Assignment.OWN)
            || a != null && a.large && (starts || goesOn) && Router.work(lot.kind());
        Router.Step step = asked ? forced : adaptive && !stays && (movable || renew)
            ? Router.applicable(s, catalog, own, ThreadChecks.command(store, project, cwd) != null) : null;
        String group = goesOn && !asked && !mine && Router.work(lot.kind()) ? a.group : null;
        if (step != null && !asked && Router.work(lot.kind())) {
            // Only at the start of ordinary work, where the model is being chosen anyway: never in the middle of it.
            boolean control = starts && lot.risk() != Router.Risk.HIGH && !decided && (cli == null || renew || !was) && controlIsDue(store, project, agent);
            group = control ? "control" : "cheap";
            if (control) step = null;
        }
        if (onWork && !asked && !mine) a.group = group;
        return new Choice(lot, s, turn.transition(), step, step == null && !mine ? Router.harder(s, lot, own) : null,
            renew ? size : 0, group, asked, mine, scope, holds || starts ? a : null, starts || goesOn, order.hint(), null);
    }

    private static boolean ready(ChatStore store, long thread, String agent, int seq) throws LotReader.Stopped {
        return Journal.ready(store, thread, agent, seq);
    }

    /** What the agent's session last ran on, as far as it is known: what "the same model" means. */
    private static Router.Step running(ChatStore store, long thread, String agent, String cli, Router.Step own) throws Exception {
        if (cli == null) return own;
        for (var r : store.rows("SELECT launched, model, effort FROM chat_turn_metrics WHERE thread_id=? AND agent=? AND session_id=? ORDER BY id DESC LIMIT 1", thread, agent, cli)) {
            String launched = (String) r.get("launched");
            if (launched != null && launched.contains(" ")) return parse(launched);
        }
        return own;
    }

    private static Router.Step parse(String launched) {
        int at = launched.lastIndexOf(' ');
        return new Router.Step(launched.substring(0, at), launched.substring(at + 1), false, false);
    }

    /** The tokens in the agent's current CLI session after its last turn; 0 when not known. */
    private static long size(ChatStore store, long thread, String agent, String session) throws Exception {
        ChatEngine.AgentUsage u = session == null ? null : store.usage(thread, agent);
        return u == null || u.last() == null || !session.equals(u.sessionId()) ? 0 : u.last().contextUsed();
    }

    /** Counted by piece of work, not by turn: a long one is not twenty comparisons. */
    private static boolean controlIsDue(ChatStore store, String project, String agent) throws Exception {
        var n = store.rows("SELECT count(DISTINCT CASE WHEN g='cheap' THEN w END) AS cheap, count(DISTINCT CASE WHEN g='control' THEN w END) AS control "
            + "FROM (SELECT json_extract(r.json,'$.group') AS g, coalesce('a'||json_extract(r.json,'$.assignment'), r.thread_id||'-'||r.seq) AS w "
            + "FROM chat_routes r JOIN chat_threads t ON t.id=r.thread_id WHERE t.project=? AND r.agent=?)", project, agent).get(0);
        return ((Number) n.get("control")).longValue() < ((Number) n.get("cheap")).longValue() / (CONTROL - 1);
    }

    /** "astra" for gpt-6.2-astra: what the user writes to choose it. */
    private static String name(Router.Step s) {
        return s.model().substring(s.model().lastIndexOf('-') + 1);
    }

    /**
     * The flags that put a resumed session back on the user's model and effort; empty when it is there already, when it is
     * new this turn, or when nothing is known of it. Judged from the session's turns, newest first: one that was told its
     * model counts by that (also when it failed, stopped or was not measured), else by what it was seen to run on.
     */
    static List<String> ownModelBack(ChatStore store, long thread, String agent) throws Exception {
        String cli = store.state(thread, agent).sessionId();
        if (cli == null) return List.of();
        Router.Step own = Agents.configured(agent);
        String effort = Agents.written(agent)[1];
        for (var r : store.rows("SELECT launched, model, effort, outcome FROM chat_turn_metrics WHERE thread_id=? AND agent=? AND session_id=? "
                + "ORDER BY id DESC LIMIT 20", thread, agent, cli)) {
            String launched = (String) r.get("launched"), model = (String) r.get("model"), ran = (String) r.get("effort");
            if (launched != null && launched.contains(" "))
                return launched.equals(own.model() + " " + own.effort()) && "ok".equals(r.get("outcome")) ? List.of() : Execution.flags(agent, own);
            boolean known = model != null && ModelRequest.efforts(agent, model) != null;
            if (!known) continue;
            if (!Execution.same(own.model(), model) || effort != null && ran != null && !effort.equals(ran)) return Execution.flags(agent, own);
            if ("ok".equals(r.get("outcome"))) return List.of();
        }
        return List.of();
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
                load(store, thread, agent), false, route == null || route.recipients().size() > 1);
            if (c.refused() != null) {
                out.append("\n  ").append(agent).append(": ").append(c.refused());
                continue;
            }
            out.append("\n  ").append(agent).append(": ")
                .append(c.step() != null ? c.step().model() + " " + c.step().effort() : "modelul tău")
                .append(c.asked() || c.own() ? ", cerut de tine" : "")
                .append(" (").append(c.lot().why() == null ? "" : c.lot().why() + "; ")
                .append("tip ").append(c.lot().kind().name().toLowerCase(Locale.ROOT))
                .append(", risc ").append(c.lot().risk().name().toLowerCase(Locale.ROOT)).append(')')
                .append(c.renew() > 0 ? ", în sesiune nouă (acum are " + UsageText.tokens(c.renew()) + " tokeni)" : "");
        }
        if (ThreadChecks.command(store, project, cwd) == null)
            out.append("\n  Proiectul nu are teste cunoscute: lucrul care schimbă fișiere rămâne pe modelul tău (/check COMANDĂ le setează).");
        return out.toString();
    }

    /**
     * The user's servers a turn on a model chosen here does without: only one named "virtual lab" (see
     * {@link Router#VIRTUAL_LAB_ENABLED}). DevTrack's own machine tools come from the devtrack server, which stays.
     */
    static List<String> closed(String agent) throws Exception {
        return Agents.servers(agent).stream().filter(s -> !Router.toolAllowed(s)).toList();
    }

    private static List<String> without(String agent, List<String> closed) {
        List<String> out = new ArrayList<>();
        if (agent.equals("claude") && !closed.isEmpty())
            out.addAll(List.of("--disallowedTools", Agents.CLAUDE_DISALLOWED + closed.stream().map(s -> ",mcp__" + s).collect(java.util.stream.Collectors.joining())));
        else for (String server : closed) out.addAll(List.of("-c", "mcp_servers." + server + ".enabled=false"));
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
            if (c.work() != null) line.put("assignment", c.work().id);
            line.put("asked", c.asked() || c.own());
        }
        line.put("step", s.step());
        line.put("task", s.task());
        line.put("transition", turn.transition());
        line.put("adaptive", s.adaptive());
        store.saveRoute(thread, seq, agent, s.decision().policy(), JSON.writeValueAsString(line));
    }

    // ---- going on by itself ----

    /** The project's own limits (/router continuari=N, /router buget=N), else AIBRAIN_ROUTER_CONTINUE and the defaults. */
    static Recovery.Limits limits(ChatStore store, String project) throws Exception {
        return new Recovery.Limits((int) number(store.setting(project, "router_times"), number(System.getenv("AIBRAIN_ROUTER_CONTINUE"), Recovery.TIMES)),
            number(store.setting(project, "router_tokens"), Recovery.TOKENS));
    }

    private static long number(String set, long otherwise) {
        try {
            return set == null || set.isBlank() ? otherwise : Math.max(0, Long.parseLong(set.strip()));
        } catch (NumberFormatException e) {
            return otherwise;
        }
    }

    /** Work without progress goes one step up at its next turn, at most to the user's own model. */
    static void escalate(ChatStore store, long thread, int seq, Assignment a) throws Exception {
        Router.Session s = load(store, thread, a.agent);
        Router.Turn up = s == null ? null : Router.failure(s, "fără progres");
        if (up != null && up.transition() != null) {
            save(store, thread, seq, a.agent, up, null);
            a.step = Math.max(a.step, up.session().step());
        } else a.step = Assignment.OWN;
        a.escalations++;
        a.stalled = 0;
    }

    private RouterShadow() {}
}
