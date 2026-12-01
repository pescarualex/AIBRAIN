package com.aibrain.memory.shared;

import java.sql.*;
import java.util.ArrayList;
import java.util.List;

/** Shared read-only lexical search for the CLI and desktop. */
public final class MemorySearch {
    public record Hit(String date,String title,String snippet,String sessionId,Integer seq,String kind) {}
    public static String query(String raw) {
        StringBuilder out=new StringBuilder();if(raw==null)return "";
        for(String t:raw.strip().split("\\s+")) {if(t.isEmpty()||t.codePoints().noneMatch(Character::isLetterOrDigit))continue;if(out.length()>0)out.append(' ');out.append('"').append(t.replace("\"","\"\"")).append('"');}
        return out.toString();
    }
    public static List<Hit> search(Connection c,String raw,int limit,String source,String project,String since)throws SQLException {
        String q=query(raw);if(q.isEmpty())return List.of();
        source=source==null?"":source;project=project==null?"":project;since=since==null?"":since;
        List<Hit> result=new ArrayList<>();
        if(hasTable(c,"segments_fts")) {
            String sql="SELECT s.ended_at,g.topic,g.summary,g.session_id,g.start_seq FROM segments_fts JOIN segments g ON g.rowid=segments_fts.rowid JOIN sessions s ON s.id=g.session_id WHERE segments_fts MATCH ? AND (?='' OR s.source=?) AND (?='' OR instr(lower(s.project),lower(?))>0) AND (?='' OR s.ended_at>=?) ORDER BY bm25(segments_fts) LIMIT ?";
            try(PreparedStatement p=c.prepareStatement(sql)){p.setString(1,q);filters(p,source,project,since);p.setInt(8,Math.min(limit,5));try(ResultSet r=p.executeQuery()){while(r.next()){int seq=r.getInt(5);Integer start=r.wasNull()?null:seq;result.add(new Hit(r.getString(1),r.getString(2),r.getString(3),r.getString(4),start,"Topic"));}}}
        }
        List<Hit> messages=messages(c,q,limit,source,project,since,"Message");
        if(messages.isEmpty() && q.contains(" \""))messages=messages(c,String.join(" OR ",q.split(" (?=\")")),limit,source,project,since,"Partial match");
        result.addAll(messages);return result;
    }
    private static List<Hit> messages(Connection c,String q,int limit,String source,String project,String since,String kind)throws SQLException {
        List<Hit> result=new ArrayList<>();
        String sql="SELECT s.ended_at,s.title,snippet(messages_fts,0,'[',']','…',14),m.session_id,m.seq FROM messages_fts JOIN messages m ON m.id=messages_fts.rowid JOIN sessions s ON s.id=m.session_id WHERE messages_fts MATCH ? AND (?='' OR s.source=?) AND (?='' OR instr(lower(s.project),lower(?))>0) AND (?='' OR s.ended_at>=?) ORDER BY bm25(messages_fts),s.ended_at DESC,m.seq DESC LIMIT ?";
        try(PreparedStatement p=c.prepareStatement(sql)){p.setString(1,q);filters(p,source,project,since);p.setInt(8,limit);try(ResultSet r=p.executeQuery()){while(r.next())result.add(new Hit(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getInt(5),kind));}}
        return result;
    }
    private static void filters(PreparedStatement p,String source,String project,String since)throws SQLException {p.setString(2,source);p.setString(3,source);p.setString(4,project);p.setString(5,project);p.setString(6,since);p.setString(7,since);}
    private static boolean hasTable(Connection c,String name)throws SQLException {try(PreparedStatement p=c.prepareStatement("SELECT 1 FROM sqlite_master WHERE name=?")){p.setString(1,name);try(ResultSet r=p.executeQuery()){return r.next();}}}
    private MemorySearch() {}
}
