package com.modelpatchbay.business.faq.persistence;

import com.modelpatchbay.business.faq.model.ChunkDigestRow;
import com.modelpatchbay.business.faq.model.ReclaimRow;
import com.modelpatchbay.business.faq.model.VectorHitRow;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;
import java.util.Map;

@Mapper
public interface KnowledgeMapper {

    @Select("""
            SELECT EXISTS(
                SELECT FROM outbox_events
                WHERE event_id = #{eventId}
                  AND kb_version = #{kbVersion}
                  AND generation = #{generation}
                  AND routing_key = 'kb.build.requested'
            )
            """)
    boolean existsBuildOutboxEvent(
            @Param("eventId") String eventId,
            @Param("kbVersion") String kbVersion,
            @Param("generation") int generation);

    @Insert("""
            INSERT INTO kb_nodes VALUES (#{node}::uuid, now() + interval '20 seconds')
            ON CONFLICT (node) DO UPDATE SET expires = excluded.expires
            """)
    int heartbeatNode(@Param("node") String node);

    @Select("SELECT version FROM kb_versions WHERE state IN ('READY', 'ACTIVE', 'RETIRED')")
    List<String> listLoadableVersions();

    @Insert("INSERT INTO kb_ready VALUES (#{node}::uuid, #{version}) ON CONFLICT DO NOTHING")
    int markNodeReady(@Param("node") String node, @Param("version") String version);

    @Select("""
            SELECT version, state, completed, total, failures, error, model, created_at
            FROM kb_versions
            JOIN kb_builds USING (version)
            ORDER BY created_at DESC
            LIMIT 100
            """)
    List<Map<String, Object>> listVersionStatuses();

    @Select("SELECT version FROM kb_active_version")
    String findActiveVersion();

    @Select("SELECT version FROM kb_active_version FOR UPDATE")
    String lockActiveVersion();

    @Insert("""
            WITH live AS (SELECT node FROM kb_nodes WHERE expires > now())
            INSERT INTO kb_publications (previous, version, participants)
            SELECT #{previous}, #{version}, ARRAY(SELECT node FROM live)
            WHERE EXISTS (SELECT FROM live)
              AND NOT EXISTS (
                  SELECT node FROM live
                  EXCEPT
                  SELECT node FROM kb_ready WHERE version = #{version}
              )
            """)
    int insertPublicationIfAllReady(
            @Param("previous") String previous, @Param("version") String version);

    @Update("UPDATE kb_versions SET state = 'RETIRED' WHERE version = #{version}")
    int retireVersion(@Param("version") String version);

    @Update("""
            UPDATE kb_versions
            SET state = 'ACTIVE'
            WHERE version = #{version} AND state IN ('READY', 'RETIRED')
            """)
    int activateVersion(@Param("version") String version);

    @Update("UPDATE kb_active_version SET version = #{version}")
    int updateActiveVersion(@Param("version") String version);

    @Select("""
            SELECT doc, 1 - (embedding <=> #{vector}::vector) AS score
            FROM kb_chunks
            WHERE version = #{version}
            ORDER BY score DESC, doc
            LIMIT #{limit}
            """)
    List<VectorHitRow> searchVector(
            @Param("version") String version,
            @Param("vector") String vector,
            @Param("limit") int limit);

    @Insert("""
            INSERT INTO kb_versions (version, manifest, model, dimension, state)
            VALUES (#{version}, #{manifest}, #{model}, 512, 'BUILDING')
            ON CONFLICT DO NOTHING
            """)
    int insertVersionIfAbsent(
            @Param("version") String version,
            @Param("manifest") String manifest,
            @Param("model") String model);

    @Insert("INSERT INTO kb_builds (version, total) VALUES (#{version}, #{total})")
    int insertBuild(@Param("version") String version, @Param("total") int total);

    @Insert("""
            INSERT INTO outbox_events (
                event_id, kb_version, generation, event_type, routing_key, payload, available_at
            )
            VALUES (
                #{eventId}, #{kbVersion}, #{generation}, #{eventType}, #{routingKey},
                #{payload}::jsonb, now() + #{delaySeconds} * interval '1 second'
            )
            """)
    int insertOutboxEvent(
            @Param("eventId") String eventId,
            @Param("kbVersion") String kbVersion,
            @Param("generation") int generation,
            @Param("eventType") String eventType,
            @Param("routingKey") String routingKey,
            @Param("payload") String payload,
            @Param("delaySeconds") int delaySeconds);

    @Select("""
            SELECT manifest
            FROM kb_versions
            WHERE version = #{version} AND model = #{model} AND dimension = 512
            """)
    String findManifest(@Param("version") String version, @Param("model") String model);

    @Select("""
            UPDATE kb_builds
            SET token = NULL, lease_until = NULL, error = 'expired', failures = failures + 1
            WHERE lease_until < clock_timestamp()
            RETURNING version, failures
            """)
    List<ReclaimRow> reclaimExpiredBuilds();

    @Update("""
            UPDATE kb_builds b
            SET token = #{token}::uuid, lease_until = now() + interval '60 seconds'
            FROM kb_versions v
            WHERE b.version = #{version}
              AND v.version = b.version
              AND v.state = 'BUILDING'
              AND b.failures = #{generation}
              AND b.token IS NULL
            """)
    int claimBuild(
            @Param("token") String token,
            @Param("version") String version,
            @Param("generation") int generation);

    @Select("""
            SELECT EXISTS(
                SELECT FROM kb_chunks
                WHERE version = #{version} AND doc = #{doc} AND digest = #{digest}
            )
            """)
    boolean existsChunk(
            @Param("version") String version,
            @Param("doc") String doc,
            @Param("digest") String digest);

    @Update("""
            UPDATE kb_builds
            SET completed = completed + 1, lease_until = clock_timestamp() + interval '60 seconds'
            WHERE version = #{version}
              AND token = #{token}::uuid
              AND lease_until > clock_timestamp()
            """)
    int advanceBuildLease(@Param("version") String version, @Param("token") String token);

    @Insert("""
            INSERT INTO kb_chunks (version, doc, digest, embedding)
            VALUES (#{version}, #{doc}, #{digest}, #{embedding}::vector)
            """)
    int insertChunk(
            @Param("version") String version,
            @Param("doc") String doc,
            @Param("digest") String digest,
            @Param("embedding") String embedding);

    @Update("""
            UPDATE kb_builds
            SET token = NULL, lease_until = NULL, error = NULL
            WHERE version = #{version}
              AND token = #{token}::uuid
              AND completed = total
              AND lease_until > clock_timestamp()
            """)
    int completeBuild(@Param("version") String version, @Param("token") String token);

    @Update("UPDATE kb_versions SET state = #{state} WHERE version = #{version}")
    int updateVersionState(@Param("version") String version, @Param("state") String state);

    @Select("""
            UPDATE kb_builds
            SET failures = failures + 1, error = #{error}, token = NULL, lease_until = NULL
            WHERE version = #{version} AND token = #{token}::uuid
            RETURNING failures
            """)
    List<Integer> failBuild(
            @Param("error") String error,
            @Param("version") String version,
            @Param("token") String token);

    @Select("""
            SELECT doc, digest
            FROM kb_chunks
            WHERE version = #{version} AND vector_dims(embedding) = 512
            """)
    List<ChunkDigestRow> listChunkDigests(@Param("version") String version);
}
