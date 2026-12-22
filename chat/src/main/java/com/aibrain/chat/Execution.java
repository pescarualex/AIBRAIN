package com.aibrain.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * What a turn was started on against what it ran on. Codex writes both in its session file (turn_context), Claude Code
 * on every answer line of its transcript. Without that evidence the turn is UNVERIFIED, never taken as right.
 */
final class Execution {

    static final String MATCH = "MATCH", MISMATCH = "MISMATCH", UNVERIFIED = "UNVERIFIED";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int TAIL = 512 * 1024;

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

    static Seen seen(String agent, String session, Telemetry.Tokens tokens) {
        try {
            if (agent.equals("codex")) return tokens == null ? null : new Seen(tokens.model(), tokens.effort());
            return session == null ? null : claude(session);
        } catch (Exception e) {
            return null;
        }
    }

    /** The last answer line of the main conversation in Claude's transcript. */
    private static Seen claude(String session) throws Exception {
        Path projects = Agents.home().resolve(".claude/projects");
        if (!Files.isDirectory(projects) || !session.matches("[\\w-]+")) return null;
        Path file = null;
        try (var dirs = Files.newDirectoryStream(projects)) {
            for (Path d : dirs) if (Files.isRegularFile(d.resolve(session + ".jsonl"))) file = d.resolve(session + ".jsonl");
        }
        if (file == null) return null;
        String text;
        try (RandomAccessFile f = new RandomAccessFile(file.toFile(), "r")) {
            int n = (int) Math.min(f.length(), TAIL);
            byte[] b = new byte[n];
            f.seek(f.length() - n);
            f.readFully(b);
            text = new String(b, StandardCharsets.UTF_8);
        }
        String[] lines = text.split("\n");
        for (int i = lines.length - 1; i >= 0; i--) {
            if (!lines[i].contains("\"assistant\"")) continue;
            try {
                JsonNode n = JSON.readTree(lines[i]);
                String model = n.path("message").path("model").asText(null);
                if (!"assistant".equals(n.path("type").asText()) || n.path("isSidechain").asBoolean(false) || model == null || model.startsWith("<")) continue;
                return new Seen(model, n.path("effort").asText(null));
            } catch (Exception e) {
                // the first line of the tail may be cut
            }
        }
        return null;
    }

    private Execution() {}
}
