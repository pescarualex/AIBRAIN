package com.aibrain.chat;

import com.aibrain.chat.ChatEngine.Step;
import com.fasterxml.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * What an agent is doing, read from the CLI's own event stream while it works: Claude Code's
 * {@code stream-json} (tool_use, thinking and text blocks of the assistant messages) and Codex's
 * {@code exec --json} items (commands, file changes, reasoning, messages). Each event becomes a short
 * {@link Step}; paths inside the project are shown relative to it.
 */
final class AgentSteps {

    static final int CLIP = 220;

    /** Steps of one Claude stream-json line (an assistant message of the main agent; none for others). */
    static List<Step> claude(JsonNode line, Path cwd) {
        List<Step> out = new ArrayList<>();
        if (line == null || !"assistant".equals(line.path("type").asText())) return out;
        if (!line.path("parent_tool_use_id").isMissingNode() && !line.path("parent_tool_use_id").isNull()) return out;   // a subagent's own work
        for (JsonNode b : line.path("message").path("content")) {
            switch (b.path("type").asText()) {
                case "tool_use" -> out.add(claudeTool(b.path("name").asText(""), b.path("input"), cwd));
                case "thinking" -> {
                    String t = b.path("thinking").asText("");
                    if (!t.isBlank()) out.add(new Step("think", full(t)));
                }
                case "text" -> {
                    String t = b.path("text").asText("");
                    if (!t.isBlank()) out.add(new Step("note", full(t)));
                }
                default -> {}
            }
        }
        return out;
    }

    static Step claudeTool(String name, JsonNode in, Path cwd) {
        return switch (name) {
            case "Read" -> new Step("read", path(in.path("file_path").asText(""), cwd));
            case "Edit", "MultiEdit" -> new Step("edit", path(in.path("file_path").asText(""), cwd));
            case "Write" -> new Step("write", path(in.path("file_path").asText(""), cwd));
            case "NotebookEdit" -> new Step("edit", path(in.path("notebook_path").asText(""), cwd));
            case "Bash" -> new Step("run", clip(firstLine(in.path("command").asText(""))));
            case "Grep" -> new Step("search", clip("„" + in.path("pattern").asText("") + "”"
                + (in.hasNonNull("path") ? " în " + path(in.path("path").asText(""), cwd) : "")));
            case "Glob" -> new Step("search", clip(in.path("pattern").asText("")));
            case "WebFetch" -> new Step("web", clip(in.path("url").asText("")));
            case "WebSearch" -> new Step("web", clip(in.path("query").asText("")));
            case "Task", "Agent" -> new Step("agent", clip(in.path("description").asText(in.path("prompt").asText(""))));
            case "TodoWrite" -> new Step("plan", clip(todo(in.path("todos"))));
            default -> new Step("tool", clip(name.startsWith("mcp__") ? name.substring(5).replace("__", " · ") : name));
        };
    }

    /** The task in progress (or the next one) of a TodoWrite list. */
    private static String todo(JsonNode todos) {
        String next = null;
        int done = 0, all = 0;
        for (JsonNode t : todos) {
            all++;
            String st = t.path("status").asText("");
            if (st.equals("completed")) done++;
            if (st.equals("in_progress")) return t.path("activeForm").asText(t.path("content").asText("")) + " (" + done + "/" + all + ")";
            if (next == null && st.equals("pending")) next = t.path("content").asText("");
        }
        return next != null ? next + " (" + done + "/" + all + ")" : "listă actualizată (" + done + "/" + all + ")";
    }

    /** Codex exec --json: one step per item (commands when they start, the rest when complete). */
    static final class Codex {
        private final Path cwd;
        private final Set<String> seen = new HashSet<>();

        Codex(Path cwd) { this.cwd = cwd; }

        List<Step> line(JsonNode n) {
            List<Step> out = new ArrayList<>();
            if (n == null) return out;
            String type = n.path("type").asText();
            if (!type.equals("item.started") && !type.equals("item.completed")) return out;
            JsonNode item = n.path("item");
            String kind = item.path("type").asText();
            String id = item.path("id").asText("") + ":" + kind;
            boolean started = type.equals("item.started");
            switch (kind) {
                case "command_execution" -> {
                    if (seen.add(id)) out.add(new Step("run", clip(command(item.path("command").asText("")))));
                }
                case "file_change" -> {
                    if (started || !seen.add(id)) break;
                    for (JsonNode ch : item.path("changes")) {
                        String k = ch.path("kind").asText("update");
                        out.add(new Step(k.equals("add") ? "write" : k.equals("delete") ? "delete" : "edit",
                            path(ch.path("path").asText(""), cwd)));
                    }
                }
                case "reasoning" -> {
                    if (started || !seen.add(id)) break;
                    String t = reasoning(item.path("text").asText(""));
                    if (!t.isBlank()) out.add(new Step("think", full(t)));
                }
                case "agent_message" -> {
                    if (started || !seen.add(id)) break;
                    String t = item.path("text").asText("");
                    if (!t.isBlank()) out.add(new Step("note", full(t)));
                }
                case "mcp_tool_call" -> {
                    if (seen.add(id)) out.add(new Step("tool", clip(item.path("server").asText("") + " · " + item.path("tool").asText(""))));
                }
                case "web_search" -> {
                    String q = item.path("query").asText("");
                    if (!q.isBlank() && seen.add(id)) out.add(new Step("web", clip(q)));
                }
                case "todo_list" -> {
                    if (started || !seen.add(id)) break;
                    int done = 0, all = 0;
                    String next = null;
                    for (JsonNode t : item.path("items")) {
                        all++;
                        if (t.path("completed").asBoolean(false)) done++;
                        else if (next == null) next = t.path("text").asText("");
                    }
                    out.add(new Step("plan", clip((next != null ? next : "listă actualizată") + " (" + done + "/" + all + ")")));
                }
                default -> {}
            }
            return out;
        }
    }

    /** "bash -lc 'cd x && rg y'" → "cd x && rg y": the shell wrapper Codex puts around commands. */
    static String command(String c) {
        String s = c.strip();
        for (String pre : new String[]{"/bin/bash -lc ", "bash -lc ", "/bin/sh -c ", "sh -c ", "/bin/zsh -lc ", "zsh -lc "}) {
            if (s.startsWith(pre)) {
                s = s.substring(pre.length()).strip();
                if (s.length() >= 2 && (s.charAt(0) == '\'' || s.charAt(0) == '"') && s.charAt(s.length() - 1) == s.charAt(0))
                    s = s.substring(1, s.length() - 1);
                break;
            }
        }
        return firstLine(s);
    }

    /** Codex reasoning summaries start with a bold title: keep the title, else the first line. */
    static String reasoning(String t) {
        String s = t.strip();
        if (s.startsWith("**")) {
            int end = s.indexOf("**", 2);
            if (end > 2) return s.substring(2, end).strip();
        }
        return firstLine(s);
    }

    /** A path inside the project, relative to it; others as given. */
    static String path(String p, Path cwd) {
        if (p == null || p.isBlank()) return "?";
        try {
            Path abs = Path.of(p);
            if (cwd != null && abs.isAbsolute() && abs.startsWith(cwd)) {
                String rel = cwd.relativize(abs).toString();
                return clip(rel.isEmpty() ? "." : rel);
            }
        } catch (Exception ignore) {
            // not a path: shown as is
        }
        return clip(p);
    }

    static String firstLine(String s) {
        String t = s.strip();
        int nl = t.indexOf('\n');
        return nl < 0 ? t : t.substring(0, nl).strip() + " …";
    }

    /** Most characters kept of what the agent writes or thinks while it works. */
    static final int FULL = 4000;

    /**
     * What the agent writes or thinks while it works, whole (TASK-295): its lines kept, runs of blank
     * lines made one, at most {@value #FULL} characters.
     */
    static String full(String s) {
        String t = s.replace("\r\n", "\n").replace('\r', '\n').strip().replaceAll("[ \t]+\n", "\n").replaceAll("\n{3,}", "\n\n");
        return t.length() <= FULL ? t : t.substring(0, FULL - 1).strip() + "…";
    }

    /** One line, at most CLIP characters. */
    static String clip(String s) {
        String t = s.strip().replaceAll("\\s+", " ");
        return t.length() <= CLIP ? t : t.substring(0, CLIP - 1).strip() + "…";
    }

    private AgentSteps() {}
}
