package com.modelpatchbay.business.evaluation;

import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import com.modelpatchbay.business.shared.web.ApiResponse;

@RestController
class ReplayKnowledge {
    private final JdbcTemplate db;
    private final boolean enabled;
    private final boolean hybrid;

    ReplayKnowledge(JdbcTemplate db, @Value("${KB_ENABLED:false}") boolean enabled,
                    @Value("${KB_HYBRID:false}") boolean hybrid) {
        this.db = db;
        this.enabled = enabled;
        this.hybrid = hybrid;
    }

    @GetMapping("/api/evaluations/replay-input")
    ApiResponse<Map<String, Object>> current() {
        return ApiResponse.ok(snapshot());
    }

    // One statement sees a consistent pointer and publication even across a rollback.
    Map<String, Object> snapshot() {
        if (!enabled) return Map.of("mode", "bundled", "version", "", "publication", 0L);
        return db.queryForObject("""
                SELECT version, coalesce((SELECT max(id) FROM kb_publications), 0) AS publication
                FROM kb_active_version
                """, (rs, i) -> {
            String version = rs.getString("version");
            String mode = version == null ? "bundled" : hybrid ? "hybrid" : "lucene";
            return Map.of("mode", mode, "version", version == null ? "" : version,
                    "publication", rs.getLong("publication"));
        });
    }
}
