package dev.flashseat.common.error;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/**
 * Turns exceptions into consistent RFC 7807 "Problem Details" JSON responses.
 *
 * <p>Every FlashSeat service returns errors in the same shape:
 * <pre>
 * {
 *   "type":   "https://flashseat.dev/errors/seats-unavailable",
 *   "title":  "Seats unavailable",
 *   "status": 409,
 *   "detail": "Seats A-12, A-13 are no longer available",
 *   "instance": "/api/bookings"
 * }
 * </pre>
 * Spring fills in {@code instance} (the request path) on its own.
 *
 * <p><b>Why extend {@link ResponseEntityExceptionHandler}?</b> Spring MVC throws
 * its own exceptions for client mistakes: malformed JSON, "abc" where a UUID is
 * expected, a missing query parameter, the wrong HTTP method, an unknown URL.
 * The base class already maps each of them to the right 4xx ProblemDetail.
 * Without it, our catch-all {@code Exception} handler below would turn every
 * one of those client mistakes into a misleading 500.
 *
 * <p>Registered automatically in servlet (Spring MVC) services by
 * {@link dev.flashseat.common.autoconfigure.CommonWebAutoConfiguration}.
 */
@RestControllerAdvice
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

    static final String TYPE_BASE = "https://flashseat.dev/errors/";

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    /** Our own business exceptions: the exception already knows its status and type. */
    @ExceptionHandler(FlashSeatException.class)
    public ResponseEntity<ProblemDetail> handleFlashSeat(FlashSeatException ex) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(ex.getStatus(), ex.getMessage());
        problem.setType(URI.create(TYPE_BASE + ex.getType()));
        problem.setTitle(ex.getTitle());
        return ResponseEntity.status(ex.getStatus()).body(problem);
    }

    /**
     * Bean Validation failures on {@code @Valid} request bodies: 400 with a per-field
     * error map. This overrides the base class's version, which reports a 400 but
     * without telling the client WHICH field is wrong.
     */
    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException ex,
            HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        Map<String, String> fieldErrors = new LinkedHashMap<>();
        for (FieldError error : ex.getBindingResult().getFieldErrors()) {
            fieldErrors.putIfAbsent(error.getField(), error.getDefaultMessage());
        }
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST,
                "One or more fields are invalid");
        problem.setType(URI.create(TYPE_BASE + "validation-failed"));
        problem.setTitle("Validation failed");
        problem.setProperty("errors", fieldErrors);
        return ResponseEntity.badRequest().body(problem);
    }

    /**
     * Security exceptions are NOT ours to answer: rethrow them. They travel back
     * up to Spring Security's ExceptionTranslationFilter, which knows the
     * difference that matters: anonymous user → 401 (please log in), logged-in
     * user without permission → 403. Without this method, the catch-all below
     * would swallow them as 500s.
     */
    @ExceptionHandler({AccessDeniedException.class, AuthenticationException.class})
    public void rethrowSecurityException(RuntimeException ex) {
        throw ex;
    }

    /**
     * Two requests changed the same row at the same time, and JPA's {@code @Version}
     * check caught it (e.g. a "cancel" click while a Kafka event updates the same
     * booking). Nothing was overwritten; the client can simply retry. 409, not 500.
     */
    @ExceptionHandler(OptimisticLockingFailureException.class)
    public ResponseEntity<ProblemDetail> handleOptimisticLock(OptimisticLockingFailureException ex) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT,
                "The resource was changed by someone else at the same time. Please retry.");
        problem.setType(URI.create(TYPE_BASE + "concurrent-modification"));
        problem.setTitle("Concurrent modification");
        return ResponseEntity.status(HttpStatus.CONFLICT).body(problem);
    }

    /**
     * Anything unexpected: log the full stack trace on the server, but never
     * send internal details (class names, SQL, stack traces) to the client.
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ProblemDetail> handleUnexpected(Exception ex) {
        log.error("Unhandled exception", ex);
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR,
                "Something went wrong. Please try again later.");
        problem.setType(URI.create(TYPE_BASE + "internal-error"));
        problem.setTitle("Internal server error");
        return ResponseEntity.internalServerError().body(problem);
    }
}
