package dev.statehelm.api.store;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.statehelm.core.api.AslDefinitionCompiler;
import dev.statehelm.core.error.AslValidationException;
import dev.statehelm.core.error.AwsStepFunctionsException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/** Postgres persistence and request handling for the five state machine RPCs. */
public class StateMachineStore {

    /** A state machine row as read from {@code state_machines}. */
    public record Row(String arn, String name, String definition, String roleArn, String type, String status,
                      UUID revisionId, Instant createdAt, Instant updatedAt) {
    }

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final ObjectMapper mapper;
    private final AslDefinitionCompiler compiler;
    private final ArnSupport arns;
    private final TagStore tags;

    public StateMachineStore(JdbcClient jdbc, TransactionTemplate tx, ObjectMapper mapper,
                             AslDefinitionCompiler compiler, ArnSupport arns) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.mapper = mapper;
        this.compiler = compiler;
        this.arns = arns;
        this.tags = new TagStore(jdbc, tx, mapper, arns);
    }

    /** The tag operations for the machines in this store. */
    public TagStore tags() {
        return tags;
    }

    /** CreateStateMachine: validates the definition and stores the machine with its first revision. */
    public JsonNode create(JsonNode body) {
        String name = Json.requiredText(body, "name");
        ArnSupport.requireValidName(name);
        String definition = Json.requiredText(body, "definition");
        String roleArn = Json.requiredText(body, "roleArn");
        String type = Optional.ofNullable(Json.optionalText(body, "type")).orElse("STANDARD");
        requireType(type);
        compileOrThrow(definition);
        tags.validate(body.get("tags"));
        String arn = arns.stateMachineArn(name);
        try {
            Instant created = tx.execute(s -> {
                Instant at = insert(arn, name, definition, roleArn, type);
                tags.insertForNewMachine(arn, body.get("tags"));
                return at;
            });
            ObjectNode out = mapper.createObjectNode().put("stateMachineArn", arn);
            Json.putTimestamp(out, "creationDate", created);
            return out;
        } catch (DuplicateKeyException ex) {
            throw AwsStepFunctionsException.stateMachineAlreadyExists("State Machine Already Exists: '" + arn + "'");
        }
    }

    private static void requireType(String type) {
        if (type != null && !type.equals("STANDARD") && !type.equals("EXPRESS")) {
            throw AwsStepFunctionsException.validationException("Value '" + type + "' at 'type' failed to satisfy "
                    + "constraint: Member must satisfy enum value set: [STANDARD, EXPRESS]");
        }
    }

    private Instant insert(String arn, String name, String definition, String roleArn, String type) {
        Optional<String> existingStatus = jdbc.sql("SELECT status FROM state_machines WHERE arn = :arn FOR UPDATE")
                .param("arn", arn).query(String.class).optional();
        if (existingStatus.isPresent()) {
            if ("DELETING".equals(existingStatus.get())) {
                if (hasRunningExecutions(arn)) {
                    throw deleting(arn);
                }
                purgeLocked(arn);
            } else {
                throw AwsStepFunctionsException.stateMachineAlreadyExists(
                        "State Machine Already Exists: '" + arn + "'");
            }
        }
        Timestamp now = jdbc.sql("""
                INSERT INTO state_machines (arn, name, definition_json, role_arn, type)
                VALUES (:arn, :name, :def::jsonb, :role, :type) RETURNING created_at
                """).param("arn", arn).param("name", name).param("def", definition).param("role", roleArn)
                .param("type", type).query(Timestamp.class).single();
        UUID revision = newRevision(arn, definition);
        jdbc.sql("UPDATE state_machines SET current_revision_id = :rev WHERE arn = :arn")
                .param("rev", revision).param("arn", arn).update();
        return now.toInstant();
    }

    private UUID newRevision(String arn, String definition) {
        return jdbc.sql("""
                INSERT INTO state_machine_revisions (state_machine_arn, definition_json)
                VALUES (:arn, :def::jsonb) RETURNING revision_id
                """).param("arn", arn).param("def", definition).query(UUID.class).single();
    }

    /** DescribeStateMachine: returns the current revision of the machine. */
    public JsonNode describe(JsonNode body) {
        String arn = Json.requiredText(body, "stateMachineArn");
        arns.requireStateMachineArn(arn);
        Row row = find(arn).orElseThrow(() -> doesNotExist(arn));
        ObjectNode out = mapper.createObjectNode();
        out.put("stateMachineArn", row.arn()).put("name", row.name()).put("status", row.status())
                .put("definition", row.definition()).put("roleArn", row.roleArn()).put("type", row.type());
        Json.putTimestamp(out, "creationDate", row.createdAt());
        out.put("revisionId", String.valueOf(row.revisionId()));
        return out;
    }

    /** ListStateMachines: pages through machines ordered by creation time. */
    public JsonNode list(JsonNode body) {
        int limit = PageToken.pageSize(Json.optionalInt(body, "maxResults"));
        PageToken after = PageToken.decode(Json.optionalText(body, "nextToken"));
        var query = after == null
                ? jdbc.sql("SELECT arn, name, type, created_at FROM state_machines "
                        + "WHERE status = 'ACTIVE' ORDER BY created_at, arn LIMIT :lim")
                : jdbc.sql("SELECT arn, name, type, created_at FROM state_machines "
                        + "WHERE status = 'ACTIVE' AND (created_at, arn) > (:ts, :arn) "
                        + "ORDER BY created_at, arn LIMIT :lim")
                        .param("ts", Timestamp.from(after.timestamp())).param("arn", after.arn());
        List<ObjectNode> items = query.param("lim", limit + 1).query((rs, i) -> {
            ObjectNode n = mapper.createObjectNode();
            n.put("stateMachineArn", rs.getString("arn")).put("name", rs.getString("name"))
                    .put("type", rs.getString("type"));
            n.put("creationDate", rs.getTimestamp("created_at").toInstant().toEpochMilli() / 1000.0);
            return n;
        }).list();
        ObjectNode out = mapper.createObjectNode();
        ArrayNode arr = out.putArray("stateMachines");
        items.stream().limit(limit).forEach(arr::add);
        if (items.size() > limit) {
            ObjectNode last = items.get(limit - 1);
            out.put("nextToken", nextToken(last.get("stateMachineArn").asText()));
        }
        return out;
    }

    /** Builds a token from the exact stored timestamp of the last returned row (microsecond precision). */
    private String nextToken(String lastArn) {
        Timestamp ts = jdbc.sql("SELECT created_at FROM state_machines WHERE arn = :arn")
                .param("arn", lastArn).query(Timestamp.class).single();
        return new PageToken(ts.toInstant(), lastArn).encode();
    }

    /**
     * ValidateStateMachineDefinition: runs the same ASL validation as CreateStateMachine without storing
     * anything. Returns {@code OK} with no diagnostics, or {@code FAIL} with one ERROR diagnostic per problem.
     * The {@code type} field is checked against STANDARD and EXPRESS only, because the validator does not
     * apply different rules per type.
     */
    public JsonNode validateDefinition(JsonNode body) {
        String definition = Json.requiredText(body, "definition");
        requireType(Json.optionalText(body, "type"));
        ObjectNode out = mapper.createObjectNode();
        ArrayNode diagnostics = out.putArray("diagnostics");
        try {
            compileOrThrow(definition);
            out.put("result", "OK");
        } catch (AslValidationException ex) {
            out.put("result", "FAIL");
            int max = body.hasNonNull("maxResults") && body.get("maxResults").asInt() > 0
                    ? body.get("maxResults").asInt() : 100;
            ex.getErrors().stream().limit(max).forEach(m -> diagnostics.add(diagnostic(m)));
            out.put("truncated", ex.getErrors().size() > max);
        }
        return out;
    }

    private ObjectNode diagnostic(String message) {
        String code = message.startsWith("Invalid JSON") ? "INVALID_JSON_DESCRIPTION" : "SCHEMA_VALIDATION_FAILED";
        return mapper.createObjectNode().put("severity", "ERROR").put("code", code).put("message", message);
    }

    /**
     * ListStateMachineVersions: Statehelm does not publish numbered versions (revisions are internal), so an
     * existing machine always has an empty version list.
     */
    public JsonNode listVersions(JsonNode body) {
        String arn = Json.requiredText(body, "stateMachineArn");
        arns.requireStateMachineArn(arn);
        find(arn).orElseThrow(() -> doesNotExist(arn));
        ObjectNode out = mapper.createObjectNode();
        out.putArray("stateMachineVersions");
        return out;
    }

    /** UpdateStateMachine: stores a new revision; running executions keep the revision they started with. */
    public JsonNode update(JsonNode body) {
        String arn = Json.requiredText(body, "stateMachineArn");
        arns.requireStateMachineArn(arn);
        Row existing = find(arn).orElseThrow(() -> doesNotExist(arn));
        if ("DELETING".equals(existing.status())) {
            throw deleting(arn);
        }
        String definition = Json.optionalText(body, "definition");
        String roleArn = Json.optionalText(body, "roleArn");
        if (definition == null && roleArn == null) {
            throw AwsStepFunctionsException.validationException(
                    "Either the definition, the role ARN, the LoggingConfiguration, or the TracingConfiguration "
                            + "must be specified");
        }
        if (definition != null) {
            compileOrThrow(definition);
        }
        Instant updated = tx.execute(s -> applyUpdate(arn, definition, roleArn));
        ObjectNode out = mapper.createObjectNode();
        Json.putTimestamp(out, "updateDate", updated);
        return out;
    }

    private Instant applyUpdate(String arn, String definition, String roleArn) {
        String status = jdbc.sql("SELECT status FROM state_machines WHERE arn = :arn FOR UPDATE")
                .param("arn", arn).query(String.class).optional()
                .orElseThrow(() -> doesNotExist(arn));
        if ("DELETING".equals(status)) {
            throw deleting(arn);
        }
        if (definition != null) {
            UUID revision = newRevision(arn, definition);
            jdbc.sql("UPDATE state_machines SET definition_json = :def::jsonb, current_revision_id = :rev "
                    + "WHERE arn = :arn").param("def", definition).param("rev", revision).param("arn", arn).update();
        }
        if (roleArn != null) {
            jdbc.sql("UPDATE state_machines SET role_arn = :role WHERE arn = :arn")
                    .param("role", roleArn).param("arn", arn).update();
        }
        return jdbc.sql("UPDATE state_machines SET updated_at = NOW() WHERE arn = :arn RETURNING updated_at")
                .param("arn", arn).query(Timestamp.class).single().toInstant();
    }

    /**
     * Deletes a state machine. Marks it {@code DELETING} first, then opportunistically purges it
     * (and any other eligible {@code DELETING} machines) once no {@code RUNNING} executions remain.
     */
    public JsonNode delete(JsonNode body) {
        String arn = Json.requiredText(body, "stateMachineArn");
        arns.requireStateMachineArn(arn);
        tx.executeWithoutResult(s -> markDeleting(arn));
        tryPurge(arn);
        purgeDeleting();
        return mapper.createObjectNode();
    }

    private void markDeleting(String arn) {
        jdbc.sql("UPDATE state_machines SET status = 'DELETING', updated_at = NOW() WHERE arn = :arn")
                .param("arn", arn).update();
    }

    /** Opportunistically purges a single {@code DELETING} state machine if it has no {@code RUNNING} executions. */
    public boolean tryPurge(String arn) {
        Boolean purged = tx.execute(s -> {
            Optional<String> locked = jdbc.sql("""
                    SELECT sm.arn
                    FROM state_machines sm
                    WHERE sm.arn = :arn
                      AND sm.status = 'DELETING'
                      AND NOT EXISTS (
                          SELECT 1 FROM executions e
                          WHERE e.state_machine_arn = sm.arn AND e.status = 'RUNNING'
                      )
                    FOR UPDATE OF sm SKIP LOCKED
                    """).param("arn", arn).query(String.class).optional();
            if (locked.isEmpty() || hasRunningExecutions(arn)) {
                return false;
            }
            purgeLocked(arn);
            return true;
        });
        return Boolean.TRUE.equals(purged);
    }

    /**
     * Purges up to one batch of {@code DELETING} state machines that have no {@code RUNNING} executions,
     * using {@code FOR UPDATE SKIP LOCKED} so concurrent replicas do not block each other.
     */
    public int purgeDeleting() {
        Integer purged = tx.execute(s -> {
            List<String> arnsToPurge = jdbc.sql("""
                    SELECT sm.arn
                    FROM state_machines sm
                    WHERE sm.status = 'DELETING'
                      AND NOT EXISTS (
                          SELECT 1 FROM executions e
                          WHERE e.state_machine_arn = sm.arn AND e.status = 'RUNNING'
                      )
                    ORDER BY sm.updated_at, sm.arn
                    LIMIT 100
                    FOR UPDATE OF sm SKIP LOCKED
                    """).query(String.class).list();
            int count = 0;
            for (String arn : arnsToPurge) {
                if (!hasRunningExecutions(arn)) {
                    purgeLocked(arn);
                    count++;
                }
            }
            return count;
        });
        return purged == null ? 0 : purged;
    }

    private boolean hasRunningExecutions(String arn) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM executions WHERE state_machine_arn = :arn AND status = 'RUNNING')")
                .param("arn", arn).query(Boolean.class).single();
    }

    /** Deletes executions (cascading events, jobs, barriers, tokens), revisions, and the state machine row. */
    private void purgeLocked(String arn) {
        jdbc.sql("DELETE FROM executions WHERE state_machine_arn = :arn").param("arn", arn).update();
        jdbc.sql("UPDATE state_machines SET current_revision_id = NULL WHERE arn = :arn").param("arn", arn).update();
        jdbc.sql("DELETE FROM state_machine_revisions WHERE state_machine_arn = :arn").param("arn", arn).update();
        jdbc.sql("DELETE FROM state_machines WHERE arn = :arn").param("arn", arn).update();
    }

    /** Reads the machine with the given ARN, including machines that are being deleted. */
    public Optional<Row> find(String arn) {
        return jdbc.sql("SELECT arn, name, definition_json::text AS def, role_arn, type, status, "
                        + "current_revision_id, created_at, updated_at FROM state_machines WHERE arn = :arn")
                .param("arn", arn)
                .query((rs, i) -> new Row(rs.getString("arn"), rs.getString("name"), rs.getString("def"),
                        rs.getString("role_arn"), rs.getString("type"), rs.getString("status"),
                        rs.getObject("current_revision_id", UUID.class), rs.getTimestamp("created_at").toInstant(),
                        rs.getTimestamp("updated_at").toInstant()))
                .optional();
    }

    /** The AWS error for an unknown state machine ARN. */
    public static AwsStepFunctionsException doesNotExist(String arn) {
        return AwsStepFunctionsException.stateMachineDoesNotExist("State Machine Does Not Exist: '" + arn + "'");
    }

    /** The AWS error for a state machine whose deletion is in progress. */
    public static AwsStepFunctionsException deleting(String arn) {
        return new AwsStepFunctionsException("StateMachineDeleting", 400,
                "The specified state machine is being deleted: '" + arn + "'");
    }

    private void compileOrThrow(String definition) {
        if (compiler != null) {
            compiler.compile(definition);
        }
    }
}
