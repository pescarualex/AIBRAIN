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

    // ---- indexing, for the chat's automatic indexer ----

    /** A session whose topics are missing or older than its messages: they are redone from {@code dirtyFrom}. */
    public record Pending(String session, int dirtyFrom, long revision, int messages) {}

    public record Message(int seq, String role, String text) {}

    /** A topic of a session; {@code start}: the seq of its first message (null in old rows). */
    public record Topic(String topic, String summary, Integer start) {}

    public record Stats(long sessions, long messages, long topics, long pending) {}

    /** Import new and changed sessions of Claude Code, Codex and the chat: {sessions, messages}. */
    public static int[] ingest() throws Exception {
        return Ingest.all();
    }

    /** Sessions to split into topics, the most recent first. */
    public static java.util.List<Pending> pending(int limit) throws Exception {
        java.util.List<Pending> out = new java.util.ArrayList<>();
        try (Connection c = Db.open(); PreparedStatement p = c.prepareStatement(
                "SELECT s.id, COALESCE(q.dirty_from,0), COALESCE(q.revision,0), s.msg_count FROM sessions s "
                + "LEFT JOIN index_queue q ON q.session_id=s.id WHERE q.session_id IS NOT NULL OR NOT EXISTS "
                + "(SELECT 1 FROM segments g WHERE g.session_id=s.id) ORDER BY s.ended_at DESC LIMIT ?")) {
            p.setInt(1, limit);
            try (java.sql.ResultSet r = p.executeQuery()) {
                while (r.next()) out.add(new Pending(r.getString(1), r.getInt(2), r.getLong(3), r.getInt(4)));
            }
        }
        return out;
    }

    public static java.util.List<Message> messages(String session) throws Exception {
        java.util.List<Message> out = new java.util.ArrayList<>();
        try (Connection c = Db.open(); PreparedStatement p = c.prepareStatement(
                "SELECT seq,role,text FROM messages WHERE session_id=? ORDER BY seq")) {
            p.setString(1, session);
            try (java.sql.ResultSet r = p.executeQuery()) {
                while (r.next()) out.add(new Message(r.getInt(1), r.getString(2), r.getString(3)));
            }
        }
        return out;
    }

    public static java.util.List<Topic> topics(String session) throws Exception {
        java.util.List<Topic> out = new java.util.ArrayList<>();
        try (Connection c = Db.open(); PreparedStatement p = c.prepareStatement(
                "SELECT topic,summary,start_seq FROM segments WHERE session_id=? ORDER BY idx")) {
            p.setString(1, session);
            try (java.sql.ResultSet r = p.executeQuery()) {
                while (r.next()) out.add(new Topic(r.getString(1), r.getString(2), (Integer) r.getObject(3)));
            }
        }
        return out;
    }

    /** Replace a session's topics; false when the session changed since {@link #pending} (it comes again). */
    public static boolean setTopics(String session, long revision, java.util.List<Topic> topics) throws Exception {
        var m = new com.fasterxml.jackson.databind.ObjectMapper();
        var list = m.createArrayNode();
        for (Topic t : topics) {
            var o = list.addObject();
            o.put("topic", t.topic());
            o.put("summary", t.summary());
            if (t.start() != null) o.put("start_seq", t.start());
        }
        try (Connection c = Db.open()) {
            Search.write(c, session, revision, list);
            return true;
        } catch (SQLException e) {
            if (String.valueOf(e.getMessage()).contains("stale revision")) return false;
            throw e;
        }
    }

    /** Vectors for the topics that have none or an old one (local Ollama); how many were made. */
    public static int semanticSync() throws Exception {
        String env = System.getenv("AIBRAIN_EMBED_MODEL");
        String model = env == null || env.isBlank() ? "bge-m3" : env;
        int total = 0, n;
        do {
            n = Semantic.indexBatch(model, 200);
            total += n;
        } while (n == 200);
        return total;
    }

    public static Stats stats() throws Exception {
        try (Connection c = Db.open(); java.sql.Statement st = c.createStatement();
             java.sql.ResultSet r = st.executeQuery("SELECT (SELECT count(*) FROM sessions), (SELECT count(*) FROM messages), "
                 + "(SELECT count(*) FROM segments), (SELECT count(*) FROM sessions s WHERE EXISTS "
                 + "(SELECT 1 FROM index_queue q WHERE q.session_id=s.id) OR NOT EXISTS (SELECT 1 FROM segments g WHERE g.session_id=s.id))")) {
            r.next();
            return new Stats(r.getLong(1), r.getLong(2), r.getLong(3), r.getLong(4));
        }
    }

    /** A value of the core's meta table (null when missing). */
    public static String meta(String key) throws Exception {
        try (Connection c = Db.open(); PreparedStatement p = c.prepareStatement("SELECT value FROM meta WHERE key=?")) {
            p.setString(1, key);
            try (java.sql.ResultSet r = p.executeQuery()) {
                return r.next() ? r.getString(1) : null;
            }
        }
    }

    public static void meta(String key, String value) throws Exception {
        try (Connection c = Db.open(); PreparedStatement p = c.prepareStatement(
                "INSERT INTO meta(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value")) {
            p.setString(1, key);
            p.setString(2, value);
            p.executeUpdate();
        }
    }

    private ChatBridge() {}
}
