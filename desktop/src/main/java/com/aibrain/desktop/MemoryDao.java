package com.aibrain.desktop;

import com.aibrain.memory.shared.MemorySearch;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Read-only queries against the shared AIBRAIN database. */
public final class MemoryDao {
    public record Stats(long sessions, long messages, long facts, double mb, long pending, long embeddings) {}
    public record Topic(String date, String project, String source, String label, String sub,
                        String sessionId, int startSeq, int endSeq, boolean stale) {}
    public record Hit(String date, String title, String snippet, String sessionId, int seq, String kind) {}
    public record Message(int seq, String role, String text) {}
    public record Memory(long id,String kind,String content,String state,String attribution,String sessionId,int seq,boolean verified) {}
    private record Seg(int idx, String topic, String summary, Integer startSeq) {}
    private final Path path;

    public MemoryDao() { this(dbPath()); }
    public MemoryDao(Path path) { this.path = path.toAbsolutePath(); }
    static Path dbPath() {
        String env = System.getenv("AIBRAIN_DB");
        return env != null && !env.isBlank() ? Path.of(env) : Path.of(System.getProperty("user.home"), ".aibrain", "memory.db");
    }
    Connection open() throws SQLException {
        if (!Files.isRegularFile(path)) throw new SQLException("Memory database not found: " + path);
        return DriverManager.getConnection("jdbc:sqlite:" + path.toUri() + "?mode=ro");
    }
    public Stats stats() throws SQLException {
        try (Connection c = open(); Statement st = c.createStatement()) {
            long sessions=count(st,"sessions"), messages=count(st,"messages"), facts=count(st,"facts");
            long pending=0;
            if (hasTable(c,"index_queue")) try(ResultSet r=st.executeQuery("SELECT count(*) FROM sessions s LEFT JOIN index_queue q ON q.session_id=s.id WHERE q.session_id IS NOT NULL OR NOT EXISTS (SELECT 1 FROM segments g WHERE g.session_id=s.id)")) { if(r.next()) pending=r.getLong(1); }
            double mb; try { mb=Files.size(path)/1e6; } catch(Exception e) { mb=0; }
            long embeddings=hasTable(c,"semantic_vectors")?count(st,"semantic_vectors"):0;
            return new Stats(sessions,messages,facts,mb,pending,embeddings);
        }
    }
    private static long count(Statement st,String name) throws SQLException { try(ResultSet r=st.executeQuery("SELECT count(*) FROM "+name)) { return r.next()?r.getLong(1):0; } }
    static boolean hasTable(Connection c,String name) throws SQLException {
        try(PreparedStatement p=c.prepareStatement("SELECT 1 FROM sqlite_master WHERE name=?")) {p.setString(1,name);try(ResultSet r=p.executeQuery()){return r.next();}}
    }
    public List<Topic> recentTopics() throws SQLException {
        List<Topic> out=new ArrayList<>();
        try(Connection c=open()) {
            boolean queue=hasTable(c,"index_queue");
            String sql="SELECT id,project,source,ended_at,title,summary"+(queue?",EXISTS(SELECT 1 FROM index_queue q WHERE q.session_id=sessions.id)":",0")+" FROM sessions ORDER BY ended_at DESC";
            try(Statement st=c.createStatement();ResultSet r=st.executeQuery(sql)) {
                while(r.next()) {
                    String id=r.getString(1),project=r.getString(2),source=r.getString(3),date=shortDate(r.getString(4)),title=r.getString(5),summary=r.getString(6); boolean stale=r.getInt(7)!=0;
                    List<Seg> segs=segments(c,id);
                    if(segs.isEmpty()) out.add(new Topic(date,project,source,summary!=null?summary:title,null,id,-1,-1,stale));
                    for(int i=segs.size()-1;i>=0;i--) {
                        Seg s=segs.get(i); int start=s.startSeq()==null?-1:s.startSeq();
                        int end=i+1<segs.size() && segs.get(i+1).startSeq()!=null?segs.get(i+1).startSeq():-1;
                        out.add(new Topic(date,project,source,s.topic(),s.summary(),id,start,end,stale));
                    }
                }
            }
        }
        return out;
    }
    private List<Seg> segments(Connection c,String id) throws SQLException {
        List<Seg> out=new ArrayList<>();
        try(PreparedStatement p=c.prepareStatement("SELECT idx,topic,summary,start_seq FROM segments WHERE session_id=? ORDER BY idx")) {
            p.setString(1,id);try(ResultSet r=p.executeQuery()) {while(r.next()) {int n=r.getInt(4);Integer start=r.wasNull()?null:n;out.add(new Seg(r.getInt(1),r.getString(2),r.getString(3),start));}}
        }
        return out;
    }
    public List<Hit> search(String query,int limit,String source,String project,String since) throws SQLException {
        try(Connection c=open()) {
            List<Hit> out=new ArrayList<>();
            for(var h:MemorySearch.search(c,query,limit,source,project,since))
                out.add(new Hit(shortDate(h.date()),h.title(),h.snippet(),h.sessionId(),h.seq()==null?0:h.seq(),h.kind()));
            return out;
        }
    }

    public List<Memory> memories() throws Exception {
        List<Memory> out=new ArrayList<>();
        try(Connection c=open()) {
            if(!hasTable(c,"memories"))return out;
            String sql="SELECT x.id,x.kind,x.content,x.state,x.attribution,x.source_session,x.source_seq,x.source_hash,m.role,m.text FROM memories x LEFT JOIN messages m ON m.session_id=x.source_session AND m.seq=x.source_seq ORDER BY x.id DESC";
            try(Statement st=c.createStatement();ResultSet r=st.executeQuery(sql)) {
                while(r.next()) {
                    String role=r.getString(9),text=r.getString(10);boolean verified=false;
                    if(role!=null&&text!=null) {
                        byte[] digest=java.security.MessageDigest.getInstance("SHA-256").digest((role+"\0"+text).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        verified=java.util.HexFormat.of().formatHex(digest).equals(r.getString(8));
                    }
                    out.add(new Memory(r.getLong(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5),r.getString(6),r.getInt(7),verified));
                }
            }
        }
        return out;
    }

    public List<String> links(long id) throws SQLException {
        List<String> out=new ArrayList<>();
        try(Connection c=open()) {
            if(!hasTable(c,"memory_links"))return out;
            String sql="SELECT a.content,l.relation,b.content,l.source_session,l.source_seq,l.source_hash,m.role,m.text FROM memory_links l JOIN memories a ON a.id=l.from_id JOIN memories b ON b.id=l.to_id LEFT JOIN messages m ON m.session_id=l.source_session AND m.seq=l.source_seq WHERE l.from_id=? OR l.to_id=?";
            try(PreparedStatement p=c.prepareStatement(sql)) {p.setLong(1,id);p.setLong(2,id);try(ResultSet r=p.executeQuery()) {while(r.next()) {
                boolean valid=false;String role=r.getString(7),text=r.getString(8);
                if(role!=null&&text!=null) try{byte[] hash=java.security.MessageDigest.getInstance("SHA-256").digest((role+"\0"+text).getBytes(java.nio.charset.StandardCharsets.UTF_8));valid=java.util.HexFormat.of().formatHex(hash).equals(r.getString(6));}catch(java.security.NoSuchAlgorithmException e){throw new SQLException(e);}
                out.add(r.getString(1)+" — "+r.getString(2)+" → "+r.getString(3)+" ["+(valid?"source verified":"source changed or missing")+"]");
            }}}
        }
        return out;
    }

    /** Fetch a bounded page in a topic or session. before=true returns the last page before anchor. */
    public List<Message> page(String id,int start,int end,int anchor,boolean before,int limit) throws SQLException {
        if(limit<1 || limit>500) throw new IllegalArgumentException("Invalid page size");
        List<Message> out=new ArrayList<>();
        String sql="SELECT seq,role,text FROM messages WHERE session_id=? AND seq>=? AND (?<0 OR seq<?) AND seq "+(before?"<":" >=")+" ? ORDER BY seq "+(before?"DESC":"ASC")+" LIMIT ?";
        try(Connection c=open();PreparedStatement p=c.prepareStatement(sql)) {
            p.setString(1,id);p.setInt(2,Math.max(0,start));p.setInt(3,end);p.setInt(4,end);p.setInt(5,anchor);p.setInt(6,limit);
            try(ResultSet r=p.executeQuery()){while(r.next())out.add(new Message(r.getInt(1),r.getString(2),r.getString(3)));}
        }
        if(before)Collections.reverse(out);
        return out;
    }
    private static String shortDate(String ts){return ts==null?"":ts.substring(0,Math.min(10,ts.length()));}
}
