package com.modelpatchbay.business.evaluation;

import com.modelpatchbay.business.evaluation.contract.EvaluationContract.CreateEvaluationRequest;
import com.modelpatchbay.business.evaluation.contract.EvaluationContract.EvaluationView;
import com.modelpatchbay.business.shared.web.ApiResponse;

import jakarta.validation.Valid;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/evaluations")
public class EvaluationController {
    private final EvaluationService service;

    public EvaluationController(EvaluationService service) {
        this.service = service;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    public ApiResponse<EvaluationView> submit(@Valid @RequestBody CreateEvaluationRequest request) {
        return ApiResponse.ok(service.submit(request));
    }

    @GetMapping
    public ApiResponse<java.util.List<EvaluationView>> recent() {
        return ApiResponse.ok(service.recent());
    }

    @GetMapping("/{jobId}")
    public ApiResponse<EvaluationView> get(@PathVariable String jobId) {
        return ApiResponse.ok(service.get(jobId));
    }

    @GetMapping("/{jobId}/report")
    public ApiResponse<Map<String, Object>> report(@PathVariable String jobId) {
        return ApiResponse.ok(service.report(jobId));
    }

    @PostMapping("/{jobId}/cancel")
    public ApiResponse<EvaluationView> cancel(@PathVariable String jobId) {
        return ApiResponse.ok(service.cancel(jobId));
    }
}
