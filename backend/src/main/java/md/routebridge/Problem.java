package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.time.*;
import java.util.Map;
import java.util.UUID;

class Problem extends RuntimeException {
    final int status;
    final Map<String, ?> details;
    Problem(int status, String code, Map<String, ?> details) {
        super(code);
        this.status = status;
        this.details = details;
    }
    static Problem bad(String code) { return new Problem(400, code, Map.of()); }
    static Problem conflict(String code) { return new Problem(409, code, Map.of()); }
    static Problem missing(String code) { return new Problem(404, code, Map.of()); }
    static Problem denied() { return new Problem(403, "FORBIDDEN", Map.of()); }
    static Problem unavailable(String code) { return new Problem(503, code, Map.of()); }

    static String text(JsonNode body, String key, int max) {
        JsonNode value = body.path(key);
        if (!value.isTextual() || value.asText().isBlank() || value.asText().strip().length() > max)
            throw bad("INVALID_" + key.toUpperCase(java.util.Locale.ROOT));
        return value.asText().strip();
    }
    static String nullable(JsonNode body, String key, int max) {
        JsonNode value = body.path(key);
        if (value.isNull() || value.isMissingNode() || (value.isTextual() && value.asText().isBlank())) return null;
        return text(body, key, max);
    }
    static long integer(JsonNode body, String key, long min, long max) {
        JsonNode value = body.path(key);
        if (!value.isIntegralNumber() || !value.canConvertToLong()
            || value.asLong() < min || value.asLong() > max)
            throw bad("INVALID_" + key.toUpperCase(java.util.Locale.ROOT));
        return value.asLong();
    }
    static UUID id(JsonNode body, String key) { return uuid(text(body, key, 36)); }
    static UUID uuid(String value) {
        try { return UUID.fromString(value); }
        catch (IllegalArgumentException error) { throw bad("INVALID_ID"); }
    }
    static LocalDate date(String value) {
        try { 
            LocalDate result = LocalDate.parse(value);
            if (result.getYear() < 2000 || result.getYear() > 2100) throw bad("INVALID_DATE");
            return result;
        } catch (DateTimeException error) { throw bad("INVALID_DATE"); }
    }
    static LocalTime time(String value) {
        try { return LocalTime.parse(value); }
        catch (DateTimeException error) { throw bad("INVALID_TIME"); }
    }
    static Instant at(LocalDate day, LocalTime time, ZoneId zone) {
        var local = day.atTime(time);
        var offsets = zone.getRules().getValidOffsets(local);
        if (offsets.size() != 1) throw bad("AMBIGUOUS_OR_MISSING_LOCAL_TIME");
        return local.toInstant(offsets.getFirst());
    }
}

@RestControllerAdvice
class Errors {
    @ExceptionHandler(Problem.class)
    ResponseEntity<?> handle(Problem error, HttpServletRequest request) {
        return error(error.status, error.getMessage(), error.details, request);
    }
    @ExceptionHandler(DataIntegrityViolationException.class)
    ResponseEntity<?> integrity(HttpServletRequest request) {
        return error(409, "DATA_CONFLICT", Map.of(), request);
    }
    @ExceptionHandler({org.springframework.http.converter.HttpMessageNotReadableException.class,
        org.springframework.web.bind.ServletRequestBindingException.class,
        org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class})
    ResponseEntity<?> invalid(HttpServletRequest request) {
        return error(400, "INVALID_REQUEST", Map.of(), request);
    }
    @ExceptionHandler(org.springframework.web.multipart.MaxUploadSizeExceededException.class)
    ResponseEntity<?> large(HttpServletRequest request) {
        return error(413, "UPLOAD_TOO_LARGE", Map.of(), request);
    }
    @ExceptionHandler(Exception.class)
    ResponseEntity<?> unexpected(Exception exception, HttpServletRequest request) {
        org.slf4j.LoggerFactory.getLogger(Errors.class).error("Unexpected request failure request_id={} type={}",
            request.getAttribute("requestId"),exception.getClass().getSimpleName());
        return error(500,"INTERNAL_ERROR",Map.of(),request);
    }
    private ResponseEntity<?> error(int status, String code, Map<String, ?> details, HttpServletRequest request) {
        var response=ResponseEntity.status(status);
        if (status==429 && details.get("retry_after") instanceof Number seconds)
            response.header(HttpHeaders.RETRY_AFTER,seconds.toString());
        return response.body(Map.of("code", code, "message", code,
            "details", details, "request_id", request.getAttribute("requestId")));
    }
}
