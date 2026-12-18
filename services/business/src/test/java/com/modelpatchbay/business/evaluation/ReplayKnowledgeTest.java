package com.modelpatchbay.business.evaluation;

import static org.assertj.core.api.Assertions.assertThat;

import com.modelpatchbay.business.evaluation.persistence.EvaluationMapper;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(properties = {"spring.datasource.url=${BUSINESS_TEST_DB_URL}"})
@EnabledIfEnvironmentVariable(named = "BUSINESS_TEST_DB_URL", matches = "jdbc:postgresql:.+")
@Transactional
class ReplayKnowledgeTest {
    @Autowired JdbcTemplate db;
    @Autowired EvaluationMapper evalMapper;

    // Plan §7.1. Publishing then rolling back must invalidate an in-flight replay.
    @Test void rollbackChangesPublicationIdentityEvenWhenContentMatches() {
        var identity = new ReplayKnowledge(evalMapper, true, true);
        String version = UUID.randomUUID().toString();
        db.update("INSERT INTO kb_versions(version,manifest,model,dimension,state) VALUES(?, '[]', 'test',512,'ACTIVE')", version);
        db.update("UPDATE kb_active_version SET version=?", version);
        Map<String, Object> before = identity.snapshot();
        assertThat(before).containsEntry("version", version).containsEntry("mode", "hybrid");
        db.update("INSERT INTO kb_publications(version,participants) VALUES(?,ARRAY[]::uuid[])", version);
        assertThat(identity.snapshot()).isNotEqualTo(before).containsEntry("version", version);
        assertThat(new ReplayKnowledge(evalMapper,true,false).snapshot()).containsEntry("mode","lucene");
        assertThat(new ReplayKnowledge(evalMapper,false,false).snapshot()).containsEntry("mode","bundled");
    }
}
