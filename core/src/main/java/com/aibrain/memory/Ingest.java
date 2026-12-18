package com.aibrain.memory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * Incremental indexing of Claude Code transcripts
 * ({@code ~/.claude/projects/**}{@code /*.jsonl}).
 */
final class Ingest {

    private static final ObjectMapper M = new ObjectMapper();
    private static final Path PROJECTS =
        Path.of(System.getProperty("user.home"), ".claude", "projects");
    private static final Path CODEX_SESSIONS =
        Path.of(System.getProperty("user.home"), ".codex", "sessions");

    record Msg(String role, String ts, String text) {}

    static void run(String[] args) throws Exception {
        try (Connection c = Db.open()) {
            c.setAutoCommit(false);
            int[] r = ingestClaudeCode(c);
            int[] codex = ingestCodex(c, CODEX_SESSIONS);
            int[] chat = ingestChat(c);
            c.commit();
            System.out.printf("claudecode: +%d sessions, +%d messages%n", r[0], r[1]);
            System.out.printf("codex: +%d sessions, +%d messages%n", codex[0], codex[1]);
            System.out.printf("aibrain-chat: +%d sessions, +%d messages%n", chat[0], chat[1]);
            Search.statsOn(c);
        }
    }

    /** All three sources; each session is committed on its own, so the chat never waits long for the file. */
    static int[] all() throws Exception {
        try (Connection c = Db.open()) {
            c.setAutoCommit(false);
            int[] a = ingestClaudeCode(c), b = ingestCodex(c, CODEX_SESSIONS), d = ingestChat(c);
            c.commit();
            return new int[]{a[0] + b[0] + d[0], a[1] + b[1] + d[1]};
        }
    }

    static void runCodex() throws Exception {
        try (Connection c = Db.open()) {
            c.setAutoCommit(false);
            int[] r = ingestCodex(c, CODEX_SESSIONS);
            c.commit();
            System.out.printf("codex: +%d sessions, +%d messages%n", r[0], r[1]);
            Search.statsOn(c);
        }
    }

    /** Import only user messages and final assistant answers, never instructions or tool output. */
    static int[] ingestCodex(Connection c, Path root) throws Exception {
        if (!Files.isDirectory(root)) return new int[]{0, 0};
        List<Path> files;
        try (Stream<Path> paths = Files.walk(root)) {
            files = paths.filter(p -> Files.isRegularFile(p) && p.toString().endsWith(".jsonl"))
                .sorted().toList();
        }
        int sessions = 0, messages = 0;
        for (Path file : files) {
            long mtime = Files.getLastModifiedTime(file).toMillis();
            String signature = mtime + ":" + Files.size(file);
            String id = null, cwd = null, title = null, started = null, ended = null;
            boolean incomplete = false, child = false;
            List<Msg> msgs = new ArrayList<>();
            try (BufferedReader reader = Files.newBufferedReader(file)) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.isBlank()) continue;
                    JsonNode record;
                    try { record = M.readTree(line); } catch (Exception e) { incomplete = true; break; }
                    JsonNode p = record.path("payload");
                    String type = record.path("type").asText();
                    if (type.equals("session_meta")) {
                        if (id != null) continue;
                        id = p.path("id").asText(p.path("session_id").asText(""));
                        cwd = p.path("cwd").asText("");
                        child = !p.path("parent_thread_id").isMissingNode() && !p.path("parent_thread_id").isNull();
                        if (child) break;
                    } else if (type.equals("response_item") && p.path("type").asText().equals("message")) {
                        String role = p.path("role").asText();
                        if (!role.equals("user") && !role.equals("assistant")) continue;
                        String phase = p.path("phase").asText("");
                        if (role.equals("assistant") && !phase.isEmpty() && !phase.equals("final_answer")) continue;
                        StringBuilder text = new StringBuilder();
                        for (JsonNode block : p.path("content")) {
                            String bt = block.path("type").asText();
                            if (!bt.equals("input_text") && !bt.equals("output_text") && !bt.equals("text")) continue;
                            if (text.length() > 0) text.append('\n');
                            text.append(block.path("text").asText(""));
                        }
                        String txt = Content.clip(text.toString());
                        if (txt.isBlank() || (role.equals("user") && (Content.isNoise(txt)
                                || txt.startsWith("<environment_context>")))) continue;
                        String ts = record.path("timestamp").asText(null);
                        if (started == null) started = ts;
                        if (ts != null) ended = ts;
                        if (role.equals("user") && title == null)
                            title = txt.substring(0, Math.min(160, txt.length())).replace('\n', ' ');
                        msgs.add(new Msg(role, ts, txt));
                    }
                }
            }
            // A live writer may leave a partial JSON line. Retry later without replacing existing data.
            if (incomplete || child || id == null || id.isBlank() || title == null) continue;
            String sid = "codex:" + id;
            if (excluded(c, sid, "codex", Recall.projectKey(cwd))) continue;
            if (alreadyCurrent(c, sid, signature, mtime)) continue;
            // Do not mark a moving snapshot as current.
            if (mtime != Files.getLastModifiedTime(file).toMillis() || Files.size(file) != Long.parseLong(signature.substring(signature.indexOf(':') + 1))) continue;
            replaceSession(c, sid, "codex", Recall.projectKey(cwd), title, started, ended,
                file.toString(), signature, msgs);
            if (!c.getAutoCommit()) c.commit();
            sessions++;
            messages += msgs.size();
        }
        return new int[]{sessions, messages};
    }

    static final String CHAT_SOURCE = "aibrain_chat";

    /**
     * The project chat threads (tables chat_*, written by aibrain-chat / the desktop Chat tab).
     * The CLIs' own transcripts of those turns stay excluded: each one repeats the thread history
     * and the injected memory. Here only the thread itself is imported: the user's messages and the
     * agents' final answers, once each. A thread becomes one session per stretch between "/new"
     * markers, so a long thread is not re-indexed whole after every turn. Failed turns and markers
     * are skipped.
     */
    static int[] ingestChat(Connection c) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name='chat_messages'");
             ResultSet r = p.executeQuery()) {
            if (!r.next()) return new int[]{0, 0};   // no chat in this database
        }
        record Row(int seq, String author, String recipients, String status, String text, String ts) {}
        record Thread(long id, String project, String root) {}
        List<Thread> threads = new ArrayList<>();
        try (PreparedStatement p = c.prepareStatement("SELECT id,project,root FROM chat_threads ORDER BY id");
             ResultSet r = p.executeQuery()) {
            while (r.next()) threads.add(new Thread(r.getLong(1), r.getString(2), r.getString(3)));
        }
        int sessions = 0, messages = 0;
        for (Thread t : threads) {
            List<List<Row>> stretches = new ArrayList<>();
            List<Row> current = new ArrayList<>();
            stretches.add(current);
            try (PreparedStatement p = c.prepareStatement(
                    "SELECT seq,author,recipients,status,text,created_at FROM chat_messages WHERE thread_id=? ORDER BY seq")) {
                p.setLong(1, t.id());
                try (ResultSet r = p.executeQuery()) {
                    while (r.next()) {
                        Row row = new Row(r.getInt(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5), r.getString(6));
                        if (row.author().equals("system") && "revert".equals(row.recipients())) {
                            continue;   // "changes undone" line: same session, nothing to index
                        } else if (row.author().equals("system")) {   // "/new": the next stretch starts
                            current = new ArrayList<>();
                            stretches.add(current);
                        } else {
                            current.add(row);
                        }
                    }
                }
            }
            for (List<Row> rows : stretches) {
                List<Msg> msgs = new ArrayList<>();
                String title = null;
                for (Row row : rows) {
                    if (!"ok".equals(row.status())) continue;
                    boolean user = row.author().equals("user");
                    // Who spoke to whom stays in the text: the thread has three participants.
                    String head = user ? "@" + (row.recipients().contains(",") ? "both" : row.recipients()) + " "
                                       : "[" + row.author() + "] ";
                    String text = Content.clip(head + row.text());
                    if (user && title == null)
                        title = row.text().substring(0, Math.min(160, row.text().length())).replace('\n', ' ');
                    msgs.add(new Msg(user ? "user" : "assistant", row.ts(), text));
                }
                if (msgs.isEmpty() || rows.isEmpty()) continue;
                // Stable per stretch: the thread and the seq it starts at.
                String sid = "chat:" + t.id() + ":" + rows.get(0).seq();
                String sig = rows.size() + ":" + rows.get(rows.size() - 1).seq();
                if (excluded(c, sid, CHAT_SOURCE, t.project())) continue;
                if (alreadyCurrent(c, sid, sig, -1)) continue;
                replaceSession(c, sid, CHAT_SOURCE, t.project(), title == null ? "(AIBRAIN chat)" : title,
                    msgs.get(0).ts(), msgs.get(msgs.size() - 1).ts(), "chat:" + t.root(), sig, msgs);
                if (!c.getAutoCommit()) c.commit();
                sessions++;
                messages += msgs.size();
            }
        }
        return new int[]{sessions, messages};
    }

    static int[] ingestClaudeCode(Connection c) throws Exception {
        int newS = 0, newM = 0;
        if (!Files.isDirectory(PROJECTS)) return new int[]{0, 0};

        List<Path> files = new ArrayList<>();
        try (Stream<Path> s = Files.walk(PROJECTS)) {
            s.filter(p -> p.toString().endsWith(".jsonl")).sorted().forEach(files::add);
        }

        for (Path f : files) {
            String sid = f.getFileName().toString().replaceFirst("\\.jsonl$", "");
            long mtimeMs = Files.getLastModifiedTime(f).toMillis();
            String sig = mtimeMs + ":" + Files.size(f);
            if (alreadyCurrent(c, sid, sig, mtimeMs)) continue;

            List<Msg> msgs = new ArrayList<>();
            String firstUser = null, started = null, ended = null;

            try (BufferedReader br = Files.newBufferedReader(f)) {
                String line;
                while ((line = br.readLine()) != null) {
                    line = line.strip();
                    if (line.isEmpty()) continue;
                    JsonNode o;
                    try { o = M.readTree(line); } catch (Exception e) { continue; }

                    String ts = o.path("timestamp").isMissingNode() ? null : o.path("timestamp").asText(null);
                    if (started == null) started = ts;
                    if (ts != null) ended = ts;

                    String typ = o.path("type").asText("");
                    if (!typ.equals("user") && !typ.equals("assistant")) continue;

                    JsonNode msg = o.path("message");
                    if (!msg.isObject()) continue;

                    String txt = Content.clip(Content.blocksText(msg.path("content")));
                    if (typ.equals("user") && Content.isNoise(txt)) continue;
                    if (txt.isEmpty()) continue;

                    if (typ.equals("user") && firstUser == null && !txt.startsWith("[")) {
                        firstUser = txt.substring(0, Math.min(160, txt.length())).replace("\n", " ");
                    }
                    msgs.add(new Msg(typ, ts, txt));
                }
            }
            if (msgs.isEmpty()) continue;

            String project = f.getParent() != null ? f.getParent().getFileName().toString() : "";
            if (excluded(c, sid, "claude_code", project)) continue;
            String title = firstUser != null ? firstUser : "(Claude Code session)";
            replaceSession(c, sid, "claude_code", project, title, started, ended,
                           f.toString(), sig, msgs);
            if (!c.getAutoCommit()) c.commit();
            newS++;
            newM += msgs.size();
        }
        return new int[]{newS, newM};
    }

    /**
     * Whether the stored signature matches the file. The signature is
     * {@code "<mtime ms>:<size>"}: mtime alone (formerly whole seconds) misses a
     * second write within the same second. A legacy seconds-only signature that
     * still matches is upgraded in place instead of re-indexing the session, which
     * would throw away its curated segments.
     */
    private static boolean alreadyCurrent(Connection c, String sid, String sig, long mtimeMs)
            throws SQLException {
        String stored;
        try (PreparedStatement ps = c.prepareStatement("SELECT src_sig FROM sessions WHERE id=?")) {
            ps.setString(1, sid);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return false;
                stored = rs.getString(1);
            }
        }
        if (sig.equals(stored)) return true;
        if (stored != null && stored.equals(String.valueOf(mtimeMs / 1000L))) {
            try (PreparedStatement up = c.prepareStatement("UPDATE sessions SET src_sig=? WHERE id=?")) {
                up.setString(1, sig);
                up.setString(2, sid);
                up.executeUpdate();
            }
            return true;
        }
        return false;
    }

    /** Replace a session and all its messages/segments (content changed -> re-index). */
    static void replaceSession(Connection c, String id, String source, String project,
                               String title, String started, String ended,
                               String srcPath, String sig, List<Msg> msgs) throws SQLException {
        int dirtyFrom = 0;
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT role,ts,text FROM messages WHERE session_id=? ORDER BY seq")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next() && dirtyFrom < msgs.size()) {
                    Msg next = msgs.get(dirtyFrom);
                    if (!java.util.Objects.equals(rs.getString(1), next.role()) ||
                        !java.util.Objects.equals(rs.getString(2), next.ts()) ||
                        !java.util.Objects.equals(rs.getString(3), next.text())) break;
                    dirtyFrom++;
                }
            }
        }
        int previousCount = 0;
        String oldSummary = null;
        try (PreparedStatement ps = c.prepareStatement("SELECT summary FROM sessions WHERE id=?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) { if (rs.next()) oldSummary = rs.getString(1); }
        }
        try (PreparedStatement ps = c.prepareStatement("SELECT count(*) FROM messages WHERE session_id=?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) { if (rs.next()) previousCount = rs.getInt(1); }
        }
        if (dirtyFrom < previousCount || dirtyFrom < msgs.size()) {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO index_versions(session_id,revision) VALUES(?,1) ON CONFLICT(session_id) DO UPDATE SET revision=revision+1")) {
                ps.setString(1,id); ps.executeUpdate();
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO index_queue(session_id,dirty_from,revision,updated_at) VALUES(?, ?, (SELECT revision FROM index_versions WHERE session_id=?), ?) " +
                    "ON CONFLICT(session_id) DO UPDATE SET dirty_from=min(index_queue.dirty_from,excluded.dirty_from), " +
                    "revision=excluded.revision,updated_at=excluded.updated_at")) {
                ps.setString(1, id);
                ps.setInt(2, dirtyFrom);
                ps.setString(3, id);
                ps.setString(4, Content.now());
                ps.executeUpdate();
            }
        }
        // messages_fts follows through the messages_ad trigger
        deleteBySession(c, "DELETE FROM messages WHERE session_id=?", id);
        deleteBySession(c, "DELETE FROM sessions WHERE id=?", id);

        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO sessions(id,source,project,title,started_at,ended_at," +
                "msg_count,summary,src_path,src_sig,indexed_at) VALUES(?,?,?,?,?,?,?,?,?,?,?)")) {
            ps.setString(1, id);
            ps.setString(2, source);
            ps.setString(3, project);
            ps.setString(4, title);
            ps.setString(5, started);
            ps.setString(6, ended);
            ps.setInt(7, msgs.size());
            ps.setString(8, oldSummary);
            ps.setString(9, srcPath);
            ps.setString(10, sig);
            ps.setString(11, Content.now());
            ps.executeUpdate();
        }

        // messages_fts is filled by the messages_ai trigger; rows go in as batches
        try (PreparedStatement pm = c.prepareStatement(
                "INSERT INTO messages(session_id,seq,role,ts,text) VALUES(?,?,?,?,?)")) {
            int seq = 0;
            for (Msg m : msgs) {
                pm.setString(1, id);
                pm.setInt(2, seq++);
                pm.setString(3, m.role());
                pm.setString(4, m.ts());
                pm.setString(5, m.text());
                pm.addBatch();
                if (seq % BATCH == 0) pm.executeBatch();
            }
            pm.executeBatch();
        }
    }

    private static final int BATCH = 500;

    private static boolean excluded(Connection c, String session, String source, String project) throws SQLException {
        try (PreparedStatement p=c.prepareStatement("SELECT 1 FROM import_exclusions WHERE (kind='session' AND value=?) OR (kind='source' AND value=?) OR (kind='project' AND value=?) LIMIT 1")) {
            p.setString(1,session); p.setString(2,source); p.setString(3,project);
            try(ResultSet r=p.executeQuery()) { return r.next(); }
        }
    }

    private static void deleteBySession(Connection c, String sql, String id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, id);
            ps.executeUpdate();
        }
    }

    private Ingest() {}
}
