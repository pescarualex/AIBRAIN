package com.aibrain.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Shadow mode: what the router would choose for each session, kept in the database. It changes
 * nothing about the turn, and no error of its own reaches it.
 */
final class RouterShadow {

    private static final ObjectMapper JSON = new ObjectMapper();

    static String mode(ChatStore store, String project) throws Exception {
        return "shadow".equals(store.setting(project, "router")) ? "shadow" : "off";
    }

    static void setMode(ChatStore store, String project, String mode) throws Exception {
        if (!mode.equals("shadow") && !mode.equals("off")) throw new IllegalArgumentException("router: shadow sau off, nu " + mode);
        store.saveSetting(project, "router", mode.equals("off") ? null : mode);
    }

    /** Record the route of this message for each recipient; returns the microseconds each took. */
    static Map<String, Long> route(ChatStore store, String project, long thread, int seq, String message, boolean plan,
                                   List<String> recipients) {
        Map<String, Long> took = new HashMap<>();
        try {
            if (!mode(store, project).equals("shadow")) return took;
            for (String agent : recipients) {
                long began = System.nanoTime();
                var context = store.rows("SELECT * FROM chat_task_context WHERE thread_id=?", thread);
                Map<String, Object> task = context.isEmpty() ? Map.of() : context.get(0);
                String risk = (String) task.get("risk");
                Router.Turn turn = Router.session(load(store, thread, agent), (String) task.get("task_key"),
                    text(task), risk == null ? null : Router.Risk.valueOf(risk), message, plan,
                    store.state(thread, agent).sessionId() == null, Router.catalog(agent));
                save(store, thread, seq, agent, turn);
                took.put(agent, (System.nanoTime() - began) / 1000);
            }
        } catch (Exception e) {
            System.err.println("aibrain-chat: routerul (shadow) nu a salvat decizia: " + e.getMessage());
        }
        return took;
    }

    /** A check failed after this agent's answer: record the escalation the router would recommend. */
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
        store.saveRoute(thread, seq, agent, s.decision().policy(), JSON.writeValueAsString(line));
    }

    private RouterShadow() {}
}
