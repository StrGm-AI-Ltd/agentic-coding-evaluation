package com.strgmai.ace.service.service;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.NoSuchElementException;

import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.http.HttpStatus.INTERNAL_SERVER_ERROR;
import static org.springframework.http.HttpStatus.NOT_FOUND;

/** One error shape for the whole API: {"detail": "..."} — the shape the hand-rolled 404s in
 *  BenchController already return (and the one FastAPI's HTTPException produces in the Python
 *  service), now covering the exceptions that used to fall through to Spring Boot's default 500
 *  body for what are really 400/404/409 errors.
 *
 *  {"refused": ...} on a 200 deliberately stays as it is: a refusal is the comparison's own verdict
 *  ("these runs are not comparable"), a successful answer to the question asked, not an error. */
@RestControllerAdvice
public class ApiExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    /** a bad request body/parameter: RunSpec validation, unknown template, k out of range, a run id
     *  already queued, a results dir already on disk (JobQueue.enqueue) */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> badRequest(final IllegalArgumentException e) {
        return body(BAD_REQUEST, e);
    }

    /** the row is not there: JobQueue.setPriority, and JdbcTemplate's own empty-result failure from
     *  queryForMap on a missing job/experiment */
    @ExceptionHandler({NoSuchElementException.class, org.springframework.dao.EmptyResultDataAccessException.class})
    public ResponseEntity<Map<String, Object>> notFound(final Exception e) {
        return body(NOT_FOUND, e);
    }

    /** the row exists but is in the wrong state: cancelling a terminal job, requeueing a running one,
     *  requeueing over an existing results dir */
    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Map<String, Object>> conflict(final IllegalStateException e) {
        return body(CONFLICT, e);
    }

    /** Found live: a long-lived SSE stream (/events) whose underlying response dies mid-stream -
     *  the client disconnected, or the whole service process was killed/restarted while the
     *  connection was open - surfaces here as this exception, with the response already unusable.
     *  Letting it fall through to serverError() below used to throw a SECOND exception: Spring has
     *  no HttpMessageConverter for a Map body against a Content-Type already committed to
     *  "text/event-stream", so the error handler itself failed (HttpMessageNotWritableException),
     *  masking the real, benign cause in a WARN from Spring's own resolver. Nothing to recover or
     *  report back over a connection that is already gone - just acknowledge at DEBUG and write no
     *  body at all. */
    @ExceptionHandler(AsyncRequestNotUsableException.class)
    public void sseConnectionGone(
            final AsyncRequestNotUsableException e,
            final HttpServletRequest req
    ) {
        log.debug("SSE connection no longer usable on {} {}: {}", req.getMethod(), req.getRequestURI(), e.toString());
    }

    /** anything else: an unexpected server-side failure. Same {"detail": ...} shape as every other
     *  error - never Spring's default whitebox 500 body - and always logged with the request it
     *  came from, so an unhandled exception is never silently invisible to the operator. Unlike the
     *  three handlers above (whose messages are deliberately user-facing), the client gets a generic
     *  message here rather than the raw exception (#86): full detail is already in the log line just
     *  above, and an uncaught exception's own message could otherwise leak internal detail (class
     *  names, paths, SQL) to any API caller - now that ACE's target audience is any local-model
     *  tinkerer, not only a single-machine setup that's never reverse-proxied. */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> serverError(
            final Exception e,
            final HttpServletRequest req
    ) {
        log.error("unhandled exception on {} {}", req.getMethod(), req.getRequestURI(), e);
        return ResponseEntity.status(INTERNAL_SERVER_ERROR).body(Map.of("detail", "internal error; see the server log for detail"));
    }

    private static ResponseEntity<Map<String, Object>> body(
            final HttpStatus status,
            final Exception e
    ) {
        final Map<String, Object> out = new LinkedHashMap<>();
        out.put("detail", e.getMessage() == null ? e.toString() : e.getMessage());
        return ResponseEntity.status(status).body(out);
    }
}
