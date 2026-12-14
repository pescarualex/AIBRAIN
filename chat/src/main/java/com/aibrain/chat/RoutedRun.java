package com.aibrain.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * The only way a run the router chose may be launched, and what it may reach. Nothing calls it yet:
 * there is no adaptive execution, and the chat's own turns, which the user starts, do not pass here.
 *
 * <p>Tool sources are allowed by name, not denied: a run sees the approved MCP servers only, no
 * plugins and no subagents, so a server we do not know yet (the Virtual Lab's) is not there. What a
 * shell command can reach is not limited by this; that needs the CLI's or the system's sandbox.
 */
final class RoutedRun {

    static final Set<String> APPROVED_SERVERS = Set.of("devtrack");

    private static final String CLAUDE_DISALLOWED = "Task,Agent," + Agents.CLAUDE_DISALLOWED;
    private static final List<String> CODEX_OFF =
        List.of("plugins", "apps", "browser_use", "computer_use", "multi_agent", "multi_agent_v2");
    private static final ObjectMapper JSON = new ObjectMapper();

    /** {@code configured}: the user's Claude MCP servers, by name; only the approved ones are passed on. */
    static List<String> claudeFlags(JsonNode configured) {
        ObjectNode servers = JSON.createObjectNode();
        for (String name : APPROVED_SERVERS)
            if (configured != null && configured.has(name)) servers.set(name, configured.get(name));
        ObjectNode config = JSON.createObjectNode();
        config.set("mcpServers", servers);
        return List.of("--strict-mcp-config", "--mcp-config", config.toString(), "--disallowedTools", CLAUDE_DISALLOWED);
    }

    /** Flags that switch off Codex's plugins and subagents; their servers are then not listed. */
    static List<String> codexFeatureFlags() {
        List<String> out = new ArrayList<>();
        for (String f : CODEX_OFF) out.addAll(List.of("--disable", f));
        return out;
    }

    /** {@code listed}: the servers {@code codex mcp list} shows with {@link #codexFeatureFlags}. */
    static List<String> codexFlags(Set<String> listed) {
        List<String> out = codexFeatureFlags();
        for (String name : listed.stream().sorted().toList())
            if (!APPROVED_SERVERS.contains(name)) out.addAll(List.of("-c", "mcp_servers." + name + ".enabled=false"));
        return out;
    }

    /**
     * One attempt. {@code servers}: the MCP servers the CLI says the run has; {@code tools}: those it
     * called; {@code check}: the project's check after it, null when it did not run.
     */
    record Attempt(Set<String> servers, List<String> tools, Router.Failure failure, Boolean check) {}

    /** A provider adapter: runs one step with these restrictions. */
    interface Runner {
        Attempt run(String provider, Router.Step step, List<String> restrictions) throws Exception;
    }

    enum Status {
        /** The mandatory check passed: it may go to the user (or an approved gate) for acceptance. */
        VERIFIED,
        /** Not allowed to run or to count: not a failure of the model, and no other model is tried. */
        BLOCKED,
        /** The attempts allowed are spent. */
        FAILED
    }

    record Report(Status status, String reason, List<Router.Step> attempts) {}

    static Report run(Router.Decision decision, List<String> restrictions, boolean approved, Runner runner) throws Exception {
        List<Router.Step> attempts = new ArrayList<>();
        if (decision.action() != Router.Action.ROUTE)
            return new Report(Status.BLOCKED, "nu e o rută de executat: " + decision.action(), attempts);
        int step = 0, retries = 0, escalations = 0;
        boolean needsApproval = decision.needsApproval();
        while (true) {
            Router.Step now = decision.chain().get(step);
            if ((needsApproval || now.needsApproval()) && !approved)
                return new Report(Status.BLOCKED, "cere aprobarea ta", attempts);
            attempts.add(now);
            Attempt a = runner.run(decision.provider(), now, restrictions);
            String forbidden = forbidden(a);
            if (forbidden != null) return new Report(Status.BLOCKED, forbidden, attempts);
            Router.Failure failure = a.failure();
            if (failure == null) {
                if (a.check() == null)
                    return new Report(Status.BLOCKED, "lipsește dovada obligatorie: verificarea proiectului nu a rulat", attempts);
                if (a.check()) return new Report(Status.VERIFIED, "verificarea trece", attempts);
                failure = Router.Failure.IMPLEMENTATION;
            }
            Router.Next next = Router.next(decision, step, retries, escalations, failure, a.check() != null && !a.check());
            if (next.stop()) return new Report(Status.FAILED, next.reason(), attempts);
            if (next.step() == step) retries++;
            else {
                escalations++;
                retries = 0;
                step = next.step();
            }
        }
    }

    /** What the attempt reached that it may not, or null. */
    private static String forbidden(Attempt a) {
        for (String s : a.servers())
            if (!APPROVED_SERVERS.contains(s)) return "server MCP neaprobat în rulare: " + s;
        for (String t : a.tools()) {
            if (!Router.toolAllowed(t)) return "unealtă interzisă: " + t;
            if (t.startsWith("mcp__") && APPROVED_SERVERS.stream().noneMatch(s -> t.startsWith("mcp__" + s + "__")))
                return "unealtă de la un server neaprobat: " + t;
        }
        return null;
    }

    private RoutedRun() {}
}
