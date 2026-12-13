package com.modelpatchbay.business.evaluation;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/internal/evaluations")
class WorkerController {
    private final EvaluationClaims claims;
    private final JdbcTemplate db;
    private final String secret;

    WorkerController(EvaluationClaims claims, JdbcTemplate db, @Value("${EVAL_WORKER_TOKEN:}") String secret) {
        this.claims=claims;
        this.db=db;
        this.secret=secret;
    }

    @ModelAttribute
    void authorize(@RequestHeader(value="X-Worker-Token",defaultValue="") String token) {
        if (secret.isBlank() || !MessageDigest.isEqual(secret.getBytes(StandardCharsets.UTF_8),
                token.getBytes(StandardCharsets.UTF_8))) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
    }

    record Event(String event_id, int generation) {}
    record Update(String token, EvaluationClaims.Observation observation, EvaluationClaims.Summary report,
                  String error, String request, Boolean retryable) {}

    @PostMapping("/{id}/claim")
    Map<String,Object> claim(@PathVariable String id,@RequestBody Event event) {
        var result = claims.claim(id,event.event_id(),event.generation());
        return result == null ? Map.of("claimed",false) : Map.of("claimed",true,"job",result);
    }

    @PostMapping("/{id}/{operation:heartbeat|progress|complete|fail|resume}")
    Map<String,String> update(@PathVariable String id,@PathVariable String operation,@RequestBody Update body) {
        switch (operation) {
            case "heartbeat" -> { return Map.of("status",claims.renew(id,body.token())); }
            case "progress" -> claims.progress(id,body.token(),body.observation());
            case "complete" -> claims.complete(id,body.token(),body.report());
            case "resume" -> claims.resume(id,body.request());
            case "fail" -> {
                if (body.error()==null || !body.error().matches("[a-zA-Z0-9_]{1,80}"))
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
                claims.fail(id,body.token(),body.error(),body.request(),Boolean.TRUE.equals(body.retryable()));
            }
            default -> throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return Map.of("status","recorded");
    }

    @GetMapping("/suspended")
    List<Map<String,Object>> suspended() {
        return db.queryForList("""
                SELECT event_id,job_id,last_error,suspended_at FROM outbox_events
                WHERE suspended_at IS NOT NULL ORDER BY suspended_at LIMIT 100
                """);
    }

    @PostMapping("/suspended/{event}/retry")
    void retry(@PathVariable String event) {
        if (db.update("""
                UPDATE outbox_events SET suspended_at=NULL,available_at=now(),publish_attempts=0,
                last_error='manual_retry' WHERE event_id=? AND suspended_at IS NOT NULL
                """,event)!=1) throw new ResponseStatusException(HttpStatus.CONFLICT);
    }
}
