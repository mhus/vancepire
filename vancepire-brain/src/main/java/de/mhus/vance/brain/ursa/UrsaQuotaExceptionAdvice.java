package de.mhus.vance.brain.ursa;

import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Translates {@link UrsaQuotaExceededException} into HTTP 409 for every endpoint that saves a scheduler, event
 * or hook. 409 because the request is fine and conflicts only with the tenant's current state — the same call
 * succeeds once another config is disabled or the limit is raised.
 */
@RestControllerAdvice
@Slf4j
public class UrsaQuotaExceptionAdvice {

    @ExceptionHandler(UrsaQuotaExceededException.class)
    public ResponseEntity<Body> onQuotaExceeded(UrsaQuotaExceededException ex) {
        log.trace("ursa quota exceeded: {}", ex.getMessage());
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(new Body("ursa_quota_exceeded", ex.getMessage(), ex.kind().label(), ex.active(), ex.limit()));
    }

    public record Body(String error, String message, String kind, int active, int limit) {}
}
