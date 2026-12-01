package com.aibrain.desktop;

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

/** Searches only current, previously indexed summaries with the same model as the core. */
final class SemanticSearch {
    private final MemoryDao dao;
    private final int port;
    private final ObjectMapper json=new ObjectMapper();
    SemanticSearch(MemoryDao dao){this(dao,11434);}
    SemanticSearch(MemoryDao dao,int port){this.dao=dao;this.port=port;}
    private record Scored(MemoryDao.Hit hit,double score) {}
    List<MemoryDao.Hit> search(String query,String model,String source,String project,String since,int limit)throws Exception {
        if(query.isBlank())return List.of();
        double[] target=embed(query,model);List<Scored> results=new ArrayList<>();
        try(Connection c=dao.open()) {
            if(!MemoryDao.hasTable(c,"semantic_vectors") || !MemoryDao.hasTable(c,"index_queue")) throw new SQLException("Semantic index is not available. Run AIBRAIN indexing first.");
            String sql="SELECT s.ended_at,g.topic,g.summary,g.session_id,g.start_seq,v.text_hash,v.vector FROM semantic_vectors v JOIN segments g ON g.session_id=v.session_id AND g.idx=v.segment_idx JOIN sessions s ON s.id=g.session_id WHERE v.model=? AND (?='' OR s.source=?) AND (?='' OR instr(lower(s.project),lower(?))>0) AND (?='' OR s.ended_at>=?) AND NOT EXISTS (SELECT 1 FROM index_queue q WHERE q.session_id=g.session_id)";
            try(PreparedStatement p=c.prepareStatement(sql)) {
                p.setString(1,model);p.setString(2,source);p.setString(3,source);p.setString(4,project);p.setString(5,project);
                p.setString(6,since);p.setString(7,since);
                try(ResultSet r=p.executeQuery()){while(r.next()) {
                    String topic=r.getString(2),summary=r.getString(3);
                    if(!hash(topic+"\n"+summary).equals(r.getString(6)))continue;
                    double[] v=json.readValue(r.getString(7),double[].class);if(v.length!=target.length)continue;
                    double score=cosine(target,v);if(!Double.isFinite(score))continue;
                    String date=r.getString(1);date=date==null?"":date.substring(0,Math.min(10,date.length()));
                    results.add(new Scored(new MemoryDao.Hit(date,topic,summary,r.getString(4),r.getInt(5),String.format(Locale.ROOT,"Semantic %.2f",score)),score));
                }}
            }
        }
        results.sort(Comparator.comparingDouble(Scored::score).reversed());
        return results.stream().limit(limit).map(Scored::hit).toList();
    }
    private double[] embed(String text,String model)throws Exception {
        if(port<1||port>65535)throw new IllegalArgumentException("Invalid local port");
        ObjectNode body=json.createObjectNode();body.put("model",model);body.put("input",text);
        HttpRequest req=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api/embed")).header("Content-Type","application/json").timeout(Duration.ofSeconds(90)).POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build();
        HttpResponse<String> res;
        try {res=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build().send(req,HttpResponse.BodyHandlers.ofString());}
        catch(java.io.IOException e){throw new IllegalStateException("Local Ollama is unavailable. Start Ollama and try again.",e);}
        if(res.statusCode()!=200)throw new IllegalStateException("Local Ollama returned HTTP "+res.statusCode()+". Check the embedding model.");
        JsonNode node=json.readTree(res.body()).path("embeddings").path(0);
        if(!node.isArray()||node.isEmpty()||node.size()>65536)throw new IllegalStateException("Invalid local embedding response");
        double[] v=new double[node.size()];for(int i=0;i<v.length;i++){if(!node.get(i).isNumber())throw new IllegalStateException("Invalid embedding");v[i]=node.get(i).asDouble();if(!Double.isFinite(v[i]))throw new IllegalStateException("Invalid embedding");}return v;
    }
    private static double cosine(double[] a,double[] b){double dot=0,aa=0,bb=0;for(int i=0;i<a.length;i++){dot+=a[i]*b[i];aa+=a[i]*a[i];bb+=b[i]*b[i];}return aa==0||bb==0?Double.NaN:dot/Math.sqrt(aa*bb);}
    private static String hash(String s)throws Exception{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));}
}
