package com.modelpatchbay.business.faq;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.modelpatchbay.business.shared.web.ApiResponse;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import lombok.AllArgsConstructor;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

@RestController
@ConditionalOnProperty(name = "KB_ENABLED", havingValue = "true")
class KnowledgeController {
    private final PublishedKnowledgeIndex index;
    private final KnowledgeIndexBuilder builder;
    private final String secret;

    KnowledgeController(
            PublishedKnowledgeIndex index,
            KnowledgeIndexBuilder builder,
            @Value("${KB_ADMIN_TOKEN:}") String secret) {
        this.index = index;
        this.builder = builder;
        this.secret = secret;
    }

    private void authorize(String token) {
        if (secret.isBlank()
                || !MessageDigest.isEqual(
                        secret.getBytes(StandardCharsets.UTF_8),
                        token.getBytes(StandardCharsets.UTF_8)))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
    }

    @lombok.Value
    @AllArgsConstructor(onConstructor_ = @JsonCreator)
    static class Query {
        @NotBlank
        @Size(max = 512)
        String text;
    }

    @lombok.Value
    @AllArgsConstructor(onConstructor_ = @JsonCreator)
    static class Publication {
        @NotBlank String version;
        String previous;
    }

    @PostMapping("/api/knowledge/compare")
    ApiResponse<PublishedKnowledgeIndex.Comparison> compare(@Valid @RequestBody Query query) {
        return ApiResponse.ok(index.compare(query.getText()));
    }

    @GetMapping("/api/knowledge")
    ApiResponse<?> status() {
        return ApiResponse.ok(
                Map.of("versions", index.status(), "active", Objects.toString(index.active(), "")));
    }

    @PostMapping("/internal/knowledge/build/{source}")
    @ResponseStatus(HttpStatus.ACCEPTED)
    ApiResponse<String> build(
            @RequestHeader("X-KB-Token") String token, @PathVariable String source) {
        authorize(token);
        return ApiResponse.ok(builder.submit(source));
    }

    @PostMapping("/internal/knowledge/activate")
    ApiResponse<String> activate(
            @RequestHeader("X-KB-Token") String token,
            @Valid @RequestBody Publication publication) {
        authorize(token);
        index.activate(publication.getVersion(), publication.getPrevious());
        return ApiResponse.ok(publication.getVersion());
    }
}
