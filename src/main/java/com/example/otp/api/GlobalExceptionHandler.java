package com.example.otp.api;

import com.example.otp.domain.OtpException;
import java.net.URI;
import java.util.Locale;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

@RestControllerAdvice
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(OtpException.class)
    ResponseEntity<ProblemDetail> otp(OtpException e) {
        HttpStatus status = switch (e.code()) {
            case INVALID_IDENTIFIER, CHANNEL_UNAVAILABLE, INVALID, EXPIRED -> HttpStatus.BAD_REQUEST;
            case COOLDOWN, RATE_LIMITED, TOO_MANY_ATTEMPTS -> HttpStatus.TOO_MANY_REQUESTS;
            case LOCKED -> HttpStatus.LOCKED;
            case REQUEST_IN_PROGRESS -> HttpStatus.CONFLICT;
        };
        ProblemDetail problem = problem(status, e.code().name(), e.code().message());
        var response = ResponseEntity.status(status);
        Long retry = e.retryAfterSeconds();
        if (retry != null) {
            response.header(HttpHeaders.RETRY_AFTER, Long.toString(retry));
            problem.setProperty("retryAfterSeconds", retry);
        }
        if (e.attemptsRemaining() != null) {
            problem.setProperty("attemptsRemaining", e.attemptsRemaining());
        }
        return response.body(problem);
    }

    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<ProblemDetail> redisDown(DataAccessException e) {
        log.error("Redis operation failed: {}", e.getClass().getSimpleName());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header(HttpHeaders.RETRY_AFTER, "5")
                .body(problem(HttpStatus.SERVICE_UNAVAILABLE, "STORE_UNAVAILABLE", "Please retry shortly"));
    }

    @Override
    protected @Nullable ResponseEntity<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException e,
            HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        ProblemDetail problem = problem(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Request validation failed");
        // Field names only: rejected values may contain an OTP or PII.
        problem.setProperty("fields", e.getBindingResult().getFieldErrors().stream()
                .map(f -> f.getField()).distinct().sorted().toList());
        return ResponseEntity.badRequest().body(problem);
    }

    private static ProblemDetail problem(HttpStatus status, String code, String detail) {
        ProblemDetail p = ProblemDetail.forStatusAndDetail(status, detail);
        p.setType(URI.create("urn:otp:error:" + code.toLowerCase(Locale.ROOT)));
        p.setProperty("code", code);
        return p;
    }
}
