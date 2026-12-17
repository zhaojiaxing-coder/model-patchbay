package com.modelpatchbay.business.web;

import com.modelpatchbay.business.gateway.GatewayException;
import com.modelpatchbay.business.shared.BusinessException;
import com.modelpatchbay.business.shared.ErrorCode;
import com.modelpatchbay.business.shared.web.ApiResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiResponse<Void>> handleValidation(
            MethodArgumentNotValidException exception) {
        String message =
                exception.getBindingResult().getFieldErrors().stream()
                        .findFirst()
                        .map(error -> error.getField() + ": " + error.getDefaultMessage())
                        .orElse("invalid request");
        return ResponseEntity.badRequest()
                .body(ApiResponse.error(ErrorCode.VALIDATION_ERROR.name(), message));
    }

    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<ApiResponse<Void>> handleBusiness(BusinessException exception) {
        return ResponseEntity.status(exception.getStatus())
                .body(ApiResponse.error(exception.getCode(), exception.getMessage()));
    }

    @ExceptionHandler(DuplicateKeyException.class)
    public ResponseEntity<ApiResponse<Void>> handleDuplicate(DuplicateKeyException exception) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(ApiResponse.error(ErrorCode.DUPLICATE_REQUEST.name(), "duplicate request"));
    }

    @ExceptionHandler(GatewayException.class)
    public ResponseEntity<ApiResponse<Void>> handleGateway(GatewayException exception) {
        if (GatewayException.RECONCILIATION_REQUIRED.equals(exception.getCode())) {
            return ResponseEntity.status(409)
                    .header(GatewayException.REQUEST_ID_HEADER, exception.getRequestId())
                    .body(ApiResponse.error(exception.getCode(), exception.getMessage()));
        }
        if (exception.isPaymentCard()) {
            var response = ResponseEntity.status(422);
            if (exception.getRequestId() != null) {
                response.header(GatewayException.REQUEST_ID_HEADER, exception.getRequestId());
            }
            return response.body(ApiResponse.error(exception.getCode(), exception.getMessage()));
        }
        HttpStatus status =
                switch (exception.getStatusCode()) {
                    case 400 -> HttpStatus.BAD_REQUEST;
                    case 402 -> HttpStatus.PAYMENT_REQUIRED;
                    case 409 -> HttpStatus.CONFLICT;
                    case 404 -> HttpStatus.NOT_FOUND;
                    case 504 -> HttpStatus.GATEWAY_TIMEOUT;
                    default -> HttpStatus.BAD_GATEWAY;
                };
        return ResponseEntity.status(status)
                .body(ApiResponse.error(exception.getCode(), exception.getMessage()));
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<ApiResponse<Void>> handleStatus(ResponseStatusException exception) {
        HttpStatus status = HttpStatus.valueOf(exception.getStatusCode().value());
        String code =
                status == HttpStatus.CONFLICT
                        ? "CONFLICT"
                        : status == HttpStatus.NOT_FOUND ? "NOT_FOUND" : "REQUEST_ERROR";
        return ResponseEntity.status(status).body(ApiResponse.error(code, exception.getReason()));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Void>> handleUnexpected(Exception exception) {
        log.error("unhandled business error", exception);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(ApiResponse.error(ErrorCode.INTERNAL_ERROR.name(), "unexpected error"));
    }
}
