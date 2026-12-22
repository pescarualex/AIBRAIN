package com.aibrain.chat;

import com.fasterxml.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * What a turn looked at and what it got back, read from the CLI's event stream: the evidence that the work moved, whatever
 * the answer says of it. Each command, file read or tool call is one entry, and with its output another, so the same test
 * with another result is new and the same result again is not. Times and generated ids are left out.
 */
final class Findings {

    private static final Pattern NOISE = Pattern.compile("\\d+(?:[.,:]\\d+)*\\s?(?:ms|s|secs?|seconds?|min|minutes?)\\b|\\b\\d{4}-\\d\\d-\\d\\d\\b|\\b\\d{1,2}:\\d\\d(?::\\d\\d)?(?:[.,]\\d+)?\\b|\\b[0-9a-f]{7,}\\b|/tmp/\\S+|\\s+"),
        SHOWN = Pattern.compile("\\s*(?:2>&1|\\|\\s*(?:head|tail)\\b[^|;&]*$)");

    private final Path cwd;
    private final Set<String> seen = new LinkedHashSet<>();
    /** Claude's calls by id, until their result comes. */
    private final Map<String, String> calls = new HashMap<>();
    private boolean heard;

    Findings(Path cwd) { this.cwd = cwd; }

    /** Null when the CLI reported nothing of what it did: then nothing is known, which is not the same as nothing done. */
    synchronized Set<String> seen() { return heard ? new LinkedHashSet<>(seen) : null; }

    synchronized void claude(JsonNode n) {
        if (n.path("parent_tool_use_id").isTextual()) return;     // a subagent's own work
        String type = n.path("type").asText();
        if (!type.equals("assistant") && !type.equals("user")) return;
        heard = true;
        for (JsonNode b : n.path("message").path("content")) {
            if (b.path("type").asText().equals("tool_use")) {
                String key = key(AgentSteps.claudeTool(b.path("name").asText(""), b.path("input"), cwd));
                if (key != null) calls.put(b.path("id").asText(), key);
            } else if (b.path("type").asText().equals("tool_result")) {
                StringBuilder out = new StringBuilder(b.path("content").asText(""));
                for (JsonNode c : b.path("content")) out.append(c.path("text").asText(""));
                result(calls.get(b.path("tool_use_id").asText()), out.toString());
            }
        }
    }

    synchronized void codex(JsonNode n) {
        JsonNode item = n.path("item");
        if (item.isMissingNode()) return;
        heard = true;
        String key = switch (item.path("type").asText()) {
            case "command_execution" -> key(new ChatEngine.Step("run", AgentSteps.command(item.path("command").asText(""))));
            case "mcp_tool_call" -> key(new ChatEngine.Step("tool", item.path("server").asText("") + " · " + item.path("tool").asText("") + " " + item.path("arguments")));
            case "web_search" -> key(new ChatEngine.Step("web", item.path("query").asText("")));
            default -> null;
        };
        if (key == null || !n.path("type").asText().equals("item.completed")) return;
        JsonNode got = item.path("result");
        result(key, item.path("exit_code").asText("") + " " + item.path("aggregated_output").asText("") + (got.isMissingNode() ? "" : got.toString()));
    }

    private String key(ChatEngine.Step s) {
        if (!s.kind().matches("read|search|run|web|tool|agent")) return null;     // a file it changed is told by the diff
        String key = s.kind() + ":" + SHOWN.matcher(s.text()).replaceAll("").replaceAll("\\s+", " ").strip();
        seen.add(key);
        return key;
    }

    private void result(String key, String output) {
        String out = NOISE.matcher(output).replaceAll(" ").strip();
        if (key != null && !out.isEmpty()) seen.add(key + "=" + Assignment.hash(out));
    }
}
