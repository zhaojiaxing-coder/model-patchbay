package com.modelpatchbay.business.evaluation;

import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Service
@Transactional
public class EvaluationClaims {
    private final JdbcTemplate db;
    private final ObjectMapper json;

    public EvaluationClaims(JdbcTemplate db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    record Claim(String token, int number, String runId, String type, JsonNode config) {}

    public Claim claim(String id, String event, int generation) {
        return db.query("""
                UPDATE evaluation_jobs j SET status='RUNNING', claim_no=claim_no+1,
                    claim_token=gen_random_uuid(), lease_until=clock_timestamp()+interval '60 seconds',
                    updated_at=now(), next_attempt_at=NULL
                WHERE job_id=? AND status='QUEUED' AND generation=? AND EXISTS (
                    SELECT FROM outbox_events e WHERE e.event_id=? AND e.job_id=j.job_id
                    AND e.generation=j.generation AND e.event_type='evaluation.requested')
                RETURNING claim_token,claim_no,run_id,job_type,frozen_config
                """, rs -> rs.next() ? new Claim(rs.getString(1),rs.getInt(2),rs.getString(3),
                rs.getString(4),json.readTree(rs.getString(5))) : null, id,generation,event);
    }

    public Claim claimFromEvent(String id, String event, int generation) {
        return claim(id,event,generation);
    }

    private static ResponseStatusException lost() {
        return new ResponseStatusException(HttpStatus.CONFLICT,"claim lost");
    }

    public String renew(String id, String token) {
        return db.query("""
                UPDATE evaluation_jobs SET lease_until=CASE WHEN status='RUNNING'
                    THEN clock_timestamp()+interval '60 seconds' ELSE lease_until END
                WHERE job_id=? AND claim_token::text=? AND lease_until>clock_timestamp()
                RETURNING status
                """, rs -> {
            if (!rs.next()) throw lost();
            return rs.getString(1);
        },id,token);
    }

    record Observation(String conversation, int turn, String action, String session,
                       String request, String trace, List<String> sources, String ticket,
                       String handoff, Long micros, Integer latency, Integer replayMs,
                       String businessTrace, String reason, String expected, Boolean evidenceHit,
                       Integer tickets, String traceStatus) {}

    public void progress(String id, String token, Observation row) {
        if (!"RUNNING".equals(renew(id,token))) throw lost();
        db.update("""
                INSERT INTO evaluation_results(job_id,conversation_id,turn_id,observation)
                VALUES (?,?,?,?::jsonb)
                ON CONFLICT(job_id,conversation_id,turn_id) DO UPDATE
                SET observation=evaluation_results.observation ||
                  jsonb_build_object('replayMs', excluded.observation->'replayMs')
                """,id,row.conversation(),row.turn(),json.writeValueAsString(row));
        db.update("""
                UPDATE evaluation_jobs SET progress=jsonb_build_object('turns',
                    (SELECT count(*) FROM evaluation_results WHERE job_id=?)), updated_at=now()
                WHERE job_id=?
                """,id,id);
    }

    record Summary(String quality_gate, int n_conversations, int n_turns, double accuracy,
                   double turn_accuracy, Map<String,Map<String,Number>> confusion,
                   String provider_mode, Long reserved_micros, Double field_f1,
                   Integer evidence_hits, Integer evidence_support, Integer skipped_turns,
                   int ticket_missed, int ticket_false, int handoff_missed, int handoff_false) {}

    public void complete(String id, String token, Summary report) {
        if (!"RUNNING".equals(renew(id,token))) {
            end(id,"CANCELLED",null,null);
            return;
        }
        if (report == null || report.n_turns() < 1 || report.confusion()==null
                || !Set.of("pass","fail","unavailable").contains(report.quality_gate())) throw lost();
        int inserted = db.update("""
                INSERT INTO evaluation_reports(job_id,schema_version,report)
                SELECT ?,1,?::jsonb || jsonb_build_object('schema_version',1,'run_id',j.run_id,
                    'observations',jsonb_agg(observation ORDER BY conversation_id,turn_id),
                    'cost_complete',count(observation->>'micros')=count(*),
                    'known_micros',sum((observation->>'micros')::bigint),
                    'unknown_turns',count(*)-count(observation->>'micros'),
                    'latency_p95_ms',percentile_disc(0.95) WITHIN GROUP
                        (ORDER BY (observation->>'latency')::integer))
                FROM evaluation_results r JOIN evaluation_jobs j USING(job_id)
                WHERE job_id=? GROUP BY j.run_id HAVING count(*)=?
                """,id,json.writeValueAsString(report),id,report.n_turns());
        if (inserted != 1) throw lost();
        end(id,"SUCCEEDED",null,null);
    }

    private void end(String id, String status, String reason, String request) {
        db.update("""
                UPDATE evaluation_jobs SET status=?,last_error_code=?,request_id=?,
                    lease_until=NULL,claim_token=NULL,next_attempt_at=NULL,updated_at=now()
                WHERE job_id=?
                """,status,reason,request,id);
    }

    public void fail(String id, String token, String code, String request, boolean retryable) {
        String state = renew(id,token);
        if ("CANCEL_REQUESTED".equals(state)) {
            end(id,"CANCELLED",code,request);
        } else if ("reconciliation_required".equals(code)) {
            end(id,"BLOCKED_RECONCILIATION",code,request);
        } else {
            transition(id,code,request,retryable);
        }
    }

    // Caller holds the job row lock. A task retry creates a new event, a relay retry never does.
    private void transition(String id, String code, String request, boolean retryable) {
        int retries = db.queryForObject("SELECT retry_count FROM evaluation_jobs WHERE job_id=?",
                Integer.class,id);
        boolean retry = retryable && retries < 3;
        if (retry) {
            int delay = switch(retries) {case 0 -> 5; case 1 -> 30; default -> 120;};
            db.update("""
                    UPDATE evaluation_jobs SET status='RETRY_WAIT',generation=generation+1,
                    retry_count=retry_count+1,next_attempt_at=now()+? * interval '1 millisecond',
                    claim_token=NULL,lease_until=NULL,last_error_code=?,request_id=?,updated_at=now()
                    WHERE job_id=?
                    """,delay*1000+ThreadLocalRandom.current().nextInt(1000),code,request,id);
        } else {
            end(id,"FAILED",code,request);
        }
        enqueue(id,!retry);
    }

    private void enqueue(String id, boolean dead) {
        String event = UUID.randomUUID().toString();
        db.update("""
                INSERT INTO outbox_events(event_id,job_id,generation,event_type,routing_key,payload,available_at)
                SELECT ?, job_id,generation,?,?,
                  jsonb_build_object('job_id',job_id,'event_id',?::text,'generation',generation,'contract_version',1),
                  coalesce(next_attempt_at,now()) FROM evaluation_jobs WHERE job_id=?
                """,event,dead?"evaluation.failed":"evaluation.requested",
                dead?"evaluation.dead":"evaluation.retry",event,id);
    }

    public void resume(String id, String request) {
        if (db.update("""
                UPDATE evaluation_jobs SET status='QUEUED',generation=generation+1,updated_at=now()
                WHERE job_id=? AND status='BLOCKED_RECONCILIATION' AND request_id=?
                """,id,request)!=1) throw lost();
        enqueue(id,false);
    }

    @Scheduled(fixedDelay=2000)
    @Transactional
    public void reap() {
        var expired = db.queryForList("""
                SELECT job_id,status FROM evaluation_jobs WHERE lease_until<=clock_timestamp()
                ORDER BY lease_until LIMIT 32 FOR UPDATE SKIP LOCKED
                """);
        for (var row : expired) {
            String id = (String) row.get("job_id");
            if ("CANCEL_REQUESTED".equals(row.get("status"))) end(id,"CANCELLED","owner_expired",null);
            else transition(id,"owner_expired",null,true);
        }
    }
}
