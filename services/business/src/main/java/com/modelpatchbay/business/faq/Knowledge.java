package com.modelpatchbay.business.faq;

import com.modelpatchbay.business.faq.model.*;
import com.modelpatchbay.business.faq.search.*;
import dev.langchain4j.model.embedding.onnx.bgesmallzhv15q.BgeSmallZhV15QuantizedEmbeddingModel;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

/** Immutable corpora. Each reader stays alive until shutdown so in-flight queries retain their version. */
@Service
@ConditionalOnProperty(name="KB_ENABLED",havingValue="true")
class Knowledge {
    static final String MODEL = "bge-small-zh-v1.5-q/1.25.0-beta35/whole-v1";
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final UUID node = UUID.randomUUID();
    private final Map<String,Reader> readers = new ConcurrentHashMap<>();
    private final BgeSmallZhV15QuantizedEmbeddingModel model = new BgeSmallZhV15QuantizedEmbeddingModel();
    private final boolean hybrid;
    record Document(String id, String question, String answer, String keywords, String version) {
        String text() { return question + " " + keywords.replace('|',' ') + " " + answer; }
    }
    record Reader(Map<String,FaqEntry> entries, LuceneFaqIndex lucene, KeywordFaqRetriever keywords) {}
    record Hit(String id, String title, String version, int rank, double score) {}
    record Comparison(String version, List<Hit> keyword, List<Hit> lucene, List<Hit> vector,
                      List<Hit> hybrid, boolean degraded, Map<String,Long> micros) {}

    Knowledge(JdbcTemplate db, TransactionTemplate tx, ObjectMapper json,
              @Value("${KB_HYBRID:false}") boolean hybrid) {
        this.db=db;
        this.tx=tx;
        this.json=json;
        this.hybrid=hybrid;
    }

    static String hash(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    String submit(String source) {
        if (!Set.of("demo","demo-hours").contains(source)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var docs = FaqService.corpus().stream().map(e -> {
            boolean revised = source.equals("demo-hours") && e.getId().equals("faq-service-hours");
            return new Document(e.getId(), e.getQuestion(),
                    revised ? e.getAnswer().replace("18:00","19:00") : e.getAnswer(),
                    e.getKeywords(), revised ? "demo-hours-v3" : e.getVersion());
        }).toList();
        String manifest = json.writeValueAsString(docs);
        String id = hash(MODEL + manifest);
        tx.executeWithoutResult(s -> {
            if (db.update("INSERT INTO kb_versions(version,manifest,model,dimension,state) VALUES(?,?,?,512,'BUILDING') ON CONFLICT DO NOTHING",
                    id, manifest, MODEL) == 0) return;
            db.update("INSERT INTO kb_builds(version,total) VALUES(?,?)",id,docs.size());
            enqueue(id,0,false);
        });
        return id;
    }

    private void enqueue(String id, int generation, boolean dead) {
        String event = UUID.randomUUID().toString();
        db.update("""
            INSERT INTO outbox_events(event_id,kb_version,generation,event_type,routing_key,payload,available_at)
            VALUES(?,?,?,?,?,?::jsonb,now()+? * interval '1 second')
            """, event,id,generation,"kb.build",dead?"kb.dead":"kb.build.requested",
                json.writeValueAsString(Map.of("event",event,"version",id,"generation",generation)), generation*5);
    }

    private List<Document> documents(String id) {
        String data=db.queryForObject("SELECT manifest FROM kb_versions WHERE version=? AND model=? AND dimension=512",
                String.class,id,MODEL);
        if (!hash(MODEL+data).equals(id)) throw new IllegalStateException("manifest mismatch");
        return List.of(json.readValue(data,Document[].class));
    }

    private String embed(String text) {
        float[] vector=model.embed(text).content().vector();
        if (vector.length!=512) throw new IllegalStateException("wrong dimension");
        return Arrays.toString(vector);
    }

    @Scheduled(fixedDelay=5000)
    void reclaim() {
        tx.executeWithoutResult(s -> db.queryForList("""
            UPDATE kb_builds SET token=NULL,lease_until=NULL,error='expired',failures=failures+1
            WHERE lease_until<clock_timestamp() RETURNING version,failures
            """).forEach(row -> {
                String id=(String)row.get("version");
                int n=(int)row.get("failures");
                if (n>=4) db.update("UPDATE kb_versions SET state='FAILED' WHERE version=?",id);
                enqueue(id,n,n>=4);
            }));
    }

    void build(String id,int generation) {
        UUID token = UUID.randomUUID();
        if (db.update("""
            UPDATE kb_builds b SET token=?,lease_until=now()+interval '60 seconds'
            FROM kb_versions v WHERE b.version=? AND v.version=b.version AND v.state='BUILDING'
            AND failures=? AND token IS NULL
            """,token,id,generation)==0) return;
        try {
            var docs=documents(id);
            for (Document d:docs) {
                String digest=hash(d.text());
                if (db.queryForObject("SELECT EXISTS(SELECT FROM kb_chunks WHERE version=? AND doc=? AND digest=?)",
                        Boolean.class,id,d.id,digest)) continue;
                String vector=embed(d.text());
                tx.executeWithoutResult(s -> {
                    if (db.update("""
                        UPDATE kb_builds SET completed=completed+1,lease_until=clock_timestamp()+interval '60 seconds'
                        WHERE version=? AND token=? AND lease_until>clock_timestamp()
                        """,id,token)!=1) throw new IllegalStateException("lost lease");
                    db.update("INSERT INTO kb_chunks(version,doc,digest,embedding) VALUES(?,?,?,?::vector)",
                            id,d.id,digest,vector);
                });
            }
            tx.executeWithoutResult(s -> {
                if (db.update("""
                    UPDATE kb_builds SET token=NULL,lease_until=NULL,error=NULL
                    WHERE version=? AND token=? AND completed=total AND lease_until>clock_timestamp()
                    """,id,token)!=1) throw new IllegalStateException("lost lease");
                db.update("UPDATE kb_versions SET state='VALIDATING' WHERE version=?",id);
                validate(id,docs);
                db.update("UPDATE kb_versions SET state='READY' WHERE version=?",id);
            });
        } catch (RuntimeException failure) {
            tx.executeWithoutResult(s -> {
                var failures=db.queryForList("""
                    UPDATE kb_builds SET failures=failures+1,error=?,token=NULL,lease_until=NULL
                    WHERE version=? AND token=? RETURNING failures
                    """,Integer.class,failure.getClass().getSimpleName(),id,token);
                if (failures.isEmpty()) return;
                int n=failures.getFirst();
                if (n>=4) db.update("UPDATE kb_versions SET state='FAILED' WHERE version=?",id);
                enqueue(id,n,n>=4);
            });
        }
    }

    private void validate(String id,List<Document> docs) {
        var expected=docs.stream().collect(Collectors.toMap(Document::id,d -> hash(d.text())));
        var actual=new HashMap<String,String>();
        db.query("SELECT doc,digest FROM kb_chunks WHERE version=? AND vector_dims(embedding)=512",
                (org.springframework.jdbc.core.RowCallbackHandler) r -> {actual.put(r.getString(1),r.getString(2));},id);
        if (!actual.equals(expected)) throw new IllegalStateException("incomplete index");
    }

    @Scheduled(fixedDelay=5000)
    void refresh() {
        db.update("""
            INSERT INTO kb_nodes VALUES(?,now()+interval '20 seconds')
            ON CONFLICT(node) DO UPDATE SET expires=excluded.expires
            """,node);
        for (String id: db.queryForList("SELECT version FROM kb_versions WHERE state IN ('READY','ACTIVE','RETIRED')",
                String.class)) {
            readers.computeIfAbsent(id,this::open);
            db.update("INSERT INTO kb_ready VALUES(?,?) ON CONFLICT DO NOTHING",node,id);
        }
    }

    private Reader open(String id) {
        var docs=documents(id);
        validate(id,docs);
        var entries=docs.stream().map(d -> new FaqEntry(d.id,d.question,d.answer,d.keywords,d.version+"@"+id)).toList();
        var lucene=new LuceneFaqIndex(entries);
        if (lucene.search("退款到账",3).isEmpty()) throw new IllegalStateException("invalid reader");
        return new Reader(entries.stream().collect(Collectors.toMap(FaqEntry::getId,e->e)),lucene,
                new KeywordFaqRetriever(entries));
    }

    List<Map<String,Object>> status() {
        return db.queryForList("""
            SELECT version,state,completed,total,failures,error,model,created_at FROM kb_versions
            JOIN kb_builds USING(version) ORDER BY created_at DESC LIMIT 100
            """);
    }

    String active() {
        return db.queryForObject("SELECT version FROM kb_active_version", String.class);
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"index not ready");
    }

    void activate(String id, String previous) {
        tx.executeWithoutResult(s -> {
            String old=db.queryForObject("SELECT version FROM kb_active_version FOR UPDATE",String.class);
            if (!Objects.equals(old,previous)) throw new ResponseStatusException(HttpStatus.CONFLICT);
            if (id.equals(old)) return;
            if (!readers.containsKey(id)) throw unavailable();
            validate(id,documents(id));
            if (db.update("""
                WITH live AS (SELECT node FROM kb_nodes WHERE expires>now())
                INSERT INTO kb_publications(previous,version,participants)
                SELECT ?,?,ARRAY(SELECT node FROM live) WHERE EXISTS(SELECT FROM live)
                AND NOT EXISTS(SELECT node FROM live EXCEPT SELECT node FROM kb_ready WHERE version=?)
                """,old,id,id)!=1) throw unavailable();
            db.update("UPDATE kb_versions SET state='RETIRED' WHERE version=?",old);
            if (db.update("UPDATE kb_versions SET state='ACTIVE' WHERE version=? AND state IN ('READY','RETIRED')",id)!=1)
                throw unavailable();
            db.update("UPDATE kb_active_version SET version=?",id);
        });
    }

    static List<String> fuse(List<String> lexical,List<String> semantic,int k) {
        Map<String,Double> scores=new HashMap<>();
        for (var hits:List.of(lexical,semantic)) {
            int i=0;
            for (String doc:new LinkedHashSet<>(hits)) scores.merge(doc,1.0/(k+(++i)),Double::sum);
        }
        return scores.keySet().stream().sorted(Comparator.<String>comparingDouble(scores::get)
                .reversed().thenComparing(String::compareTo)).limit(3).toList();
    }

    private static List<Hit> hits(List<FaqHit> raw) {
        List<Hit> results=new ArrayList<>();
        for (FaqHit h:raw) {
            var d=h.getEntry();
            results.add(new Hit(d.getId(),d.getQuestion(),d.getVersion(),results.size()+1,h.getScore()));
        }
        return results;
    }

    List<FaqHit> search(String q,int limit) {
        String id=active();
        if (id==null) return null;
        var reader=readers.get(id);
        if (reader==null) throw unavailable();
        if (!hybrid) return reader.lucene.search(q,limit);
        return compare(id,q).hybrid.stream().limit(limit)
                .map(h -> new FaqHit(reader.entries.get(h.id),h.score)).toList();
    }

    Comparison compare(String q) { return compare(active(),q); }

    private Comparison compare(String id,String q) {
        if (id==null || !readers.containsKey(id)) throw unavailable();
        var reader=readers.get(id);
        long a=System.nanoTime();
        var keywords=hits(reader.keywords.search(q,3));
        long b=System.nanoTime();
        var lexical=hits(reader.lucene.search(q,3));
        long c=System.nanoTime();
        long embedded=c;
        List<Hit> vectors=List.of();
        boolean degraded=false;
        try {
            var vector=embed("为这个句子生成表示以用于检索相关文章："+q);
            embedded=System.nanoTime();
            vectors=hits(db.query("""
                SELECT doc,1-(embedding <=> ?::vector) AS score FROM kb_chunks
                WHERE version=? ORDER BY score DESC,doc LIMIT 3
                """,(r,i)->new FaqHit(reader.entries.get(r.getString(1)),r.getDouble(2)),vector,id));
            if (vectors.isEmpty()) degraded=true;
        } catch (RuntimeException e) {
            degraded=true;
        }
        long d=System.nanoTime();
        var left=lexical.stream().map(Hit::id).toList();
        var right=vectors.stream().filter(h->h.score>=0.65).map(Hit::id).toList();
        List<Hit> mixed=new ArrayList<>();
        for (String doc:fuse(left,right,60)) {
            double rrf=(left.contains(doc)?1.0/(61+left.indexOf(doc)):0)
                    +(right.contains(doc)?1.0/(61+right.indexOf(doc)):0);
            var entry=reader.entries.get(doc);
            mixed.add(new Hit(doc,entry.getQuestion(),entry.getVersion(),mixed.size()+1,rrf));
        }
        long e=System.nanoTime();
        return new Comparison(id,keywords,lexical,vectors,mixed,degraded,Map.of(
                "keyword",(b-a)/1000,"lucene",(c-b)/1000,"embedding",(embedded-c)/1000,
                "vector",(d-embedded)/1000,"fusion",(e-d)/1000));
    }

    @PreDestroy void close() throws IOException {
        for (var reader:readers.values()) reader.lucene.close();
    }
}
