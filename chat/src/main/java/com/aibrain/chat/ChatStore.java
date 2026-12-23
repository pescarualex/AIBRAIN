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

    static final int SCHEMA_VERSION = 14;

    /** Author of thread markers such as "new session"; shown in the thread, never sent as history. */
    static final String SYSTEM = "system";
    static final List<String> AGENTS = List.of("claude", "codex");

    static final String[] SCHEMA = {
        """
        CREATE TABLE IF NOT EXISTS chat_threads(
          id INTEGER PRIMARY KEY, project TEXT NOT NULL, topic TEXT NOT NULL DEFAULT '', root TEXT NOT NULL,
          created_at TEXT NOT NULL, updated_at TEXT NOT NULL, UNIQUE(project, topic))""",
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
        // v2: what each agent's current session has consumed; last_json is the last turn's ChatEngine.Usage.
        """
        CREATE TABLE IF NOT EXISTS chat_agent_usage(
          thread_id INTEGER NOT NULL, agent TEXT NOT NULL, session_id TEXT, last_json TEXT,
          session_turns INTEGER NOT NULL DEFAULT 0, session_input INTEGER NOT NULL DEFAULT 0,
          session_output INTEGER NOT NULL DEFAULT 0, session_cost REAL NOT NULL DEFAULT 0,
          updated_at TEXT NOT NULL, PRIMARY KEY(thread_id, agent))""",
        // v3: the steps of an agent's turn (tools used, commands run), as a JSON array, keyed by the answer's seq.
        """
        CREATE TABLE IF NOT EXISTS chat_steps(
          thread_id INTEGER NOT NULL, seq INTEGER NOT NULL, json TEXT NOT NULL,
          PRIMARY KEY(thread_id, seq))""",
        // v4: what an agent's turn changed in the project: git trees before/after (see TurnGit), keyed by the answer's seq.
        """
        CREATE TABLE IF NOT EXISTS chat_changes(
          thread_id INTEGER NOT NULL, seq INTEGER NOT NULL, before_tree TEXT NOT NULL, after_tree TEXT NOT NULL,
          files INTEGER NOT NULL, added INTEGER NOT NULL, removed INTEGER NOT NULL,
          overlap INTEGER NOT NULL DEFAULT 0, reverted INTEGER NOT NULL DEFAULT 0,
          PRIMARY KEY(thread_id, seq))""",
        // v7: user messages sent in plan mode (the agent only proposes; its answer can be approved).
        """
        CREATE TABLE IF NOT EXISTS chat_plans(thread_id INTEGER NOT NULL, seq INTEGER NOT NULL, PRIMARY KEY(thread_id, seq))""",
        // v7: per-project settings (key "check": the command run after a turn that changed files).
        """
        CREATE TABLE IF NOT EXISTS chat_settings(
          project TEXT NOT NULL, key TEXT NOT NULL, value TEXT NOT NULL, PRIMARY KEY(project, key))""",
        // v8: turns in progress, saved while the agent works: which process runs them (owner and cli are
        // "pid@start-millis"), the CLI session, the steps so far (JSON like chat_steps) and a stop asked by
        // another process. A row whose owner is gone is a turn cut short (see ChatEngine.recover).
        """
        CREATE TABLE IF NOT EXISTS chat_running(
          thread_id INTEGER NOT NULL, agent TEXT NOT NULL, seq INTEGER NOT NULL, owner TEXT NOT NULL, cli TEXT,
          session_id TEXT, steps TEXT NOT NULL DEFAULT '[]', stop INTEGER NOT NULL DEFAULT 0,
          started_at TEXT NOT NULL, updated_at TEXT NOT NULL, PRIMARY KEY(thread_id, agent))""",
        // v9: what the router would have chosen for a message (shadow mode), as a Router.Decision in JSON.
        """
        CREATE TABLE IF NOT EXISTS chat_routes(
          thread_id INTEGER NOT NULL, seq INTEGER NOT NULL, agent TEXT NOT NULL, policy TEXT NOT NULL,
          json TEXT NOT NULL, created_at TEXT NOT NULL, PRIMARY KEY(thread_id, seq, agent))""",
        // v10: telemetry (see Telemetry). A NULL number was not measured: it is never read as zero.
        // A row stays 'running' (no tokens) when the process that ran the turn ended first.
        """
        CREATE TABLE IF NOT EXISTS chat_turn_metrics(
          id INTEGER PRIMARY KEY AUTOINCREMENT, project TEXT NOT NULL, thread_id INTEGER NOT NULL, seq INTEGER NOT NULL,
          reply_seq INTEGER, agent TEXT NOT NULL, task_key TEXT, session_id TEXT, started_at TEXT NOT NULL,
          duration_ms INTEGER, outcome TEXT NOT NULL DEFAULT 'running', model TEXT, effort TEXT,
          input_uncached INTEGER, cache_read INTEGER, cache_write INTEGER, output INTEGER, reasoning INTEGER,
          api_cost_estimate REAL, token_source TEXT, cumulative_json TEXT, quota_json TEXT, concurrent INTEGER,
          retries INTEGER, escalations INTEGER, files_changed INTEGER, gate TEXT, route_us INTEGER)""",
        // v10: the DevTrack task a thread works on (its text is what the router classifies).
        """
        CREATE TABLE IF NOT EXISTS chat_task_context(
          thread_id INTEGER PRIMARY KEY, task_key TEXT NOT NULL, text TEXT, requirement TEXT, objective TEXT,
          risk TEXT, updated_at TEXT NOT NULL)""",
        // v10: the route of each agent's current session (Router.Session as JSON).
        """
        CREATE TABLE IF NOT EXISTS chat_route_sessions(
          thread_id INTEGER NOT NULL, agent TEXT NOT NULL, json TEXT NOT NULL, updated_at TEXT NOT NULL,
          PRIMARY KEY(thread_id, agent))""",
        // v10: what only the user knows: acceptance, rework, their own minutes, escaped defects.
        """
        CREATE TABLE IF NOT EXISTS chat_task_events(
          id INTEGER PRIMARY KEY AUTOINCREMENT, project TEXT NOT NULL, task_key TEXT NOT NULL, type TEXT NOT NULL,
          minutes REAL, severity TEXT, note TEXT, created_at TEXT NOT NULL)""",
        // v11: the token budget the user gave a task.
        """
        CREATE TABLE IF NOT EXISTS chat_task_budget(
          project TEXT NOT NULL, task_key TEXT NOT NULL, tokens INTEGER NOT NULL, PRIMARY KEY(project, task_key))""",
        // v11: what an answer's heading says besides the plan mark (the router's model, a new session).
        """
        CREATE TABLE IF NOT EXISTS chat_notes(
          thread_id INTEGER NOT NULL, seq INTEGER NOT NULL, note TEXT NOT NULL, PRIMARY KEY(thread_id, seq))""",
        // v13: the thread's journal (see Journal). Lines are only added; a settled one gets the message that closed it.
        """
        CREATE TABLE IF NOT EXISTS chat_journal(
          id INTEGER PRIMARY KEY AUTOINCREMENT, thread_id INTEGER NOT NULL, seq INTEGER NOT NULL, kind TEXT NOT NULL,
          text TEXT NOT NULL, closed INTEGER, created_at TEXT NOT NULL)""",
        // v13: up to which message the journal goes.
        """
        CREATE TABLE IF NOT EXISTS chat_journal_state(thread_id INTEGER PRIMARY KEY, seq INTEGER NOT NULL)""",
        // v14: the work the user gave an agent, over all its turns and sessions (see Assignment); one 'active' per thread and agent.
        """
        CREATE TABLE IF NOT EXISTS chat_assignments(
          id INTEGER PRIMARY KEY AUTOINCREMENT, project TEXT NOT NULL, thread_id INTEGER NOT NULL, agent TEXT NOT NULL,
          seq INTEGER NOT NULL, status TEXT NOT NULL, json TEXT NOT NULL, created_at TEXT NOT NULL, updated_at TEXT NOT NULL)""",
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
            threadTopics(c);
            threadWorktrees(c);
            addColumn(c, "chat_turn_metrics", "feedback");   // v12: the user's next message on a turn: good, bad or NULL
            // v14: the work the turn belongs to; the model asked for by the user, chosen by the router, given to the CLI and
            // seen in its session (verified: MATCH, MISMATCH, UNVERIFIED); how the CLI ended; where that left the work.
            for (String column : new String[]{"assignment", "requested", "selected", "launched", "verified", "ending", "work", "models"})
                addColumn(c, "chat_turn_metrics", column);
            st.execute("CREATE INDEX IF NOT EXISTS idx_chat_assignments ON chat_assignments(thread_id, agent, id)");
            addColumn(c, "chat_running", "answer");          // v12: the agent's answer, while the turn is still being stored
            st.execute("CREATE INDEX IF NOT EXISTS idx_chat_messages_thread ON chat_messages(thread_id, seq)");
            // meta is a core table; record the chat schema version without touching other keys.
            st.execute("INSERT INTO meta(key,value) VALUES('chat_schema_version','" + SCHEMA_VERSION + "') "
                + "ON CONFLICT(key) DO UPDATE SET value=excluded.value");
        }
    }

    /**
     * v5: several threads per project, by topic (the main one has topic ''). Before, project was
     * UNIQUE, which SQLite cannot drop in place: the table is rebuilt with the same ids, in one
     * transaction (nothing references it by a foreign key; the messages keep their thread_id).
     */
    private static void threadTopics(Connection c) throws SQLException {
        if (hasTopic(c)) return;
        try (Statement st = c.createStatement()) {
            // IMMEDIATE: another process migrating at the same time waits here, then finds it done.
            st.execute("BEGIN IMMEDIATE");
            try {
                if (!hasTopic(c)) {
                    st.execute("""
                        CREATE TABLE chat_threads_v5(
                          id INTEGER PRIMARY KEY, project TEXT NOT NULL, topic TEXT NOT NULL DEFAULT '', root TEXT NOT NULL,
                          created_at TEXT NOT NULL, updated_at TEXT NOT NULL, UNIQUE(project, topic))""");
                    st.execute("INSERT INTO chat_threads_v5(id,project,topic,root,created_at,updated_at) "
                        + "SELECT id,project,'',root,created_at,updated_at FROM chat_threads");
                    st.execute("DROP TABLE chat_threads");
                    st.execute("ALTER TABLE chat_threads_v5 RENAME TO chat_threads");
                }
                st.execute("COMMIT");
            } catch (SQLException e) {
                st.execute("ROLLBACK");
                throw e;
            }
        }
    }

    private static void addColumn(Connection c, String table, String column) throws SQLException {
        try (Statement st = c.createStatement()) {
            try (ResultSet r = st.executeQuery("PRAGMA table_info(" + table + ")")) {
                while (r.next()) if (column.equals(r.getString("name"))) return;
            }
            st.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " TEXT");
        } catch (SQLException e) {
            // another process added it in between
            if (!String.valueOf(e.getMessage()).contains("duplicate column")) throw e;
        }
    }

    /** v6: a topic thread's own git worktree and branch (ThreadTree); null for the main thread. */
    private static void threadWorktrees(Connection c) throws SQLException {
        boolean has = false;
        try (Statement st = c.createStatement(); ResultSet r = st.executeQuery("PRAGMA table_info(chat_threads)")) {
            while (r.next()) has |= "workdir".equals(r.getString("name"));
        }
        if (has) return;
        try (Statement st = c.createStatement()) {
            st.execute("ALTER TABLE chat_threads ADD COLUMN workdir TEXT");
            st.execute("ALTER TABLE chat_threads ADD COLUMN branch TEXT");
        } catch (SQLException e) {
            // another process added them in between
            if (!String.valueOf(e.getMessage()).contains("duplicate column")) throw e;
        }
    }

    /** {workdir, branch} of a thread (both null when it works in the project itself). */
    synchronized String[] worktree(long thread) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("SELECT workdir, branch FROM chat_threads WHERE id=?")) {
            p.setLong(1, thread);
            try (ResultSet r = p.executeQuery()) {
                return r.next() ? new String[]{r.getString(1), r.getString(2)} : new String[]{null, null};
            }
        }
    }

    synchronized void markPlan(long thread, int seq) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("INSERT OR IGNORE INTO chat_plans(thread_id, seq) VALUES(?,?)")) {
            p.setLong(1, thread);
            p.setInt(2, seq);
            p.executeUpdate();
        }
    }

    /** The thread's messages sent in plan mode. */
    synchronized java.util.Set<Integer> plans(long thread) throws SQLException {
        java.util.Set<Integer> out = new java.util.HashSet<>();
        try (PreparedStatement p = c.prepareStatement("SELECT seq FROM chat_plans WHERE thread_id=?")) {
            p.setLong(1, thread);
            try (ResultSet r = p.executeQuery()) {
                while (r.next()) out.add(r.getInt(1));
            }
        }
        return out;
    }

    synchronized void saveNote(long thread, int seq, String note) throws SQLException {
        run("INSERT OR REPLACE INTO chat_notes(thread_id,seq,note) VALUES(?,?,?)", thread, seq, note);
    }

    synchronized java.util.Map<Integer, String> notes(long thread) throws SQLException {
        java.util.Map<Integer, String> out = new java.util.HashMap<>();
        for (var r : rows("SELECT seq, note FROM chat_notes WHERE thread_id=?", thread))
            out.put(((Number) r.get("seq")).intValue(), (String) r.get("note"));
        return out;
    }

    /** A project's setting, or null. */
    synchronized String setting(String project, String key) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("SELECT value FROM chat_settings WHERE project=? AND key=?")) {
            p.setString(1, project);
            p.setString(2, key);
            try (ResultSet r = p.executeQuery()) {
                return r.next() ? r.getString(1) : null;
            }
        }
    }

    /** Set a project's setting; null removes it. */
    synchronized void saveSetting(String project, String key, String value) throws SQLException {
        String sql = value == null ? "DELETE FROM chat_settings WHERE project=? AND key=?"
            : "INSERT INTO chat_settings(project, key, value) VALUES(?,?,?) ON CONFLICT(project, key) DO UPDATE SET value=excluded.value";
        try (PreparedStatement p = c.prepareStatement(sql)) {
            p.setString(1, project);
            p.setString(2, key);
            if (value != null) p.setString(3, value);
            p.executeUpdate();
        }
    }

    /** A write of the telemetry or router tables; returns the last inserted row id. */
    synchronized long run(String sql, Object... args) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) p.setObject(i + 1, args[i]);
            p.executeUpdate();
        }
        try (Statement st = c.createStatement(); ResultSet r = st.executeQuery("SELECT last_insert_rowid()")) {
            return r.next() ? r.getLong(1) : 0;
        }
    }

    /** The rows of a read of the telemetry or router tables, by column name (NULL stays null). */
    synchronized java.util.List<java.util.Map<String, Object>> rows(String sql, Object... args) throws SQLException {
        java.util.List<java.util.Map<String, Object>> out = new java.util.ArrayList<>();
        try (PreparedStatement p = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) p.setObject(i + 1, args[i]);
            try (ResultSet r = p.executeQuery()) {
                var meta = r.getMetaData();
                while (r.next()) {
                    java.util.Map<String, Object> row = new java.util.HashMap<>();
                    for (int i = 1; i <= meta.getColumnCount(); i++) row.put(meta.getColumnLabel(i), r.getObject(i));
                    out.add(row);
                }
            }
        }
        return out;
    }

    synchronized void saveRoute(long thread, int seq, String provider, String policy, String json) throws SQLException {
        run("INSERT OR REPLACE INTO chat_routes(thread_id,seq,agent,policy,json,created_at) VALUES(?,?,?,?,?,?)",
            thread, seq, provider, policy, json, now());
    }

    /** The shadow decisions of a thread, oldest first, as JSON. */
    synchronized java.util.List<String> routes(long thread) throws SQLException {
        java.util.List<String> out = new java.util.ArrayList<>();
        try (PreparedStatement p = c.prepareStatement("SELECT json FROM chat_routes WHERE thread_id=? ORDER BY seq, agent")) {
            p.setLong(1, thread);
            try (ResultSet r = p.executeQuery()) {
                while (r.next()) out.add(r.getString(1));
            }
        }
        return out;
    }

    synchronized void saveWorktree(long thread, String workdir, String branch) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("UPDATE chat_threads SET workdir=?, branch=? WHERE id=?")) {
            p.setString(1, workdir);
            p.setString(2, branch);
            p.setLong(3, thread);
            p.executeUpdate();
        }
    }

    private static boolean hasTopic(Connection c) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet r = st.executeQuery("PRAGMA table_info(chat_threads)")) {
            while (r.next()) if ("topic".equals(r.getString("name"))) return true;
        }
        return false;
    }

    /** A thread's topic as stored: one line, trimmed, at most 80 characters ('' = the project's main thread). */
    static String topic(String t) {
        if (t == null) return "";
        t = t.strip().replaceAll("\\s+", " ");
        return t.length() > 80 ? t.substring(0, 80).strip() : t;
    }

    static String now() {
        return OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS).toString();
    }

    synchronized long thread(String project, String topic, String root) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(
                "INSERT INTO chat_threads(project,topic,root,created_at,updated_at) VALUES(?,?,?,?,?) "
                + "ON CONFLICT(project,topic) DO UPDATE SET root=excluded.root")) {
            p.setString(1, project);
            p.setString(2, topic);
            p.setString(3, root);
            p.setString(4, now());
            p.setString(5, now());
            p.executeUpdate();
        }
        try (PreparedStatement p = c.prepareStatement("SELECT id FROM chat_threads WHERE project=? AND topic=?")) {
            p.setString(1, project);
            p.setString(2, topic);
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
            int seq;
            try (PreparedStatement p = c.prepareStatement(
                    "SELECT seq FROM chat_messages WHERE id=last_insert_rowid()"); ResultSet r = p.executeQuery()) {
                r.next();
                seq = r.getInt(1);
            }
            // Only now: a write while that read is open fails at once, without waiting, when another connection is writing.
            touch(thread);
            return seq;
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
    /** The next turn of {@code agent} starts a new CLI session, with the thread's recent history. */
    synchronized void dropSession(long thread, String agent) throws SQLException {
        run("UPDATE chat_agent_state SET session_id=NULL, delivered_seq=0, updated_at=? WHERE thread_id=? AND agent=? "
            + "AND session_id IS NOT NULL", now(), thread, agent);
    }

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
                "SELECT t.id,t.project,t.topic,t.root,t.updated_at,(SELECT count(*) FROM chat_messages m WHERE m.thread_id=t.id) "
                + "FROM chat_threads t ORDER BY datetime(t.updated_at) DESC, t.id DESC")) {
            while (r.next())
                out.add(new ChatEngine.ThreadInfo(r.getLong(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5),
                    r.getInt(6)));
        }
        return out;
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    /**
     * Record a turn's usage. Session totals restart when the agent's session changes
     * (a new session, /new, or a session the CLI no longer knew).
     */
    synchronized void saveChanges(long thread, int seq, ChatEngine.Changes ch) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(
                "INSERT OR REPLACE INTO chat_changes(thread_id,seq,before_tree,after_tree,files,added,removed,overlap,reverted) "
                + "VALUES(?,?,?,?,?,?,?,?,?)")) {
            p.setLong(1, thread);
            p.setInt(2, seq);
            p.setString(3, ch.before());
            p.setString(4, ch.after());
            p.setInt(5, ch.files());
            p.setInt(6, ch.added());
            p.setInt(7, ch.removed());
            p.setInt(8, ch.overlap() ? 1 : 0);
            p.setInt(9, ch.reverted() ? 1 : 0);
            p.executeUpdate();
        }
    }

    /** Changes of the answers with {@code from < seq <= to}, by seq. */
    synchronized java.util.Map<Integer, ChatEngine.Changes> changes(long thread, int from, int to) throws SQLException {
        java.util.Map<Integer, ChatEngine.Changes> out = new java.util.HashMap<>();
        try (PreparedStatement p = c.prepareStatement(
                "SELECT seq,before_tree,after_tree,files,added,removed,overlap,reverted FROM chat_changes "
                + "WHERE thread_id=? AND seq>? AND seq<=?")) {
            p.setLong(1, thread);
            p.setInt(2, from);
            p.setInt(3, to);
            try (ResultSet r = p.executeQuery()) {
                while (r.next())
                    out.put(r.getInt(1), new ChatEngine.Changes(r.getString(2), r.getString(3), r.getInt(4), r.getInt(5),
                        r.getInt(6), r.getInt(7) != 0, r.getInt(8) != 0, null, List.of()));
            }
        }
        return out;
    }

    interface Work<T> {
        T run() throws Exception;
    }

    /**
     * Run {@code w} as one write transaction: other connections (another screen reading the thread)
     * see all of it or none. Holds this store's lock, so this connection's other users wait too.
     */
    synchronized <T> T atomically(Work<T> w) throws Exception {
        try (Statement st = c.createStatement()) {
            st.execute("BEGIN IMMEDIATE");
        }
        try {
            T out = w.run();
            try (Statement st = c.createStatement()) {
                st.execute("COMMIT");
            }
            return out;
        } catch (Exception e) {
            try (Statement st = c.createStatement()) {
                st.execute("ROLLBACK");
            } catch (SQLException ignore) {
                // already rolled back
            }
            throw e;
        }
    }

    synchronized void markReverted(long thread, int seq) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("UPDATE chat_changes SET reverted=1 WHERE thread_id=? AND seq=?")) {
            p.setLong(1, thread);
            p.setInt(2, seq);
            p.executeUpdate();
        }
    }

    /** The steps of the turn answered by #seq. */
    synchronized void saveSteps(long thread, int seq, List<ChatEngine.Step> steps) throws SQLException {
        if (steps.isEmpty()) return;
        com.fasterxml.jackson.databind.node.ArrayNode a = JSON.createArrayNode();
        for (ChatEngine.Step st : steps) a.addObject().put("k", st.kind()).put("t", st.text());
        try (PreparedStatement p = c.prepareStatement(
                "INSERT OR REPLACE INTO chat_steps(thread_id,seq,json) VALUES(?,?,?)")) {
            p.setLong(1, thread);
            p.setInt(2, seq);
            p.setString(3, a.toString());
            p.executeUpdate();
        }
    }

    /** Steps of the answers with {@code from < seq <= to}, by seq. */
    synchronized java.util.Map<Integer, List<ChatEngine.Step>> steps(long thread, int from, int to) throws SQLException {
        java.util.Map<Integer, List<ChatEngine.Step>> out = new java.util.HashMap<>();
        try (PreparedStatement p = c.prepareStatement(
                "SELECT seq,json FROM chat_steps WHERE thread_id=? AND seq>? AND seq<=?")) {
            p.setLong(1, thread);
            p.setInt(2, from);
            p.setInt(3, to);
            try (ResultSet r = p.executeQuery()) {
                while (r.next()) {
                    List<ChatEngine.Step> list = new ArrayList<>();
                    try {
                        for (com.fasterxml.jackson.databind.JsonNode n : JSON.readTree(r.getString(2)))
                            list.add(new ChatEngine.Step(n.path("k").asText("tool"), n.path("t").asText("")));
                    } catch (Exception e) {
                        continue;   // unreadable: show the answer without its steps
                    }
                    out.put(r.getInt(1), list);
                }
            }
        }
        return out;
    }

    synchronized void saveUsage(long thread, String agent, String sessionId, ChatEngine.Usage u) throws SQLException {
        ChatEngine.AgentUsage prev = usage(thread, agent);
        boolean same = prev != null && sessionId != null && sessionId.equals(prev.sessionId());
        int turns = (same ? prev.sessionTurns() : 0) + 1;
        long in = u.cumulative() ? u.inputTokens() : (same ? prev.sessionInput() : 0) + u.inputTokens();
        long out = u.cumulative() ? u.outputTokens() : (same ? prev.sessionOutput() : 0) + u.outputTokens();
        // Claude's cost is usually the session's total so far (it covers the turns before), so only its
        // growth is added; a smaller figure means the totals started again and it is this turn's own.
        double cost = same ? prev.sessionCost() : 0;
        if (u.costUsd() != null) {
            Double before = same && prev.last() != null ? prev.last().costUsd() : null;
            cost += before != null && u.costUsd() >= before ? u.costUsd() - before : u.costUsd();
        }
        String json;
        try {
            json = JSON.writeValueAsString(u);
        } catch (Exception e) {
            throw new SQLException("usage: " + e.getMessage(), e);
        }
        try (PreparedStatement p = c.prepareStatement(
                "INSERT INTO chat_agent_usage(thread_id,agent,session_id,last_json,session_turns,session_input,"
                + "session_output,session_cost,updated_at) VALUES(?,?,?,?,?,?,?,?,?) ON CONFLICT(thread_id,agent) DO UPDATE SET "
                + "session_id=excluded.session_id,last_json=excluded.last_json,session_turns=excluded.session_turns,"
                + "session_input=excluded.session_input,session_output=excluded.session_output,"
                + "session_cost=excluded.session_cost,updated_at=excluded.updated_at")) {
            p.setLong(1, thread);
            p.setString(2, agent);
            p.setString(3, sessionId);
            p.setString(4, json);
            p.setInt(5, turns);
            p.setLong(6, in);
            p.setLong(7, out);
            p.setDouble(8, cost);
            p.setString(9, now());
            p.executeUpdate();
        }
    }

    /** The agent's recorded usage in this thread, or null before its first measured turn. */
    synchronized ChatEngine.AgentUsage usage(long thread, String agent) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(
                "SELECT session_id,last_json,session_turns,session_input,session_output,session_cost,updated_at "
                + "FROM chat_agent_usage WHERE thread_id=? AND agent=?")) {
            p.setLong(1, thread);
            p.setString(2, agent);
            try (ResultSet r = p.executeQuery()) {
                if (!r.next()) return null;
                ChatEngine.Usage last = null;
                try {
                    if (r.getString(2) != null) last = JSON.readValue(r.getString(2), ChatEngine.Usage.class);
                } catch (Exception ignore) {
                    // unreadable (older format): totals still shown
                }
                return new ChatEngine.AgentUsage(agent, r.getString(1), last, r.getInt(3), r.getLong(4), r.getLong(5),
                    r.getDouble(6), r.getString(7));
            }
        }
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

    /** Highest message id (any thread): answers after it are new. */
    synchronized long lastMessageId() throws SQLException {
        try (Statement st = c.createStatement(); ResultSet r = st.executeQuery("SELECT COALESCE(MAX(id),0) FROM chat_messages")) {
            return r.next() ? r.getLong(1) : 0;
        }
    }

    /** Agent answers with id > {@code after}, any thread, oldest first, at most {@code limit}. */
    synchronized List<ChatEngine.Answer> answersSince(long after, int limit) throws SQLException {
        List<ChatEngine.Answer> out = new ArrayList<>();
        try (PreparedStatement p = c.prepareStatement(
                "SELECT m.id, m.thread_id, t.root, t.topic, m.seq, m.author, m.status, m.text FROM chat_messages m "
                + "JOIN chat_threads t ON t.id=m.thread_id WHERE m.id>? AND m.author IN ('claude','codex') ORDER BY m.id LIMIT ?")) {
            p.setLong(1, after);
            p.setInt(2, limit);
            try (ResultSet r = p.executeQuery()) {
                while (r.next())
                    out.add(new ChatEngine.Answer(r.getLong(1), r.getLong(2), r.getString(3), r.getString(4), r.getInt(5),
                        r.getString(6), "ok".equals(r.getString(7)), r.getString(8)));
            }
        }
        return out;
    }

    // ---------------------------------------------------------------- turns in progress (v8)

    /** A turn in progress as saved: see the chat_running table. */
    record Running(long thread, String agent, int seq, String owner, String cli, String sessionId,
                   List<ChatEngine.Step> steps, boolean stop, String startedAt, String updatedAt) {}

    static String stepsJson(List<ChatEngine.Step> steps) {
        com.fasterxml.jackson.databind.node.ArrayNode a = JSON.createArrayNode();
        for (ChatEngine.Step st : steps) a.addObject().put("k", st.kind()).put("t", st.text());
        return a.toString();
    }

    static List<ChatEngine.Step> parseSteps(String json) {
        List<ChatEngine.Step> list = new ArrayList<>();
        try {
            for (com.fasterxml.jackson.databind.JsonNode n : JSON.readTree(json))
                list.add(new ChatEngine.Step(n.path("k").asText("tool"), n.path("t").asText("")));
        } catch (Exception e) {
            // unreadable: no steps
        }
        return list;
    }

    /** The agent starts a turn on #seq in process {@code owner}. */
    synchronized void startRunning(long thread, String agent, int seq, String owner) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(
                "INSERT OR REPLACE INTO chat_running(thread_id,agent,seq,owner,started_at,updated_at) VALUES(?,?,?,?,?,?)")) {
            p.setLong(1, thread);
            p.setString(2, agent);
            p.setInt(3, seq);
            p.setString(4, owner);
            p.setString(5, now());
            p.setString(6, now());
            p.executeUpdate();
        }
    }

    /** Save the turn's progress; returns whether another process asked it to stop. */
    synchronized boolean saveRunning(long thread, String agent, String owner, String cli, String sessionId,
                                     List<ChatEngine.Step> steps) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(
                "UPDATE chat_running SET cli=COALESCE(?,cli), session_id=COALESCE(?,session_id), steps=?, updated_at=? "
                + "WHERE thread_id=? AND agent=? AND owner=?")) {
            p.setString(1, cli);
            p.setString(2, sessionId);
            p.setString(3, stepsJson(steps));
            p.setString(4, now());
            p.setLong(5, thread);
            p.setString(6, agent);
            p.setString(7, owner);
            p.executeUpdate();
        }
        try (PreparedStatement p = c.prepareStatement(
                "SELECT stop FROM chat_running WHERE thread_id=? AND agent=? AND owner=?")) {
            p.setLong(1, thread);
            p.setString(2, agent);
            p.setString(3, owner);
            try (ResultSet r = p.executeQuery()) {
                return r.next() && r.getInt(1) != 0;
            }
        }
    }

    /** The agent answered: kept here until the answer is in the thread, so nothing in between can lose it. */
    synchronized void saveAnswer(long thread, String agent, String owner, String session, String answer) throws SQLException {
        run("UPDATE chat_running SET session_id=COALESCE(?,session_id), answer=?, updated_at=? WHERE thread_id=? AND agent=? AND owner=?",
            session, answer, now(), thread, agent, owner);
    }

    /** The answer kept with {@link #saveAnswer}, or null. */
    synchronized String savedAnswer(long thread, String agent, String owner) throws SQLException {
        var r = rows("SELECT answer FROM chat_running WHERE thread_id=? AND agent=? AND owner=?", thread, agent, owner);
        return r.isEmpty() ? null : (String) r.get(0).get("answer");
    }

    /** The turn ended (its answer is stored): forget it. Returns whether the row was there. */
    synchronized boolean endRunning(long thread, String agent, String owner) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("DELETE FROM chat_running WHERE thread_id=? AND agent=? AND owner=?")) {
            p.setLong(1, thread);
            p.setString(2, agent);
            p.setString(3, owner);
            return p.executeUpdate() > 0;
        }
    }

    /** Turns in progress of a thread ({@code thread < 0}: of every thread). */
    synchronized List<Running> running(long thread) throws SQLException {
        List<Running> out = new ArrayList<>();
        String sql = "SELECT thread_id,agent,seq,owner,cli,session_id,steps,stop,started_at,updated_at FROM chat_running"
            + (thread < 0 ? "" : " WHERE thread_id=?");
        try (PreparedStatement p = c.prepareStatement(sql)) {
            if (thread >= 0) p.setLong(1, thread);
            try (ResultSet r = p.executeQuery()) {
                while (r.next())
                    out.add(new Running(r.getLong(1), r.getString(2), r.getInt(3), r.getString(4), r.getString(5),
                        r.getString(6), parseSteps(r.getString(7)), r.getInt(8) != 0, r.getString(9), r.getString(10)));
            }
        }
        return out;
    }

    /** Ask the process running the thread's turns ({@code agent} null: all of them) to stop them. */
    synchronized void requestStop(long thread, String agent) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(
                "UPDATE chat_running SET stop=1 WHERE thread_id=?" + (agent == null ? "" : " AND agent=?"))) {
            p.setLong(1, thread);
            if (agent != null) p.setString(2, agent);
            p.executeUpdate();
        }
    }

    @Override
    public synchronized void close() throws SQLException {
        c.close();
    }
}
