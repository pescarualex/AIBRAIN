package com.aibrain.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * What a turn was started on against what it ran on. Codex writes both in its session file (turn_context), Claude Code
 * on every answer line of its transcript. Only what the turn itself wrote counts: without that evidence the turn is UNVERIFIED, never taken as right.
 */
final class Execution {

    static final String MATCH = "MATCH", MISMATCH = "MISMATCH", UNVERIFIED = "UNVERIFIED";
    private static final ObjectMapper JSON = new ObjectMapper();

    /** The model and effort seen in a session; either may be null. */
    record Seen(String model, String effort) {}

    /** The flags for a step, in the words of each CLI. */
    static List<String> flags(String agent, Router.Step step) {
        return agent.equals("claude") ? List.of("--model", step.model(), "--effort", step.effort())
            : List.of("-m", step.model(), "-c", "model_reasoning_effort=\"" + step.effort() + "\"");
    }

    /** {@code named}: the turn's flags said it; else it is what the configuration says, null where it says nothing. */
    static String verdict(Router.Step expected, boolean named, String configuredModel, String configuredEffort, Seen seen) {
        String model = named ? expected.model() : configuredModel, effort = named ? expected.effort() : configuredEffort;
        if (model == null || seen == null || seen.model() == null) return UNVERIFIED;
        if (!same(model, seen.model()) || effort != null && seen.effort() != null && !effort.equals(seen.effort())) return MISMATCH;
        return effort == null || seen.effort() != null ? MATCH : UNVERIFIED;
    }

    /** "opus" runs as claude-opus-5-5; a full id must be that one. */
    static boolean same(String asked, String ran) {
        String a = asked.replaceAll("\\[.*]$", ""), r = ran.replaceAll("\\[.*]$", "");
        return a.equals(r) || Router.claude().models().containsKey(a) && r.matches("claude-" + a + "(?:-.*)?") || r.startsWith(a + "-20");
    }

    /** What the turn's records say together: the first that differs from what was expected, else the last. */
    record Checked(Seen seen, String verdict) {}

    static Checked check(Router.Step expected, boolean named, String configuredModel, String configuredEffort, List<Seen> ran) {
        Checked out = new Checked(null, UNVERIFIED);
        for (Seen s : ran) {
            String v = verdict(expected, named, configuredModel, configuredEffort, s);
            if (v.equals(MISMATCH)) return new Checked(s, v);
            out = new Checked(s, out.seen() == null || out.verdict().equals(v) ? v : UNVERIFIED);
        }
        return out;
    }

    /** How long the session's file is before a turn: what it holds by then is of earlier turns. 0 for a new session. */
    static long size(String agent, String session) {
        try {
            Path f = file(agent, session);
            return f == null ? 0 : Files.size(f);
        } catch (Exception e) {
            return Long.MAX_VALUE;     // where the turn begins is not known: nothing in it will count
        }
    }

    /**
     * The models and efforts the turn on message #{@code seq} wrote in its session file, past {@code from}, in order and
     * without repeats; empty when it wrote none (it broke before, or its record is late). The turn is known by its own
     * prompt: what an earlier one wrote late is not taken for it.
     */
    static List<Seen> ran(String agent, String session, long from, int seq) {
        try {
            Path f = file(agent, session);
            return f == null || Files.size(f) < from ? List.of() : read(agent, f, from, "New message #" + seq + " from ");
        } catch (Exception e) {
            return List.of();
        }
    }

    /** What a session last ran on, whatever the turn: from its last prompt on (Claude), its last turn (Codex). */
    static Seen seen(String agent, String session, Telemetry.Tokens tokens) {
        try {
            if (agent.equals("codex")) return tokens == null ? null : new Seen(tokens.model(), tokens.effort());
            Path f = file(agent, session);
            List<Seen> all = f == null ? List.of() : read(agent, f, 0, null);
            return all.isEmpty() ? null : all.get(all.size() - 1);
        } catch (Exception e) {
            return null;
        }
    }

    private static Path file(String agent, String session) throws Exception {
        if (session == null || !session.matches("[\\w-]+")) return null;
        if (agent.equals("codex")) return Agents.rollout(session);
        Path projects = Agents.home().resolve(".claude/projects"), file = null;
        if (!Files.isDirectory(projects)) return null;
        try (var dirs = Files.newDirectoryStream(projects)) {
            for (Path d : dirs) if (Files.isRegularFile(d.resolve(session + ".jsonl"))) file = d.resolve(session + ".jsonl");
        }
        return file;
    }

    /** Claude writes its model on every answer after the prompt; Codex once per turn, between the turn's start and its prompt or after it. */
    private static List<Seen> read(String agent, Path file, long from, String prompt) throws Exception {
        boolean claude = agent.equals("claude"), mine = false;
        List<Seen> out = new ArrayList<>();
        try (RandomAccessFile f = new RandomAccessFile(file.toFile(), "r");
             BufferedReader lines = new BufferedReader(new InputStreamReader(Channels.newInputStream(f.getChannel().position(from)), StandardCharsets.UTF_8))) {
            for (String l; (l = lines.readLine()) != null; ) {
                if (!l.contains(claude ? "\"assistant\"" : "\"turn_context\"") && !l.contains("\"user\"") && !l.contains("\"task_started\"")) continue;
                JsonNode n;
                try {
                    n = JSON.readTree(l);
                } catch (Exception e) {
                    continue;     // cut short: it proves nothing
                }
                String type = n.path("type").asText();
                JsonNode p = n.path(claude ? "message" : "payload");
                if (claude ? type.equals("user") && !p.path("content").path(0).path("type").asText().equals("tool_result") : p.path("role").asText().equals("user")) {
                    boolean this_ = prompt == null || l.contains(prompt);
                    if (claude && (this_ || !mine)) out.clear();
                    mine |= this_;
                } else if (!claude && p.path("type").asText().equals("task_started")) {
                    if (!mine) out.clear();
                } else if (type.equals(claude ? "assistant" : "turn_context") && !n.path("isSidechain").asBoolean(false)) {
                    String model = p.path("model").asText(null);
                    if (model == null || model.startsWith("<")) continue;
                    Seen s = new Seen(model, (claude ? n : p).path("effort").asText(null));
                    if (out.isEmpty() || !out.get(out.size() - 1).equals(s)) out.add(s);
                }
            }
        }
        return mine ? out : List.of();
    }

    private Execution() {}
}
