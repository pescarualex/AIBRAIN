package com.aibrain.chat;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

/**
 * Chat tables in the AIBRAIN database. The migration is additive (new tables and an
 * index only, all IF NOT EXISTS) and can run any number of times. Core tables are not
 * altered, so memory.jar, the plugin and the desktop app keep working unchanged.
 *
 * <p>All methods are synchronized: the agents of an {@code @both} turn finish on
 * different threads and share this one connection.
 */
final class ChatStore implements AutoCloseable {

    static final int SCHEMA_VERSION = 1;

    /** Author of thread markers such as "new session"; shown in the thread, never sent as history. */
    static final String SYSTEM = "system";
    static final List<String> AGENTS = List.of("claude", "codex");

    static final String[] SCHEMA = {
        """
        CREATE TABLE IF NOT EXISTS chat_threads(
          id INTEGER PRIMARY KEY, project TEXT NOT NULL UNIQUE, root TEXT NOT NULL,
          created_at TEXT NOT NULL, updated_at TEXT NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS chat_messages(
          id INTEGER PRIMARY KEY AUTOINCREMENT, thread_id INTEGER NOT NULL, seq INTEGER NOT NULL,
          author TEXT NOT NULL, recipients TEXT NOT NULL, reply_to INTEGER,
          status TEXT NOT NULL DEFAULT 'ok', text TEXT NOT NULL, agent_session TEXT,
          created_at TEXT NOT NULL, UNIQUE(thread_id, seq))""",
        """
        CREATE TABLE IF NOT EXISTS chat_agent_state(
          thread_id INTEGER NOT NULL, agent TEXT NOT NULL, session_id TEXT,
          delivered_seq INTEGER NOT NULL DEFAULT 0, updated_at TEXT NOT NULL,
          PRIMARY KEY(thread_id, agent))""",
    };

    /** One thread line. status is "ok" or "error" (a failed agent turn, shown but never sent as history). */
    record Message(int seq, String author, String recipients, Integer replyTo, String status, String text) {
        boolean ok() { return "ok".equals(status); }
    }

    /** What an agent has already received in its native session. */
    record AgentState(String sessionId, int deliveredSeq) {}

    private final Connection c;

    ChatStore(Connection c) throws SQLException {
        this.c = c;
        try (Statement st = c.createStatement()) {
            st.execute("PRAGMA busy_timeout=10000");
        }
        migrate(c);
    }

    static void migrate(Connection c) throws SQLException {
        try (Statement st = c.createStatement()) {
            for (String s : SCHEMA) st.execute(s);
            st.execute("CREATE INDEX IF NOT EXISTS idx_chat_messages_thread ON chat_messages(thread_id, seq)");
            // meta is a core table; record the chat schema version without touching other keys.
            st.execute("INSERT INTO meta(key,value) VALUES('chat_schema_version','" + SCHEMA_VERSION + "') "
                + "ON CONFLICT(key) DO UPDATE SET value=excluded.value");
        }
    }

    static String now() {
        return OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS).toString();
    }

    synchronized long thread(String project, String root) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(
                "INSERT INTO chat_threads(project,root,created_at,updated_at) VALUES(?,?,?,?) "
                + "ON CONFLICT(project) DO UPDATE SET root=excluded.root")) {
            p.setString(1, project);
            p.setString(2, root);
            p.setString(3, now());
            p.setString(4, now());
            p.executeUpdate();
        }
        try (PreparedStatement p = c.prepareStatement("SELECT id FROM chat_threads WHERE project=?")) {
            p.setString(1, project);
            try (ResultSet r = p.executeQuery()) {
                r.next();
                return r.getLong(1);
            }
        }
    }

    /** Append a message and return its sequence number (1-based, per thread). */
    synchronized int append(long thread, String author, String recipients, Integer replyTo,
                            String status, String text, String agentSession) throws SQLException {
        for (int attempt = 0; ; attempt++) {
            try (PreparedStatement p = c.prepareStatement(
                    "INSERT INTO chat_messages(thread_id,seq,author,recipients,reply_to,status,text,agent_session,created_at) "
                    + "SELECT ?,COALESCE(MAX(seq),0)+1,?,?,?,?,?,?,? FROM chat_messages WHERE thread_id=?")) {
                p.setLong(1, thread);
                p.setString(2, author);
                p.setString(3, recipients);
                if (replyTo == null) p.setNull(4, java.sql.Types.INTEGER); else p.setInt(4, replyTo);
                p.setString(5, status);
                p.setString(6, text);
                p.setString(7, agentSession);
                p.setString(8, now());
                p.setLong(9, thread);
                p.executeUpdate();
            } catch (SQLException e) {
                // Another chat window on the same project took the same seq; try the next one.
                if (attempt < 5 && String.valueOf(e.getMessage()).contains("UNIQUE")) continue;
                throw e;
            }
            try (PreparedStatement p = c.prepareStatement(
                    "SELECT seq FROM chat_messages WHERE id=last_insert_rowid()")) {
                try (ResultSet r = p.executeQuery()) {
                    r.next();
                    int seq = r.getInt(1);
                    touch(thread);
                    return seq;
                }
            }
        }
    }

    private void touch(long thread) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("UPDATE chat_threads SET updated_at=? WHERE id=?")) {
            p.setString(1, now());
            p.setLong(2, thread);
            p.executeUpdate();
        }
    }

    /** Messages with fromSeq < seq < toSeq, oldest first. */
    synchronized List<Message> range(long thread, int fromSeq, int toSeq) throws SQLException {
        List<Message> out = new ArrayList<>();
        try (PreparedStatement p = c.prepareStatement(
                "SELECT seq,author,recipients,reply_to,status,text FROM chat_messages "
                + "WHERE thread_id=? AND seq>? AND seq<? ORDER BY seq")) {
            p.setLong(1, thread);
            p.setInt(2, fromSeq);
            p.setInt(3, toSeq);
            try (ResultSet r = p.executeQuery()) {
                while (r.next()) {
                    int rt = r.getInt(4);
                    Integer replyTo = r.wasNull() ? null : rt;
                    out.add(new Message(r.getInt(1), r.getString(2), r.getString(3), replyTo,
                        r.getString(5), r.getString(6)));
                }
            }
        }
        return out;
    }

    /** The last {@code n} messages (all statuses), oldest first. */
    synchronized List<Message> last(long thread, int n) throws SQLException {
        int max = maxSeq(thread);
        return range(thread, Math.max(0, max - n), Integer.MAX_VALUE);
    }

    synchronized int maxSeq(long thread) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("SELECT COALESCE(MAX(seq),0) FROM chat_messages WHERE thread_id=?")) {
            p.setLong(1, thread);
            try (ResultSet r = p.executeQuery()) {
                r.next();
                return r.getInt(1);
            }
        }
    }

    synchronized AgentState state(long thread, String agent) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(
                "SELECT session_id,delivered_seq FROM chat_agent_state WHERE thread_id=? AND agent=?")) {
            p.setLong(1, thread);
            p.setString(2, agent);
            try (ResultSet r = p.executeQuery()) {
                if (!r.next()) return new AgentState(null, 0);
                return new AgentState(r.getString(1), r.getInt(2));
            }
        }
    }

    /** Record a successful turn: the session now holds everything up to {@code deliveredSeq}. */
    synchronized void saveState(long thread, String agent, String sessionId, int deliveredSeq) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(
                "INSERT INTO chat_agent_state(thread_id,agent,session_id,delivered_seq,updated_at) VALUES(?,?,?,?,?) "
                + "ON CONFLICT(thread_id,agent) DO UPDATE SET session_id=excluded.session_id, "
                + "delivered_seq=excluded.delivered_seq, updated_at=excluded.updated_at")) {
            p.setLong(1, thread);
            p.setString(2, agent);
            p.setString(3, sessionId);
            p.setInt(4, deliveredSeq);
            p.setString(5, now());
            p.executeUpdate();
        }
    }

    /**
     * Start new CLI sessions for both agents at their next turn, keeping the thread. A marker
     * is posted; each agent's state becomes "no session, delivered up to the marker", which
     * Prompts reads as a requested reset (last exchanges + memory) rather than a first turn.
     */
    synchronized int newSessions(long thread) throws SQLException {
        int marker = append(thread, SYSTEM, "", null, "ok", "— sesiune nouă —", null);
        for (String agent : AGENTS) saveState(thread, agent, null, marker);
        return marker;
    }

    synchronized List<ChatEngine.ThreadInfo> threads() throws SQLException {
        List<ChatEngine.ThreadInfo> out = new ArrayList<>();
        try (Statement st = c.createStatement(); ResultSet r = st.executeQuery(
                "SELECT t.project,t.root,t.updated_at,(SELECT count(*) FROM chat_messages m WHERE m.thread_id=t.id) "
                + "FROM chat_threads t ORDER BY t.updated_at DESC")) {
            while (r.next()) out.add(new ChatEngine.ThreadInfo(r.getString(1), r.getString(2), r.getString(3), r.getInt(4)));
        }
        return out;
    }

    synchronized void excludeFromImport(String sessionId) throws SQLException {
        com.aibrain.memory.ChatBridge.excludeSession(c, sessionId);
    }

    /**
     * Older ok messages (seq < beforeSeq) that mention any of the terms, best first.
     * Used only when a fresh session gets a limited recent window.
     */
    synchronized List<Message> searchOlder(long thread, int beforeSeq, List<String> terms, int limit) throws SQLException {
        List<Message> hits = new ArrayList<>();
        List<Integer> scores = new ArrayList<>();
        if (terms.isEmpty() || limit <= 0) return hits;
        // Crude stem: drop a short inflection ending, so "soluția" also finds "soluție".
        List<String> stems = terms.stream().map(t -> t.length() > 5 ? t.substring(0, t.length() - 2) : t).toList();
        // Rows are read one at a time and only the best `limit` are kept, so a long thread is never loaded whole.
        try (PreparedStatement p = c.prepareStatement(
                "SELECT seq,author,recipients,reply_to,status,text FROM chat_messages "
                + "WHERE thread_id=? AND seq<? AND status='ok' AND author<>? ORDER BY seq")) {
            p.setLong(1, thread);
            p.setInt(2, beforeSeq);
            p.setString(3, SYSTEM);
            try (ResultSet r = p.executeQuery()) {
                while (r.next()) {
                    String lower = r.getString(6).toLowerCase(java.util.Locale.ROOT);
                    int score = 0;
                    for (String s : stems) if (lower.contains(s)) score++;
                    if (score == 0) continue;
                    int i = 0;
                    while (i < hits.size() && scores.get(i) >= score) i++;   // earlier messages win ties
                    if (i >= limit) continue;
                    int rt = r.getInt(4);
                    Integer replyTo = r.wasNull() ? null : rt;
                    hits.add(i, new Message(r.getInt(1), r.getString(2), r.getString(3), replyTo, r.getString(5), r.getString(6)));
                    scores.add(i, score);
                    if (hits.size() > limit) {
                        hits.remove(limit);
                        scores.remove(limit);
                    }
                }
            }
        }
        return hits;
    }

    @Override
    public synchronized void close() throws SQLException {
        c.close();
    }
}
