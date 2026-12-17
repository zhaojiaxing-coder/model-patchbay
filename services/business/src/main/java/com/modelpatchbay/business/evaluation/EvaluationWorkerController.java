package com.modelpatchbay.business.evaluation;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;

import lombok.AllArgsConstructor;
import lombok.ToString;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@RestController
@io.swagger.v3.oas.annotations.tags.Tag(name = "worker-controller")
@RequestMapping("/internal/evaluations")
class EvaluationWorkerController {
    private final EvaluationLeaseService leases;
    private final String secret;

    EvaluationWorkerController(
            EvaluationLeaseService leases, @Value("${EVAL_WORKER_TOKEN:}") String secret) {
        this.leases = leases;
        this.secret = secret;
    }

    @ModelAttribute
    void authorize(@RequestHeader(value = "X-Worker-Token", defaultValue = "") String token) {
        if (secret.isBlank()
                || !MessageDigest.isEqual(
                        secret.getBytes(StandardCharsets.UTF_8),
                        token.getBytes(StandardCharsets.UTF_8)))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
    }

    @lombok.Value
    @AllArgsConstructor(onConstructor_ = @JsonCreator)
    static class Event {
        @JsonProperty("event_id")
        String eventId;

        int generation;
    }

    @lombok.Value
    @AllArgsConstructor(onConstructor_ = @JsonCreator)
    @ToString(exclude = "token")
    static class Update {
        String token;
        EvaluationLeaseService.Observation observation;
        EvaluationLeaseService.Summary report;
        String error;
        String request;
        Boolean retryable;
    }

    private enum Operation {
        HEARTBEAT,
        PROGRESS,
        COMPLETE,
        RESUME,
        FAIL
    }

    @PostMapping("/{id}/claim")
    Map<String, Object> claim(@PathVariable String id, @RequestBody Event event) {
        var result = leases.claim(id, event.getEventId(), event.getGeneration());
        return result == null ? Map.of("claimed", false) : Map.of("claimed", true, "job", result);
    }

    @PostMapping("/{id}/{operation:heartbeat|progress|complete|fail|resume}")
    Map<String, String> update(
            @PathVariable String id, @PathVariable String operation, @RequestBody Update body) {
        switch (Operation.valueOf(operation.toUpperCase(Locale.ROOT))) {
            case HEARTBEAT -> {
                return Map.of("status", leases.renew(id, body.getToken()));
            }
            case PROGRESS -> leases.progress(id, body.getToken(), body.getObservation());
            case COMPLETE -> leases.complete(id, body.getToken(), body.getReport());
            case RESUME -> leases.resume(id, body.getRequest());
            case FAIL -> {
                if (body.getError() == null || !body.getError().matches("[a-zA-Z0-9_]{1,80}"))
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
                leases.fail(
                        id,
                        body.getToken(),
                        body.getError(),
                        body.getRequest(),
                        Boolean.TRUE.equals(body.getRetryable()));
            }
        }
        return Map.of("status", "recorded");
    }

    @GetMapping("/suspended")
    List<Map<String, Object>> suspended() {
        return leases.suspended();
    }

    @PostMapping("/suspended/{event}/retry")
    void retry(@PathVariable String event) {
        leases.retry(event);
    }
}
