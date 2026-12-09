package com.aibrain.memory;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;

/**
 * Public entry points into the core for the chat module. The core classes are
 * package-private; this bridge is compiled together with them into the chat jar
 * only, so memory.jar and its commands stay exactly as they are.
 */
public final class ChatBridge {

    /** Open the AIBRAIN database (AIBRAIN_DB or ~/.aibrain/memory.db) with the core schema applied. */
    public static Connection open() throws Exception {
        return Db.open();
    }

    public static Path dbPath() {
        return Db.dbPath();
    }

    /** Same project key the core uses for Claude Code and Codex sessions. */
    public static String projectKey(String cwd) {
        return Recall.projectKey(cwd);
    }

    /**
     * Stop {@code ingest} from importing a session, with the existing exclusion
     * mechanism ({@code exclude session <id>}). Existing data is left alone.
     */
    public static void excludeSession(Connection c, String sessionId) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(
                "INSERT OR IGNORE INTO import_exclusions(kind,value) VALUES('session',?)")) {
            p.setString(1, sessionId);
            p.executeUpdate();
        }
    }

    /**
     * The core {@code relevant-context} packet, lexical only (fast, no Ollama), computed in
     * this process. A child JVM is not an option: in the packaged desktop app the current
     * command is the app's own launcher and the bundled runtime has no {@code java}.
     */
    public static String relevantContext(String project, java.util.List<String> words, int maxChars, int limit)
            throws Exception {
        java.util.List<String> args = new java.util.ArrayList<>(java.util.List.of("relevant-context"));
        args.addAll(words);
        args.addAll(java.util.List.of("--project", project, "--lexical-only",
            "--max-chars", String.valueOf(maxChars), "--limit", String.valueOf(limit)));
        return RelevantContext.json(args.toArray(String[]::new));
    }

    private ChatBridge() {}
}
