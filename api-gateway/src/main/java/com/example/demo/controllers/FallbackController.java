package com.example.demo.controllers;

import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.time.Instant;

// When the circuit breaker trips (or a timeout is reached), the gateway intercepts the crash and reroutes the user to a local fallback path "forward:/fallback" instead of throwing an ugly 500 Internal Service Error.
@RestController
public class FallbackController {

    private static final URI FALLBACK_URI = URI.create("/fallback");

    @RequestMapping("/fallback")
    public ResponseEntity<ProblemDetail> serviceFallback(HttpServletRequest request) {
        Object forwardedUri = request.getAttribute(RequestDispatcher.FORWARD_REQUEST_URI);
        if (!(forwardedUri instanceof String path) || path.isBlank()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
        }

        // RFC 9457 Standard ProblemDetail (strongly-typed error contract)
        var problem = ProblemDetail.forStatusAndDetail(
                HttpStatus.SERVICE_UNAVAILABLE,
                "The AI generation service is experiencing heavy traffic and is temporarily unavailable. Please retry shortly."
        );
        problem.setTitle("Service Unavailable");
        problem.setInstance(safeUri(path));
        problem.setProperty("timestamp", Instant.now());
        problem.setProperty("retryAfterSeconds", 20);

        // Return a graceful 503 so the frontend knows to display a "Try again later" UI
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header("Retry-After", "20")
                .body(problem);
    }

    private static URI safeUri(String rawPath) {
        try {
            return URI.create(rawPath);
        } catch (IllegalArgumentException ex) {
            return FALLBACK_URI;
        }
    }
}