package com.modelpatchbay.business.faq;

import com.modelpatchbay.business.shared.web.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@ConditionalOnProperty(name="KB_ENABLED",havingValue="true")
class KnowledgeController {
    private final Knowledge kb;
    private final String secret;

    KnowledgeController(Knowledge kb,@Value("${KB_ADMIN_TOKEN:}") String secret) {
        this.kb=kb;
        this.secret=secret;
    }

    private void authorize(String token) {
        if (secret.isBlank() || !MessageDigest.isEqual(secret.getBytes(StandardCharsets.UTF_8),
                token.getBytes(StandardCharsets.UTF_8))) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
    }

    record Query(@NotBlank @Size(max=512) String text) {}
    record Publication(@NotBlank String version,String previous) {}

    @PostMapping("/api/knowledge/compare")
    ApiResponse<Knowledge.Comparison> compare(@Valid @RequestBody Query q) {
        return ApiResponse.ok(kb.compare(q.text()));
    }

    @GetMapping("/api/knowledge")
    ApiResponse<?> status() {
        return ApiResponse.ok(Map.of("versions",kb.status(),"active",Objects.toString(kb.active(),"")));
    }

    @PostMapping("/internal/knowledge/build/{source}")
    @ResponseStatus(HttpStatus.ACCEPTED)
    ApiResponse<String> build(@RequestHeader("X-KB-Token") String token,@PathVariable String source) {
        authorize(token);
        return ApiResponse.ok(kb.submit(source));
    }

    @PostMapping("/internal/knowledge/activate")
    ApiResponse<String> activate(@RequestHeader("X-KB-Token") String token,@Valid @RequestBody Publication p) {
        authorize(token);
        kb.activate(p.version(),p.previous());
        return ApiResponse.ok(p.version());
    }
}
