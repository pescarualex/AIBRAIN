package com.aibrain.memory;

import java.sql.*;
import java.util.Set;

/** Import exclusions and explicit removal of indexed copies, never original transcripts. */
final class Privacy {
    static void exclude(String[] args, boolean add) throws Exception {
        if(args.length!=3 || !Set.of("session","project","source").contains(args[1]) || args[2].isBlank())
            throw new IllegalArgumentException("Usage: " + (add?"exclude":"include") + " <session|project|source> <value>");
        try(Connection c=Db.open(); PreparedStatement p=c.prepareStatement(add ?
                "INSERT OR IGNORE INTO import_exclusions(kind,value) VALUES(?,?)" :
                "DELETE FROM import_exclusions WHERE kind=? AND value=?")) {
            p.setString(1,args[1]);p.setString(2,args[2]);p.executeUpdate();
            System.out.println(add ? "Excluded from future imports; existing data remains." : "Exclusion removed.");
        }
    }
    static void list() throws Exception {
        try(Connection c=Db.open(); Statement s=c.createStatement(); ResultSet r=s.executeQuery("SELECT kind,value FROM import_exclusions ORDER BY kind,value")) {
            while(r.next()) System.out.println(r.getString(1)+"\t"+r.getString(2));
        }
    }
    static void forget(String[] args) throws Exception {
        if(args.length!=2 || args[1].isBlank()) throw new IllegalArgumentException("Usage: forget-session <session-id>");
        String id=args[1];
        try(Connection c=Db.open()) {
            c.setAutoCommit(false);
            try(PreparedStatement p=c.prepareStatement("INSERT OR IGNORE INTO import_exclusions(kind,value) VALUES('session',?)")) {p.setString(1,id);p.executeUpdate();}
            String[] sql={
                "DELETE FROM memory_links WHERE source_session=? OR from_id IN (SELECT id FROM memories WHERE source_session=?) OR to_id IN (SELECT id FROM memories WHERE source_session=?)",
                "UPDATE memories SET state='uncertain',superseded_by=NULL WHERE superseded_by IN (SELECT id FROM memories WHERE source_session=?)",
                "DELETE FROM memories WHERE source_session=?", "DELETE FROM facts WHERE source_session=?",
                "DELETE FROM semantic_vectors WHERE session_id=?", "DELETE FROM segments WHERE session_id=?", "DELETE FROM messages WHERE session_id=?",
                "DELETE FROM index_queue WHERE session_id=?", "DELETE FROM index_versions WHERE session_id=?",
                "DELETE FROM sessions WHERE id=?"};
            for(String q:sql) try(PreparedStatement p=c.prepareStatement(q)) {
                int params=q.equals(sql[0])?3:1;
                for(int i=1;i<=params;i++) p.setString(i,id);
                p.executeUpdate();
            }
            c.commit();
            System.out.println("Indexed session and dependent memories removed; excluded from reimport. Original transcript unchanged.");
        }
    }
    private Privacy() {}
}
