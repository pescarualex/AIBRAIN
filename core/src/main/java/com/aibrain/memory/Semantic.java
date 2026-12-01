package com.aibrain.memory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.*;
import java.time.Duration;
import java.util.*;

/** Optional embeddings using only an Ollama server on loopback. Nothing is downloaded. */
final class Semantic {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    record Segment(String session, int idx, String topic, String summary, Integer seq) {
        String text() { return topic + "\n" + summary; }
    }
    record Result(Segment segment, double score) {}

    static void index(String[] args) throws Exception {
        if (args.length < 2) throw new IllegalArgumentException("Usage: semantic-index <ollama-model> [batch-size]");
        String model = args[1];
        if (model.isBlank()) throw new IllegalArgumentException("Model required");
        int limit = Math.min(Content.posIntArg(args,2,100),1000);
        int indexed = indexBatch(model, limit);
        System.out.printf("semantic: %d segments indexed (model %s; batch limit %d)%n",indexed,model,limit);
    }

    /** Complete all available batches. Individual vectors are committed as they finish. */
    static void sync(String[] args) throws Exception {
        String env = System.getenv("AIBRAIN_EMBED_MODEL");
        String model = args.length > 1 ? args[1] : env == null || env.isBlank() ? "bge-m3" : env;
        if (model.isBlank()) throw new IllegalArgumentException("Model required");
        int batch = Math.min(Content.posIntArg(args, 2, 1000), 1000);
        int total = 0;
        try {
            int count;
            do {
                count = indexBatch(model, batch);
                total += count;
            } while (count == batch);
        } catch (Exception e) {
            System.err.printf("semantic sync incomplete (model %s; %d segments in completed batches). " +
                "Saved vectors are retained; retry when local Ollama and the embedding model are available.%n", model, total);
            throw e;
        }
        System.out.printf("semantic sync complete: %d segments indexed (model %s)%n", total, model);
    }

    private static int indexBatch(String model, int limit) throws Exception {
        int indexed = 0;
        try (Connection c = Db.open()) {
            List<Segment> all = segments(c);
            for (Segment s : all) {
                String hash = hash(s.text());
                try (PreparedStatement p=c.prepareStatement("SELECT text_hash FROM semantic_vectors WHERE session_id=? AND segment_idx=? AND model=?")) {
                    p.setString(1,s.session()); p.setInt(2,s.idx()); p.setString(3,model);
                    try(ResultSet r=p.executeQuery()) { if(r.next() && hash.equals(r.getString(1))) continue; }
                }
                if(indexed>=limit) break;
                double[] vector=embed(model,s.text());
                // The row may have changed while the local model was computing.
                try (PreparedStatement p=c.prepareStatement("SELECT topic,summary FROM segments WHERE session_id=? AND idx=? AND NOT EXISTS (SELECT 1 FROM index_queue WHERE session_id=?)")) {
                    p.setString(1,s.session()); p.setInt(2,s.idx()); p.setString(3,s.session());
                    try(ResultSet r=p.executeQuery()) { if(!r.next() || !hash.equals(hash(r.getString(1)+"\n"+r.getString(2)))) continue; }
                }
                try(PreparedStatement p=c.prepareStatement("INSERT INTO semantic_vectors(session_id,segment_idx,model,text_hash,vector) VALUES(?,?,?,?,?) ON CONFLICT(session_id,segment_idx,model) DO UPDATE SET text_hash=excluded.text_hash, vector=excluded.vector")) {
                    p.setString(1,s.session());p.setInt(2,s.idx());p.setString(3,model);p.setString(4,hash);p.setString(5,JSON.writeValueAsString(vector));p.executeUpdate();
                }
                indexed++;
            }
        }
        return indexed;
    }
    static void search(String[] args) throws Exception {
        if(args.length<3) throw new IllegalArgumentException("Usage: semantic-search <ollama-model> <question>");
        String model=args[1], query=String.join(" ",Arrays.copyOfRange(args,2,args.length));
        double[] target=embed(model,query);
        List<Result> found=new ArrayList<>();
        try(Connection c=Db.open(); PreparedStatement p=c.prepareStatement("SELECT g.session_id,g.idx,g.topic,g.summary,g.start_seq,v.text_hash,v.vector FROM semantic_vectors v JOIN segments g ON g.session_id=v.session_id AND g.idx=v.segment_idx WHERE v.model=? AND NOT EXISTS (SELECT 1 FROM index_queue q WHERE q.session_id=g.session_id)")) {
            p.setString(1,model);
            try(ResultSet r=p.executeQuery()) {
                while(r.next()) {
                    Integer seq=(Integer)r.getObject(5);
                    Segment s=new Segment(r.getString(1),r.getInt(2),r.getString(3),r.getString(4),seq);
                    if(!hash(s.text()).equals(r.getString(6))) continue;
                    double[] v=JSON.readValue(r.getString(7),double[].class);
                    if(v.length!=target.length) continue;
                    double score=cosine(target,v);
                    if(Double.isFinite(score)) found.add(new Result(s,score));
                }
            }
        }
        found.sort(Comparator.comparingDouble(Result::score).reversed());
        for(Result r:found.subList(0,Math.min(8,found.size()))) {
            Segment s=r.segment();
            System.out.printf(Locale.ROOT,"[%.3f] %s — %s (%s seq %s)%n",r.score(),s.topic(),s.summary(),s.session(),s.seq());
        }
        if(found.isEmpty()) System.out.println("No current semantic results; index segmented sessions first.");
    }
    private static List<Segment> segments(Connection c) throws SQLException {
        List<Segment> out=new ArrayList<>();
        try(Statement st=c.createStatement();ResultSet r=st.executeQuery("SELECT g.session_id,g.idx,g.topic,g.summary,g.start_seq FROM segments g JOIN sessions s ON s.id=g.session_id WHERE NOT EXISTS (SELECT 1 FROM index_queue q WHERE q.session_id=g.session_id) ORDER BY s.ended_at DESC,g.idx")) {
            while(r.next()) out.add(new Segment(r.getString(1),r.getInt(2),r.getString(3),r.getString(4),(Integer)r.getObject(5)));
        }
        return out;
    }
    private static double[] embed(String model,String text) throws Exception {
        return embed(model, text, Duration.ofMinutes(2));
    }
    static double[] embed(String model,String text,Duration timeout) throws Exception {
        int port=Integer.getInteger("aibrain.ollama.port",11434);
        if(port<1 || port>65535) throw new IllegalArgumentException("Invalid Ollama port");
        ObjectNode body=JSON.createObjectNode(); body.put("model",model); body.put("input",text);
        HttpRequest req=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api/embed")).timeout(timeout).header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))).build();
        HttpResponse<String> res=HTTP.send(req,HttpResponse.BodyHandlers.ofString());
        if(res.statusCode()!=200) throw new IllegalStateException("Local Ollama embedding request failed: HTTP "+res.statusCode()+". Install or select an embedding model.");
        JsonNode node=JSON.readTree(res.body()).path("embeddings").path(0);
        if(!node.isArray() || node.isEmpty() || node.size()>65536) throw new IllegalStateException("Invalid embedding response");
        double[] v=new double[node.size()];
        for(int i=0;i<v.length;i++) {if(!node.get(i).isNumber()) throw new IllegalStateException("Invalid embedding value");v[i]=node.get(i).asDouble();if(!Double.isFinite(v[i])) throw new IllegalStateException("Invalid embedding value");}
        return v;
    }
    static double cosine(double[] a,double[] b) {double dot=0,aa=0,bb=0; for(int i=0;i<a.length;i++){dot+=a[i]*b[i];aa+=a[i]*a[i];bb+=b[i]*b[i];}return aa==0||bb==0?Double.NaN:dot/Math.sqrt(aa*bb);}
    static String hash(String s) throws Exception {return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));}
    private Semantic() {}
}
