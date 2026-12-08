package md.routebridge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;

@Component
final class Db {
    final ObjectMapper json;
    private final JdbcClient jdbc;
    private final TransactionTemplate transactions;

    Db(ObjectMapper json, JdbcClient jdbc, TransactionTemplate transactions) {
        this.json = json;
        this.jdbc = jdbc;
        this.transactions = transactions;
    }

    int run(String sql, Object... values) {
        return jdbc.sql(sql).params(values).update();
    }

    Map<String, Object> one(String sql, Object... values) {
        return org.springframework.dao.support.DataAccessUtils.optionalResult(rows(sql, values))
            .orElseThrow(() -> Problem.missing("RESOURCE_NOT_FOUND"));
    }

    List<Map<String, Object>> rows(String sql, Object... values) {
        return jdbc.sql(sql).params(values).query().listOfRows();
    }

    Optional<Map<String, Object>> optional(String sql, Object... values) {
        return org.springframework.dao.support.DataAccessUtils.optionalResult(rows(sql, values));
    }

    <T> T tx(Supplier<T> action) {
        return transactions.execute(status -> action.get());
    }

    <T> T snapshot(Supplier<T> action) {
        var transaction=new TransactionTemplate(transactions.getTransactionManager());
        transaction.setReadOnly(true);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        return transaction.execute(status -> action.get());
    }

    <T> T independent(Supplier<T> action) {
        var transaction=new TransactionTemplate(transactions.getTransactionManager());
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return transaction.execute(status -> action.get());
    }

    <T> T locked(UUID tenant, Supplier<T> action) {
        return tx(() -> {
            rows("select pg_advisory_xact_lock(hashtextextended(cast(? as text), 0))", tenant);
            return action.get();
        });
    }

    void tryLocked(UUID tenant, Runnable action) {
        tx(() -> {
            var lock=one("select pg_try_advisory_xact_lock(hashtextextended(cast(? as text), 0)) acquired",tenant);
            if (Boolean.TRUE.equals(lock.get("acquired"))) action.run();
            return null;
        });
    }

    String write(Object value) {
        try { return json.writeValueAsString(value); }
        catch (Exception error) { throw new IllegalStateException("JSON_ENCODE", error); }
    }

    JsonNode read(Object value) {
        if (value == null) return json.nullNode();
        try { return json.readTree(value.toString()); }
        catch (Exception error) { throw new IllegalStateException("JSON_DECODE", error); }
    }

    JsonNode tree(Object value) { return json.valueToTree(value); }

    String hash(JsonNode node) { return sha(write(canonical(node))); }

    private JsonNode canonical(JsonNode input) {
        if (input.isObject()) {
            var fields = new TreeMap<String, JsonNode>();
            input.fields().forEachRemaining(field -> fields.put(field.getKey(), field.getValue()));
            ObjectNode result = json.createObjectNode();
            fields.forEach((key, value) -> result.set(key, canonical(value)));
            return result;
        }
        if (input.isArray()) {
            ArrayNode result = json.createArrayNode();
            input.forEach(value -> result.add(canonical(value)));
            return result;
        }
        return input;
    }

    static String sha(String value) { return sha(value.getBytes(StandardCharsets.UTF_8)); }

    static String sha(byte[] value) {
        return HexFormat.of().formatHex(sha256Digest().digest(value));
    }

    static MessageDigest sha256Digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException error) { throw new IllegalStateException(error); }
    }

    static Instant instant(Object value) {
        return switch (value) {
            case Timestamp timestamp -> timestamp.toInstant();
            case java.time.OffsetDateTime timestamp -> timestamp.toInstant();
            case Instant timestamp -> timestamp;
            default -> Instant.parse(value.toString());
        };
    }

    void audit(UUID tenant, UUID actor, String action, UUID target, Object details) {
        run("""
            insert into audit_log(tenant_id,id,actor_id,action,target_id,details,created_at)
            values (?,?,?,?,?,cast(? as jsonb),clock_timestamp())
            """, tenant, UUID.randomUUID(), actor, action, target, write(details));
    }
}
