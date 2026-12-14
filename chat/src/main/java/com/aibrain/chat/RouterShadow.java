package com.aibrain.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The router's place in a turn. {@code shadow}: it records what it would choose and changes nothing.
 * {@code adaptive}: a session that starts eligible (see {@link Router#applicable}) runs on the chosen
 * model, restricted as in {@link RoutedRun}, and keeps it; anything in doubt runs as the user set it.
 * No error of its own reaches the turn.
 */
final class RouterShadow {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** A recipient's turn: the microseconds routing took, the CLI flags (none = the user's model). */
    record Routed(long micros, List<String> flags, String label, boolean escalated) {}

    static String mode(ChatStore store, String project) throws Exception {
        String m = store.setting(project, "router");
        return "shadow".equals(m) || "adaptive".equals(m) ? m : "off";
    }

    static void setMode(ChatStore store, String project, String mode) throws Exception {
        if (!mode.matches("off|shadow|adaptive")) throw new IllegalArgumentException("router: off, shadow sau adaptive, nu " + mode);
        // Sessions that run meanwhile must not be taken later for ones the router started. Those it did
        // start stay marked: their next turn leaves the router's model (see route).
        if (!mode.equals(mode(store, project)))
            store.run("DELETE FROM chat_route_sessions WHERE thread_id IN (SELECT id FROM chat_threads WHERE project=?) "
                + "AND coalesce(json_extract(json,'$.adaptive'),0)=0", project);
        store.saveSetting(project, "router", mode.equals("off") ? null : mode);
    }

    /** Claude keeps a session's model when resumed (Codex takes the configured one): only a new session leaves it. */
    private static final String LEFT = "router: sesiune nouă, pe modelul tău";

    /** Route this message for each recipient and record it; empty when the router is off and was never applied. */
    static Map<String, Routed> route(ChatStore store, String project, long thread, Path cwd, int seq, String message,
                                     boolean plan, List<String> recipients) {
        Map<String, Routed> out = new HashMap<>();
        try {
            String mode = mode(store, project);
            for (String agent : recipients) {
                long began = System.nanoTime();
                Router.Session prev = load(store, thread, agent);
                boolean was = prev != null && prev.adaptive();
                if (mode.equals("off")) {
                    if (!was) continue;
                    boolean left = leave(store, thread, agent);
                    store.run("DELETE FROM chat_route_sessions WHERE thread_id=? AND agent=?", thread, agent);
                    if (left) out.put(agent, new Routed((System.nanoTime() - began) / 1000, List.of(), LEFT, false));
                    continue;
                }
                var context = store.rows("SELECT * FROM chat_task_context WHERE thread_id=?", thread);
                Map<String, Object> task = context.isEmpty() ? Map.of() : context.get(0);
                String risk = (String) task.get("risk");
                boolean fresh = store.state(thread, agent).sessionId() == null;
                Router.Turn turn = Router.session(prev, (String) task.get("task_key"), text(task),
                    risk == null ? null : Router.Risk.valueOf(risk), message, plan, fresh, Router.catalog(agent));
                Router.Session session = turn.session();
                String why = turn.transition();

                Router.Step step = mode.equals("adaptive")
                    ? Router.applicable(session, Router.catalog(agent), store.setting(project, "check") != null) : null;
                if (!fresh && !was) step = null;   // a running session keeps the model it started on
                List<String> flags = new ArrayList<>();
                if (step != null) {
                    List<String> limits = restrictions(agent, cwd);
                    if (limits == null) {
                        step = null;
                        why = "restricțiile rulării nu pot fi stabilite: modelul tău";
                    } else {
                        flags.addAll(limits);
                        flags.addAll(model(agent, step));
                    }
                }
                if (step == null && was && why == null) why = "revine la modelul tău" + Router.CACHE_NOTE;
                boolean left = step == null && was && leave(store, thread, agent);
                boolean escalated = step != null && was && session.step() > prev.ran();
                session = session.running(step != null);
                save(store, thread, seq, agent, new Router.Turn(session, why));
                out.put(agent, new Routed((System.nanoTime() - began) / 1000, flags,
                    step != null ? "router: " + step.model() + " " + step.effort() : left ? LEFT : null, escalated));
            }
        } catch (Exception e) {
            System.err.println("aibrain-chat: routerul nu a rulat: " + e.getMessage());
        }
        return out;
    }

    private static boolean leave(ChatStore store, long thread, String agent) throws Exception {
        if (!agent.equals("claude") || store.state(thread, agent).sessionId() == null) return false;
        store.dropSession(thread, agent);
        return true;
    }

    /** What adaptive mode would do with this message now, per recipient. Nothing is run or stored. */
    static String preview(ChatStore store, long thread, String project, String typed) throws Exception {
        ChatEngine.Route route = ChatEngine.parse(typed);
        String message = route == null ? typed : route.text();
        boolean plan = route != null && route.plan();
        StringBuilder out = new StringBuilder("Preview router (mod curent: " + mode(store, project) + "), în adaptive:");
        var context = store.rows("SELECT * FROM chat_task_context WHERE thread_id=?", thread);
        Map<String, Object> task = context.isEmpty() ? Map.of() : context.get(0);
        String risk = (String) task.get("risk");
        boolean check = store.setting(project, "check") != null;
        for (String agent : route == null ? ChatStore.AGENTS : route.recipients()) {
            boolean fresh = store.state(thread, agent).sessionId() == null;
            Router.Session prev = load(store, thread, agent);
            Router.Session s = Router.session(prev, (String) task.get("task_key"), text(task),
                risk == null ? null : Router.Risk.valueOf(risk), message, plan, fresh, Router.catalog(agent)).session();
            Router.Step step = !fresh && (prev == null || !prev.adaptive()) ? null
                : Router.applicable(s, Router.catalog(agent), check);
            out.append("\n  ").append(agent).append(": ");
            if (step != null) out.append(step.model()).append(' ').append(step.effort());
            else if (!fresh && (prev == null || !prev.adaptive()))
                out.append("modelul tău (sesiunea în curs îl păstrează; /new pentru una nouă)");
            else out.append("modelul tău (tip ").append(s.decision().kind().name().toLowerCase(Locale.ROOT))
                .append(", risc ").append(s.decision().risk().name().toLowerCase(Locale.ROOT))
                .append(check ? ")" : "; modificările cer /check și /task … risc=low)");
        }
        return out.toString();
    }

    private static List<String> model(String agent, Router.Step step) {
        return agent.equals("claude") ? List.of("--model", step.model(), "--effort", step.effort())
            : List.of("-m", step.model(), "-c", "model_reasoning_effort=\"" + step.effort() + "\"");
    }

    /** The flags of {@link RoutedRun} for this folder; null when they cannot be established. */
    private static List<String> restrictions(String agent, Path cwd) {
        try {
            if (agent.equals("claude")) {
                Path config = Path.of(System.getenv().getOrDefault("HOME", System.getProperty("user.home")), ".claude.json");
                return RoutedRun.claudeFlags(Files.isRegularFile(config)
                    ? JSON.readTree(config.toFile()).path("mcpServers") : null);
            }
            Set<String> listed = codexServers(cwd, RoutedRun.codexFeatureFlags());
            if (listed == null) return null;
            List<String> flags = RoutedRun.codexFlags(listed);
            Set<String> left = codexServers(cwd, flags);
            return left != null && RoutedRun.APPROVED_SERVERS.containsAll(left) ? flags : null;
        } catch (Exception e) {
            System.err.println("aibrain-chat: restricțiile rulării: " + e.getMessage());
            return null;
        }
    }

    /** The enabled MCP servers {@code codex mcp list} shows with these flags; null when it cannot say. */
    private static Set<String> codexServers(Path cwd, List<String> flags) throws Exception {
        List<String> cmd = new ArrayList<>(List.of(Agents.bin("AIBRAIN_CHAT_CODEX_BIN", "codex")));
        cmd.addAll(flags);
        cmd.addAll(List.of("mcp", "list", "--json"));
        Agents.Proc p = Agents.Proc.run(cmd, cwd, "", line -> {});
        if (p.exit() != 0) return null;
        var list = JSON.readTree(p.stdout());
        if (list == null || !list.isArray()) return null;
        Set<String> names = new HashSet<>();
        for (var s : list) if (s.path("enabled").asBoolean(true)) names.add(s.path("name").asText());
        return names;
    }

    /** A check failed after this agent's answer: the next step, which an adaptive session takes next turn. */
    static void failed(ChatStore store, long thread, int seq, String agent) throws Exception {
        Router.Session s = load(store, thread, agent);
        if (s == null) return;
        Router.Turn turn = Router.verifiedFailure(s);
        if (turn.transition() != null) save(store, thread, seq, agent, turn);
    }

    private static String text(Map<String, Object> task) {
        StringBuilder b = new StringBuilder();
        for (String key : List.of("text", "requirement", "objective"))
            if (task.get(key) != null) b.append(task.get(key)).append('\n');
        return b.length() == 0 ? null : b.toString();
    }

    private static Router.Session load(ChatStore store, long thread, String agent) throws Exception {
        var rows = store.rows("SELECT json FROM chat_route_sessions WHERE thread_id=? AND agent=?", thread, agent);
        return rows.isEmpty() ? null : JSON.readValue((String) rows.get(0).get("json"), Router.Session.class);
    }

    /** The session's route, and the line of this message: the decision plus the step in use and why it changed. */
    private static void save(ChatStore store, long thread, int seq, String agent, Router.Turn turn) throws Exception {
        Router.Session s = turn.session();
        store.run("INSERT OR REPLACE INTO chat_route_sessions(thread_id,agent,json,updated_at) VALUES(?,?,?,?)",
            thread, agent, JSON.writeValueAsString(s), ChatStore.now());
        ObjectNode line = JSON.valueToTree(s.decision());
        line.put("step", s.step());
        line.put("task", s.task());
        line.put("transition", turn.transition());
        line.put("adaptive", s.adaptive());
        store.saveRoute(thread, seq, agent, s.decision().policy(), JSON.writeValueAsString(line));
    }

    private RouterShadow() {}
}
