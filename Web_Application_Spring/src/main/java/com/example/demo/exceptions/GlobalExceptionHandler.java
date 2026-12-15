package com.example.demo.exceptions;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.net.URI;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

// [@RestControllerAdvice] 
/*
    - annotation tells Spring to act as a bodyguard for all your controllers.
    - if a user sends a malformed request this intercepts failures globally and transforms them into clean, predictable error payloads.
    - keeps internal code structures secure and APIs easier for frontend to consume.
*/
// Now it ONLY watches your controllers, leaving Swagger to work in peace!
@RestControllerAdvice(basePackages = "com.example.demo.controllers")
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

     // Handle Validation Errors for @Valid annotated functions (400 Bad Request)
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ProblemDetail> handleValidationExceptions(
            MethodArgumentNotValidException ex,
            HttpServletRequest request) {
        // Extract all the specific field errors into a list
        Map<String, String> fieldErrors = new LinkedHashMap<>();
        ex.getBindingResult().getFieldErrors().forEach(error ->
                fieldErrors.put(error.getField(), error.getDefaultMessage()));

        ProblemDetail problem = baseProblem(
                HttpStatus.BAD_REQUEST, "Validation Failed",
                "One or more request fields failed validation.", request);
        problem.setProperty("invalid_fields", fieldErrors); // Shows the user exactly which fields they messed up!
        return ResponseEntity.badRequest().body(problem);
    }

    @ExceptionHandler({
            HttpMessageNotReadableException.class,
            MethodArgumentTypeMismatchException.class,
            MissingServletRequestParameterException.class,
            ConstraintViolationException.class,
            IllegalArgumentException.class
    })
    public ResponseEntity<ProblemDetail> handleBadRequest(Exception ex, HttpServletRequest request) {
        String safeDetail = (ex instanceof IllegalArgumentException)
                ? ex.getMessage()
                : "Malformed request payload or invalid parameter.";
        ProblemDetail problem = baseProblem(HttpStatus.BAD_REQUEST, "Bad Request", safeDetail, request);
        return ResponseEntity.badRequest().body(problem);
    }

    // 1. Handle 404 Errors Cleanly
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ProblemDetail> handleNotFound(NoResourceFoundException ex, HttpServletRequest request) {
        ProblemDetail problem = baseProblem(
                HttpStatus.NOT_FOUND, "Resource Not Found",
                "The requested endpoint does not exist.", request);
        
        // Returns an error in a clean readable JSON, so the frontend knows what failed.
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(problem);
    }

    @ExceptionHandler({CallNotPermittedException.class, DataAccessException.class})
    public ResponseEntity<ProblemDetail> handleDatabaseUnavailable(Exception ex, HttpServletRequest request) {
        log.error("Database or circuit-breaker failure on '{}'", request.getRequestURI(), ex);
        ProblemDetail problem = baseProblem(
                HttpStatus.SERVICE_UNAVAILABLE, "Service Unavailable",
                "Vector persistence layer is temporarily unavailable. Please retry shortly.", request);
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header("Retry-After", "5")
                .body(problem);
    }

    // 2. Handle Everything Else (500 Internal Server Error fallback)
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ProblemDetail> handleGenericException(Exception ex, HttpServletRequest request) {
        // Log full exception internally; never leak raw SQL/JDBC/class messages to callers
        log.error("Unhandled exception on '{}'", request.getRequestURI(), ex);
        ProblemDetail problem = baseProblem(
                HttpStatus.INTERNAL_SERVER_ERROR, "Internal Server Error",
                "An unexpected internal error occurred.", request);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(problem);
    }

    private static ProblemDetail baseProblem(
            HttpStatus status,
            String title,
            String detail,
            HttpServletRequest request) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setTitle(title);
        problem.setInstance(safeUri(request.getRequestURI()));
        problem.setProperty("timestamp", Instant.now().toString());
        return problem;
    }

    private static URI safeUri(String rawPath) {
        try {
            return URI.create(rawPath);
        } catch (IllegalArgumentException e) {
            return URI.create("/api/vectors");
        }
    }

    // 4. Handle Direct Microservice Ingress Violations (403 Forbidden)
    // @ExceptionHandler(org.springframework.security.access.AccessDeniedException.class)
    // public ResponseEntity<Map<String, Object>> handleAccessDenied(org.springframework.security.access.AccessDeniedException ex) {
    //     Map<String, Object> errorDetails = new HashMap<>();
    //     errorDetails.put("timestamp", LocalDateTime.now().toString());
    //     errorDetails.put("status", HttpStatus.FORBIDDEN.value());
    //     errorDetails.put("error", "Forbidden");
    //     errorDetails.put("message", ex.getMessage());

    //     return new ResponseEntity<>(errorDetails, HttpStatus.FORBIDDEN);
    // }
}