package com.aibrain.memory;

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
        String q = ftsQuery(String.join(" ", terms));
        if (q.isEmpty()) {
            // Input was only whitespace or punctuation the tokenizer drops: an empty
            // FTS5 MATCH is a syntax error, so there is simply nothing to look for.
            System.out.println("No results.");
            return;
        }
        try (Connection c = Db.open()) {
            searchSegments(c, q, source, project, since);
            if (!searchMessages(c, q, source, project, since)) {
                String[] words = q.split(" (?=\")");
                if (words.length > 1 && searchMessages(c, String.join(" OR ", words), source, project, since)) {
                    System.out.println("(Partial match: at least one search term.)");
                } else System.out.println("No message results.");
            }
        }
    }

    private static void searchSegments(Connection c, String q, String source, String project, String since) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("SELECT g.topic,g.summary,g.session_id,g.start_seq FROM segments_fts JOIN segments g ON g.rowid=segments_fts.rowid JOIN sessions s ON s.id=g.session_id WHERE segments_fts MATCH ? AND (?='' OR s.source=?) AND (?='' OR instr(lower(s.project),lower(?))>0) AND (?='' OR s.ended_at>=?) ORDER BY bm25(segments_fts) LIMIT 5")) {
            p.setString(1,q);
            setFilters(p,2,source,project,since);
            try (ResultSet r=p.executeQuery()) { while(r.next()) System.out.printf("  [topic] %s — %s (%s seq %s)%n",r.getString(1),r.getString(2),r.getString(3),r.getString(4)); }
        }
    }

    private static boolean searchMessages(Connection c, String q, String source, String project, String since) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                // external-content FTS: the hit's rowid is messages.id, so we know the seq
                "SELECT m.session_id, s.ended_at, s.title, " +
                "snippet(messages_fts,0,'»','«','…',14), m.seq " +
                "FROM messages_fts f JOIN messages m ON m.id=f.rowid " +
                "JOIN sessions s ON s.id=m.session_id " +
                "WHERE messages_fts MATCH ? AND (?='' OR s.source=?) AND (?='' OR instr(lower(s.project),lower(?))>0) AND (?='' OR s.ended_at>=?) ORDER BY bm25(messages_fts), s.ended_at DESC, m.seq DESC LIMIT ?")) {
            ps.setString(1, q);
            setFilters(ps,2,source,project,since);
            ps.setInt(8, 8);
            try (ResultSet rs = ps.executeQuery()) {
                boolean any = false;
                while (rs.next()) {
                    any = true;
                    String end = shorten(rs.getString(2), 10);
                    String title = shorten(rs.getString(3), 50);
                    System.out.println("  [" + end + "] " + title + "  (" + rs.getString(1) +
                                       " seq " + rs.getInt(5) + ")\n     …" + rs.getString(4) + "…");
                }
                return any;
            }
        }
    }

    private static void setFilters(PreparedStatement p,int first,String source,String project,String since) throws SQLException {
        p.setString(first,source); p.setString(first+1,source); p.setString(first+2,project);
        p.setString(first+3,project); p.setString(first+4,since); p.setString(first+5,since);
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
        try (Connection c = Db.open()) {
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM sessions WHERE id=?")) {
                ps.setString(1, sid);
                try (ResultSet rs = ps.executeQuery()) { if (!rs.next()) throw new SQLException("Session not found"); }
            }
            try (PreparedStatement ps = c.prepareStatement("SELECT COALESCE((SELECT revision FROM index_queue WHERE session_id=?),0)")) {
                ps.setString(1, sid);
                try (ResultSet rs = ps.executeQuery()) {
                    long current = rs.next() ? rs.getLong(1) : 0;
                    if ((args.length <= 2 && current != 0) || (args.length > 2 && Long.parseLong(args[2]) != current))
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
            System.out.println("segments: " + data.size() + " written for " + sid);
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
        StringBuilder out = new StringBuilder();
        for (String token : raw.strip().split("\\s+")) {
            if (token.isEmpty() || token.codePoints().noneMatch(Character::isLetterOrDigit)) continue;
            if (out.length() > 0) out.append(' ');
            out.append('"').append(token.replace("\"", "\"\"")).append('"');
        }
        return out.toString();
    }

    private static String shorten(String s, int n) {
        if (s == null) return "";
        return s.length() <= n ? s : s.substring(0, n);
    }

    private Search() {}
}
