package com.aibrain.desktop;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.nio.file.Files;
import java.sql.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import com.sun.net.httpserver.HttpServer;
import static org.junit.jupiter.api.Assertions.*;

class MemoryDaoTest {
    @TempDir Path temp;
    @Test void semanticSearchShowsOnlyCurrentSources() throws Exception {
        Path db=fixture();
        String hash=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest("Alpha\ntopic-only lookup".getBytes(StandardCharsets.UTF_8)));
        try(Connection c=DriverManager.getConnection("jdbc:sqlite:"+db);Statement s=c.createStatement()) {
            s.execute("CREATE TABLE semantic_vectors(session_id TEXT,segment_idx INTEGER,model TEXT,text_hash TEXT,vector TEXT)");
            try(PreparedStatement p=c.prepareStatement("INSERT INTO semantic_vectors VALUES('s',0,'test',?,'[1.0,0.0]')")){p.setString(1,hash);p.executeUpdate();}
        }
        HttpServer server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/api/embed",exchange->{byte[] response="{\"embeddings\":[[1.0,0.0]]}".getBytes(StandardCharsets.UTF_8);exchange.sendResponseHeaders(200,response.length);exchange.getResponseBody().write(response);exchange.close();});
        server.start();
        try {
            SemanticSearch search=new SemanticSearch(new MemoryDao(db),server.getAddress().getPort());
            assertEquals(0,search.search("cat","test","codex","","",5).get(0).seq());
            assertTrue(search.search("cat","test","claude_code","","",5).isEmpty());
            try(Connection c=DriverManager.getConnection("jdbc:sqlite:"+db);Statement s=c.createStatement()){s.execute("UPDATE segments SET summary='changed' WHERE idx=0");}
            assertTrue(search.search("cat","test","codex","","",5).isEmpty());
        } finally {server.stop(0);}
    }
    private Path fixture() throws Exception {
        Path db=temp.resolve("memory.db");
        try(Connection c=DriverManager.getConnection("jdbc:sqlite:"+db);Statement s=c.createStatement()) {
            s.execute("CREATE TABLE sessions(id TEXT PRIMARY KEY,project TEXT,source TEXT,ended_at TEXT,title TEXT,summary TEXT)");
            s.execute("CREATE TABLE messages(id INTEGER PRIMARY KEY,session_id TEXT,seq INTEGER,role TEXT,text TEXT)");
            s.execute("CREATE TABLE facts(id INTEGER PRIMARY KEY)");
            s.execute("CREATE TABLE segments(session_id TEXT,idx INTEGER,topic TEXT,summary TEXT,start_seq INTEGER)");
            s.execute("CREATE TABLE index_queue(session_id TEXT PRIMARY KEY)");
            s.execute("CREATE VIRTUAL TABLE messages_fts USING fts5(text,content='messages',content_rowid='id')");
            s.execute("CREATE VIRTUAL TABLE segments_fts USING fts5(topic,summary,content='segments',content_rowid='rowid')");
            s.execute("INSERT INTO sessions VALUES('s','project-simbo','codex','2026-01-01','Session',NULL)");
            s.execute("INSERT INTO segments VALUES('s',0,'Alpha','topic-only lookup',0),('s',1,'Second','later',200)");
            try(PreparedStatement p=c.prepareStatement("INSERT INTO messages(session_id,seq,role,text) VALUES('s',?,'user',?)")) {
                for(int i=0;i<350;i++){p.setInt(1,i);p.setString(2,i==320?"needle ADR-65":"message "+i);p.addBatch();}p.executeBatch();
            }
            s.execute("INSERT INTO messages_fts(messages_fts) VALUES('rebuild')");
            s.execute("INSERT INTO segments_fts(segments_fts) VALUES('rebuild')");
        }
        return db;
    }
    @Test void missingDatabaseIsAnErrorAndDoesNotCreateOne(){
        Path missing=temp.resolve("missing.db");
        assertThrows(SQLException.class,()->new MemoryDao(missing).stats());
        assertFalse(Files.exists(missing));
    }
    @Test void searchRetainsPositionAndPagesHaveNoGaps() throws Exception {
        MemoryDao dao=new MemoryDao(fixture());
        var hits=dao.search("ADR-65",60,"codex","simbo","");
        assertEquals(320,hits.stream().filter(h->h.kind().equals("Message")).findFirst().orElseThrow().seq());
        assertTrue(dao.search("needle",60,"claude_code","","").isEmpty());
        assertTrue(dao.search("topic-only",60,"codex","","").stream().anyMatch(h->h.kind().equals("Topic")));
        assertTrue(dao.search("!!!",60,"","","").isEmpty());
        assertTrue(dao.search("needle absent",60,"","","").stream().anyMatch(h->h.kind().equals("Partial match")));
        assertTrue(dao.search("needle",60,"","","2027-01-01").isEmpty());
        var first=dao.page("s",0,-1,0,false,100);
        var second=dao.page("s",0,-1,first.get(99).seq()+1,false,100);
        assertEquals(99,first.get(99).seq());assertEquals(100,second.get(0).seq());
        var before=dao.page("s",0,-1,300,true,100);
        assertEquals(200,before.get(0).seq());assertEquals(299,before.get(99).seq());
        var around=dao.page("s",0,-1,290,false,100);
        assertTrue(around.stream().anyMatch(m->m.seq()==320));
        assertEquals(199,dao.page("s",0,200,0,false,500).get(199).seq());
    }
    @Test void desktopConnectionIsReadOnly() throws Exception {
        MemoryDao dao=new MemoryDao(fixture());
        try(Connection c=dao.open();Statement s=c.createStatement()) {
            assertThrows(SQLException.class,()->s.execute("DELETE FROM sessions"));
        }
        assertEquals(1,dao.stats().sessions());
    }
    @Test void topicsHaveCorrectRangesAndPendingState() throws Exception {
        Path db=fixture();
        try(Connection c=DriverManager.getConnection("jdbc:sqlite:"+db);Statement s=c.createStatement()){s.execute("INSERT INTO index_queue VALUES('s')");}
        var dao=new MemoryDao(db); var topics=dao.recentTopics();
        assertEquals(2,topics.size()); assertTrue(topics.get(0).stale());
        assertEquals(200,topics.get(0).startSeq());assertEquals(-1,topics.get(0).endSeq());
        assertEquals(0,topics.get(1).startSeq());assertEquals(200,topics.get(1).endSeq());
        assertEquals(1,dao.stats().pending());
    }
    @Test void structuredMemoryChecksSourceAndShowsRelations() throws Exception {
        Path db=fixture();
        String hash=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest("user\0message 0".getBytes(StandardCharsets.UTF_8)));
        try(Connection c=DriverManager.getConnection("jdbc:sqlite:"+db);Statement s=c.createStatement()) {
            s.execute("CREATE TABLE memories(id INTEGER PRIMARY KEY,kind TEXT,content TEXT,state TEXT,attribution TEXT,source_session TEXT,source_seq INTEGER,source_hash TEXT)");
            s.execute("CREATE TABLE memory_links(from_id INTEGER,relation TEXT,to_id INTEGER,source_session TEXT,source_seq INTEGER,source_hash TEXT)");
            try(PreparedStatement p=c.prepareStatement("INSERT INTO memories VALUES(1,'decision','First','active','user','s',0,?),(2,'project','Second','active','user','s',0,?)")){p.setString(1,hash);p.setString(2,hash);p.executeUpdate();}
            try(PreparedStatement p=c.prepareStatement("INSERT INTO memory_links VALUES(1,'relates',2,'s',0,?)")){p.setString(1,hash);p.executeUpdate();}
        }
        MemoryDao dao=new MemoryDao(db);
        assertTrue(dao.memories().stream().allMatch(MemoryDao.Memory::verified));
        assertTrue(dao.links(1).get(0).contains("source verified"));
        try(Connection c=DriverManager.getConnection("jdbc:sqlite:"+db);Statement s=c.createStatement()){s.execute("UPDATE messages SET text='changed' WHERE seq=0");}
        assertFalse(dao.memories().get(0).verified());
        assertTrue(dao.links(1).get(0).contains("source changed or missing"));
    }
}
