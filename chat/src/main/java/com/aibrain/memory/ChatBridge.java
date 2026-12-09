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

    private ChatBridge() {}
}
