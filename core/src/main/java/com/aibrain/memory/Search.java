package com.aibrain.memory;

import com.aibrain.memory.shared.MemorySearch;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;

/**
 * Read-side subcommands: search (FTS5), stats, pending, spine and set-segments.
 */
final class Search {

    static void search(String[] args) throws Exception {
        if (args.length < 2) {
            System.out.println("Usage: search <words>");
            return;
        }
        String source = "", project = "", since = "";
        java.util.List<String> terms = new java.util.ArrayList<>();
        for (int i=1;i<args.length;i++) {
            if (args[i].equals("--source") || args[i].equals("--project") || args[i].equals("--since")) {
                if (++i == args.length) throw new IllegalArgumentException("Missing filter value");
                switch(args[i-1]) { case "--source" -> source=args[i]; case "--project" -> project=args[i]; case "--since" -> since=args[i]; }
            } else terms.add(args[i]);
        }
        try (Connection c = Db.open()) {
            var results = MemorySearch.search(c, String.join(" ", terms), 8, source, project, since);
            if (results.isEmpty()) System.out.println("No results.");
            for (var hit : results) {
                String date = shorten(hit.date(), 10);
                if (hit.kind().equals("Topic")) {
                    System.out.printf("  [topic] %s — %s (%s seq %s)%n", hit.title(), hit.snippet(), hit.sessionId(), hit.seq());
                } else {
                    System.out.printf("  [%s] %s  (%s seq %s)\n     …%s…%n", date, shorten(hit.title(), 50), hit.sessionId(), hit.seq(), hit.snippet());
                    if (hit.kind().equals("Partial match")) System.out.println("(Partial match: at least one search term.)");
                }
            }
        }
    }

    /** Read actual surrounding messages for a search result. */
    static void context(String[] args) throws Exception {
        if (args.length < 3) throw new IllegalArgumentException("Usage: context <session-id> <seq> [radius]");
        int seq = Integer.parseInt(args[2]);
        int radius = Math.min(Content.posIntArg(args, 3, 2), 20);
        try (Connection c = Db.open(); PreparedStatement ps = c.prepareStatement(
                "SELECT seq,role,text FROM messages WHERE session_id=? AND seq BETWEEN ? AND ? ORDER BY seq")) {
            ps.setString(1, args[1]);
            ps.setInt(2, Math.max(0, seq-radius));
            ps.setInt(3, seq+radius);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) System.out.printf("[%d] %s: %s%n", rs.getInt(1), rs.getString(2), rs.getString(3));
            }
        }
    }

    static void queueStatus() throws Exception {
        try (Connection c = Db.open(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(
                "SELECT sum(CASE WHEN NOT EXISTS (SELECT 1 FROM segments g WHERE g.session_id=s.id) THEN 1 ELSE 0 END), " +
                "sum(CASE WHEN q.session_id IS NOT NULL AND EXISTS (SELECT 1 FROM segments g WHERE g.session_id=s.id) THEN 1 ELSE 0 END) " +
                "FROM sessions s LEFT JOIN index_queue q ON q.session_id=s.id")) {
            if (rs.next()) System.out.printf("unsegmented: %d · updated: %d%n", rs.getInt(1), rs.getInt(2));
        }
    }

    static void stats() throws Exception {
        try (Connection c = Db.open()) {
            statsOn(c);
        }
    }

    static void statsOn(Connection c) throws Exception {
        long s = count(c, "sessions");
        long m = count(c, "messages");
        long f = count(c, "facts");
        double mb = Files.exists(Db.dbPath()) ? Files.size(Db.dbPath()) / 1e6 : 0;
        System.out.printf("TOTAL: %d sessions · %d messages · %d facts · %.1f MB%n", s, m, f, mb);
    }

    static void pending(String[] args) throws Exception {
        int n = Content.posIntArg(args, 1, 20);
        try (Connection c = Db.open();
             PreparedStatement ps = c.prepareStatement(
                "SELECT s.id, s.ended_at, s.msg_count, s.project, COALESCE(s.summary, s.title), " +
                "COALESCE(q.dirty_from,0), COALESCE(q.revision,0) " +
                "FROM sessions s LEFT JOIN index_queue q ON q.session_id=s.id WHERE q.session_id IS NOT NULL OR NOT EXISTS " +
                "(SELECT 1 FROM segments g WHERE g.session_id=s.id) " +
                "ORDER BY s.ended_at DESC LIMIT ?")) {
            ps.setInt(1, n);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String end = shorten(rs.getString(2), 10);
                    String lbl = shorten(rs.getString(5), 80);
                    System.out.println(rs.getString(1) + "\t" + end + "\t" + rs.getInt(3) +
                                       "\t" + rs.getString(4) + "\t" + lbl + "\t" + rs.getInt(6) + "\t" + rs.getInt(7));
                }
            }
        }
    }

    static void spine(String[] args) throws Exception {
        if (args.length < 2) {
            System.out.println("Usage: spine <sid>");
            return;
        }
        String sid = args[1];
        try (Connection c = Db.open();
             PreparedStatement ps = c.prepareStatement(
                "SELECT seq, text FROM messages WHERE session_id=? " +
                "AND role='user' AND text NOT LIKE '[%' ORDER BY seq")) {
            ps.setString(1, sid);
            try (ResultSet rs = ps.executeQuery()) {
                boolean any = false;
                while (rs.next()) {
                    any = true;
                    String txt = rs.getString(2).replaceAll("\\s+", " ").strip();
                    txt = shorten(txt, 300);
                    System.out.println("[" + rs.getInt(1) + "] " + txt);
                }
                if (!any) System.out.println("(no user messages)");
            }
        }
    }

    static void segments(String[] args) throws Exception {
        if(args.length < 2) throw new IllegalArgumentException("Usage: segments <session-id>");
        try(Connection c=Db.open(); PreparedStatement p=c.prepareStatement("SELECT idx,start_seq,topic,summary FROM segments WHERE session_id=? ORDER BY idx")) {
            p.setString(1,args[1]);
            try(ResultSet r=p.executeQuery()) {
                while(r.next()) System.out.printf("[%d] start=%s %s — %s%n",r.getInt(1),r.getString(2),r.getString(3),r.getString(4));
            }
        }
    }

    /** Write a session's segments. Reads a JSON array of {topic, summary} from stdin. */
    static void setSegments(String[] args) throws Exception {
        if (args.length < 2) {
            System.out.println("Usage: set-segments <sid>");
            return;
        }
        String sid = args[1];
        JsonNode data = new ObjectMapper().readTree(new String(System.in.readAllBytes()));
        try (Connection c = Db.open()) {
            write(c, sid, args.length > 2 ? Long.parseLong(args[2]) : null, data);
        }
        System.out.println("segments: " + data.size() + " written for " + sid);
    }

    /**
     * Replace a session's topics. {@code revision}: the one {@code pending} gave (null: the session must have
     * none, as for a session never queued); a stale one is refused, since the session changed meanwhile.
     */
    static void write(Connection c, String sid, Long revision, JsonNode data) throws SQLException {
        if (data == null || !data.isArray() || data.isEmpty()) throw new IllegalArgumentException("Expected a nonempty JSON list of {topic, summary}");
        int last = -1;
        for (JsonNode seg : data) {
            if (!seg.isObject() || seg.path("topic").asText("").isBlank() || seg.path("summary").asText("").isBlank())
                throw new IllegalArgumentException("Every segment needs a topic and summary");
            JsonNode start = seg.path("start_seq");
            if (!start.isMissingNode() && !start.isNull()) {
                if (!start.isIntegralNumber() || start.asInt() < 0 || start.asInt() <= last)
                    throw new IllegalArgumentException("start_seq must be nonnegative and strictly increasing");
                last = start.asInt();
            }
        }
        c.setAutoCommit(false);
        try {
            try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM sessions WHERE id=?")) {
                ps.setString(1, sid);
                try (ResultSet rs = ps.executeQuery()) { if (!rs.next()) throw new SQLException("Session not found"); }
            }
            try (PreparedStatement ps = c.prepareStatement("SELECT COALESCE((SELECT revision FROM index_queue WHERE session_id=?),0)")) {
                ps.setString(1, sid);
                try (ResultSet rs = ps.executeQuery()) {
                    long current = rs.next() ? rs.getLong(1) : 0;
                    if ((revision == null && current != 0) || (revision != null && revision != current))
                        throw new SQLException("Missing or stale revision; read pending and retry");
                }
            }
            try (PreparedStatement del = c.prepareStatement("DELETE FROM segments WHERE session_id=?")) {
                del.setString(1, sid);
                del.executeUpdate();
            }
            try (PreparedStatement ins = c.prepareStatement(
                    "INSERT INTO segments(session_id,idx,topic,summary,start_seq,created_at) " +
                    "VALUES(?,?,?,?,?,?)")) {
                int i = 0;
                for (JsonNode seg : data) {
                    ins.setString(1, sid);
                    ins.setInt(2, i++);
                    ins.setString(3, shorten(seg.path("topic").asText(""), 120));
                    ins.setString(4, shorten(seg.path("summary").asText(""), 300));
                    JsonNode ss = seg.path("start_seq");
                    if (ss.isIntegralNumber()) ins.setInt(5, ss.asInt());
                    else ins.setNull(5, java.sql.Types.INTEGER);
                    ins.setString(6, Content.now());
                    ins.executeUpdate();
                }
            }
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM index_queue WHERE session_id=?")) {
                ps.setString(1, sid);
                ps.executeUpdate();
            }
            c.commit();
        } catch (SQLException e) {
            c.rollback();
            throw e;
        } finally {
            c.setAutoCommit(true);
        }
    }

    private static long count(Connection c, String table) throws SQLException {
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
            return rs.next() ? rs.getLong(1) : 0;
        }
    }

    /**
     * Turn raw user words into a safe FTS5 MATCH expression.
     * FTS5 treats characters like '-', ':' and '*' as query operators, so a word
     * such as "ADR-65" is parsed as "ADR" minus column "65" ("no such column: 65").
     * We wrap each whitespace-separated token in double quotes (doubling any '"'
     * inside it) so every token is matched as a literal phrase; the space between
     * tokens keeps FTS5's implicit AND, so all words must still appear.
     */
    static String ftsQuery(String raw) {
        return MemorySearch.query(raw);
    }

    private static String shorten(String s, int n) {
        if (s == null) return "";
        return s.length() <= n ? s : s.substring(0, n);
    }

    private Search() {}
}
