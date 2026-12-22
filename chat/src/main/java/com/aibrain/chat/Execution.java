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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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
     * prompt, until the next one begins: what an earlier one wrote late, or a later one wrote, is not taken for it.
     */
    static List<Seen> ran(String agent, String session, long from, int seq) {
        try {
            Path f = file(agent, session);
            return f == null || Files.size(f) < from ? List.of() : read(agent, f, from, seq);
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

    /** The number of the message a line of the session carries: the prompt's own, not one quoted in it. */
    private static final Pattern MESSAGE = Pattern.compile("</aibrain-chat>(?:\\\\n)*New message #(\\d+) from "), BARE = Pattern.compile("New message #(\\d+) from ");

    private static Integer message(String line) {
        Matcher m = MESSAGE.matcher(line);
        if (!m.find() && !(m = BARE.matcher(line)).find()) return null;
        return Integer.valueOf(m.group(1));
    }

    /**
     * Claude writes its model on every answer after the prompt; Codex once per turn, between the turn's start and its prompt
     * or after it. {@code seq}: only the turn on that message, null = the last one. A turn ends at another prompt (Claude) or
     * task (Codex); past a line that cannot be read it is not known whose the records are, so they are nobody's.
     */
    private static List<Seen> read(String agent, Path file, long from, Integer seq) throws Exception {
        boolean claude = agent.equals("claude"), mine = false, open = false, unread = false;
        String turn = null;        // the prompt's id (Claude), the task's (Codex)
        List<Seen> out = new ArrayList<>(), before = new ArrayList<>();      // of the turn; of a Codex task whose prompt has not come yet
        try (RandomAccessFile f = new RandomAccessFile(file.toFile(), "r");
             BufferedReader lines = new BufferedReader(new InputStreamReader(Channels.newInputStream(f.getChannel().position(from)), StandardCharsets.UTF_8))) {
            for (String l; (l = lines.readLine()) != null; ) {
                if (l.isBlank()) continue;
                JsonNode n = null;
                if (l.endsWith("}")) {
                    if (!l.contains(claude ? "\"assistant\"" : "\"turn_context\"") && !l.contains("\"user\"") && !l.contains("\"task_") && !l.contains("\"turn_aborted\"")) continue;
                    try {
                        n = JSON.readTree(l);
                    } catch (Exception e) {
                        // two lines run together, or one broken inside
                    }
                }
                if (n == null) {
                    open = false;
                    unread = true;
                    before.clear();
                    continue;
                }
                String type = n.path("type").asText();
                JsonNode p = n.path(claude ? "message" : "payload");
                String event = claude ? "" : p.path("type").asText(), task = p.path("turn_id").asText(null);
                if (claude ? type.equals("user") && !p.path("content").path(0).path("type").asText().equals("tool_result") : p.path("role").asText().equals("user")) {
                    Integer number = message(l);
                    String id = n.path("promptId").asText(null);
                    if (seq == null ? claude || number != null : seq.equals(number)) {
                        if (claude || !open) out.clear();
                        if (!open) out.addAll(before);
                        mine = open = true;
                        if (claude) turn = id;
                    } else if (number != null || claude && id != null && !id.equals(turn)) open = false;
                    unread = false;
                    if (number != null) before.clear();
                } else if (event.equals("task_started")) {
                    open = unread = false;
                    before.clear();
                    turn = task;
                } else if (event.equals("task_complete") || event.equals("turn_aborted")) {
                    open = false;
                    before.clear();
                } else if (type.equals(claude ? "assistant" : "turn_context") && !n.path("isSidechain").asBoolean(false)) {
                    String model = p.path("model").asText(null);
                    if (model == null || model.startsWith("<") || unread || claude && !open || !claude && task != null && turn != null && !task.equals(turn)) continue;
                    List<Seen> of = open ? out : before;
                    Seen s = new Seen(model, (claude ? n : p).path("effort").asText(null));
                    if (of.isEmpty() || !of.get(of.size() - 1).equals(s)) of.add(s);
                }
            }
        }
        return mine ? out : List.of();
    }

    private Execution() {}
}
