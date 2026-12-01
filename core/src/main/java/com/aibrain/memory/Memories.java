package com.aibrain.memory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.*;
import java.util.Set;

/** Explicit, sourced memories and typed links. No facts are inferred automatically. */
final class Memories {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> ATTRIBUTION = Set.of("user", "assistant", "inferred");
    private static final Set<String> STATES = Set.of("active", "uncertain", "superseded");

    static void add() throws Exception {
        JsonNode j = JSON.readTree(System.in);
        String kind = required(j, "kind"), content = required(j, "content");
        String sid = required(j, "source_session"), attribution = required(j, "attribution");
        if (!ATTRIBUTION.contains(attribution)) throw new IllegalArgumentException("Invalid attribution");
        if (!j.path("source_seq").isIntegralNumber()) throw new IllegalArgumentException("source_seq required");
        int seq = j.path("source_seq").asInt();
        try (Connection c = Db.open()) {
            String hash = sourceHash(c, sid, seq);
            try (PreparedStatement p = c.prepareStatement("INSERT INTO memories(kind,content,source_session,source_seq,source_hash,attribution,created_at) VALUES(?,?,?,?,?,?,?)", Statement.RETURN_GENERATED_KEYS)) {
                p.setString(1, kind); p.setString(2, content); p.setString(3, sid); p.setInt(4, seq); p.setString(5,hash); p.setString(6, attribution); p.setString(7, Content.now()); p.executeUpdate();
                try (ResultSet rs = p.getGeneratedKeys()) { if (rs.next()) System.out.println("memory: " + rs.getLong(1)); }
            }
        }
    }

    static void find(String[] args) throws Exception {
        if (args.length < 2) throw new IllegalArgumentException("Usage: memory-find <text>");
        String needle = String.join(" ", java.util.Arrays.copyOfRange(args, 1, args.length));
        try (Connection c = Db.open(); PreparedStatement p = c.prepareStatement("SELECT id,kind,content,source_session,source_seq,attribution,state,superseded_by,source_hash FROM memories WHERE instr(lower(content),lower(?))>0 ORDER BY CASE state WHEN 'active' THEN 0 ELSE 1 END,id DESC LIMIT 50")) {
            p.setString(1, needle);
            try (ResultSet rs = p.executeQuery()) { while (rs.next()) {
                boolean valid; try { valid=rs.getString(9).equals(sourceHash(c,rs.getString(4),rs.getInt(5))); } catch(SQLException e) {valid=false;}
                System.out.printf("[%d] %s: %s (%s; %s; %s seq %d; source %s; replaced by %s)%n",rs.getLong(1),rs.getString(2),rs.getString(3),rs.getString(6),rs.getString(7),rs.getString(4),rs.getInt(5),valid?"verified":"changed or missing",rs.getString(8));
            }}
        }
    }

    static void link() throws Exception {
        JsonNode j = JSON.readTree(System.in);
        if (!j.path("from_id").isIntegralNumber() || !j.path("to_id").isIntegralNumber() || !j.path("source_seq").isIntegralNumber()) throw new IllegalArgumentException("IDs and source_seq required");
        String relation = required(j,"relation"), sid = required(j,"source_session");
        int seq = j.path("source_seq").asInt();
        try (Connection c = Db.open()) {
            String hash = sourceHash(c,sid,seq);
            requireMemory(c,j.path("from_id").asLong()); requireMemory(c,j.path("to_id").asLong());
            try (PreparedStatement p = c.prepareStatement("INSERT INTO memory_links(from_id,relation,to_id,source_session,source_seq,source_hash) VALUES(?,?,?,?,?,?)")) {
                p.setLong(1,j.path("from_id").asLong()); p.setString(2,relation); p.setLong(3,j.path("to_id").asLong()); p.setString(4,sid); p.setInt(5,seq); p.setString(6,hash); p.executeUpdate();
            }
            System.out.println("link: added");
        }
    }

    static void links(String[] args) throws Exception {
        if (args.length < 2) throw new IllegalArgumentException("Usage: memory-links <id>");
        long id = Long.parseLong(args[1]);
        try (Connection c = Db.open(); PreparedStatement p = c.prepareStatement("SELECT l.from_id,l.relation,l.to_id,l.source_session,l.source_seq,l.source_hash,a.content,b.content FROM memory_links l JOIN memories a ON a.id=l.from_id JOIN memories b ON b.id=l.to_id WHERE l.from_id=? OR l.to_id=?")) {
            p.setLong(1,id); p.setLong(2,id);
            try (ResultSet rs = p.executeQuery()) { while(rs.next()) {
                boolean valid; try {valid=rs.getString(6).equals(sourceHash(c,rs.getString(4),rs.getInt(5)));} catch(SQLException e) {valid=false;}
                System.out.printf("%d --%s--> %d (%s seq %d; source %s)%n  %s → %s%n",rs.getLong(1),rs.getString(2),rs.getLong(3),rs.getString(4),rs.getInt(5),valid?"verified":"changed or missing",rs.getString(7),rs.getString(8));
            }}
        }
    }

    static void update(String[] args) throws Exception {
        if (args.length < 3 || !STATES.contains(args[2])) throw new IllegalArgumentException("Usage: memory-state <id> <active|uncertain|superseded> [replacement-id]");
        long id = Long.parseLong(args[1]);
        if (args[2].equals("superseded") && args.length < 4) throw new IllegalArgumentException("Replacement id required");
        try (Connection c = Db.open()) {
            requireMemory(c,id);
            if (args.length > 3) { long replacement = Long.parseLong(args[3]); requireMemory(c,replacement); if (replacement == id) throw new IllegalArgumentException("Cannot supersede itself"); }
            try (PreparedStatement p = c.prepareStatement("UPDATE memories SET state=?,superseded_by=? WHERE id=?")) {
                p.setString(1,args[2]); if(args.length>3) p.setLong(2,Long.parseLong(args[3])); else p.setNull(2,Types.INTEGER); p.setLong(3,id); p.executeUpdate();
            }
            System.out.println("memory: updated");
        }
    }

    private static String required(JsonNode j, String name) { String v=j.path(name).asText("").strip(); if(v.isEmpty()) throw new IllegalArgumentException(name+" required"); return v; }
    private static String sourceHash(Connection c,String sid,int seq) throws SQLException {
        try (PreparedStatement p=c.prepareStatement("SELECT role,text FROM messages WHERE session_id=? AND seq=?")) {p.setString(1,sid);p.setInt(2,seq);try(ResultSet r=p.executeQuery()){
            if(!r.next()) throw new SQLException("Source message not found");
            try { byte[] b=java.security.MessageDigest.getInstance("SHA-256").digest((r.getString(1)+"\0"+r.getString(2)).getBytes(java.nio.charset.StandardCharsets.UTF_8)); return java.util.HexFormat.of().formatHex(b); } catch(java.security.NoSuchAlgorithmException e) {throw new SQLException(e);}
        }}
    }
    private static void requireMemory(Connection c,long id) throws SQLException {
        try (PreparedStatement p=c.prepareStatement("SELECT 1 FROM memories WHERE id=?")) {p.setLong(1,id);try(ResultSet r=p.executeQuery()){if(!r.next()) throw new SQLException("Memory not found: "+id);}}
    }
    private Memories() {}
}
