package com.videotrace.parse;

import java.util.Map;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestControllerAdvice(assignableTypes = {ParseController.class, ParseBenchmarkController.class})
class ParseErrors {
    @ExceptionHandler(TaskStore.AdmissionLimited.class)
    ResponseEntity<Map<String, String>> limited(TaskStore.AdmissionLimited error) {
        long seconds = Math.max(1, (error.waitMillis + 999) / 1000);
        return ResponseEntity.status(429).header(HttpHeaders.RETRY_AFTER, Long.toString(seconds))
                .body(Map.of("message", error.getMessage()));
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Map<String, String>> protocol(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode()).body(Map.of("message", error.getReason()));
    }
}
