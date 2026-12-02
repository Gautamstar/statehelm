package dev.statehelm.api.store;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.statehelm.core.api.AslDefinitionCompiler;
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

    public StateMachineStore(JdbcClient jdbc, TransactionTemplate tx, ObjectMapper mapper,
                             AslDefinitionCompiler compiler, ArnSupport arns) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.mapper = mapper;
        this.compiler = compiler;
        this.arns = arns;
    }

    public JsonNode create(JsonNode body) {
        String name = Json.requiredText(body, "name");
        ArnSupport.requireValidName(name);
        String definition = Json.requiredText(body, "definition");
        String roleArn = Json.requiredText(body, "roleArn");
        String type = Optional.ofNullable(Json.optionalText(body, "type")).orElse("STANDARD");
        if (!type.equals("STANDARD") && !type.equals("EXPRESS")) {
            throw AwsStepFunctionsException.validationException("Value '" + type + "' at 'type' failed to satisfy "
                    + "constraint: Member must satisfy enum value set: [STANDARD, EXPRESS]");
        }
        compileOrThrow(definition);
        String arn = arns.stateMachineArn(name);
        try {
            Instant created = tx.execute(s -> insert(arn, name, definition, roleArn, type));
            ObjectNode out = mapper.createObjectNode().put("stateMachineArn", arn);
            Json.putTimestamp(out, "creationDate", created);
            return out;
        } catch (DuplicateKeyException ex) {
            throw AwsStepFunctionsException.stateMachineAlreadyExists("State Machine Already Exists: '" + arn + "'");
        }
    }

    private Instant insert(String arn, String name, String definition, String roleArn, String type) {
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

    public JsonNode list(JsonNode body) {
        int limit = PageToken.pageSize(Json.optionalInt(body, "maxResults"));
        PageToken after = PageToken.decode(Json.optionalText(body, "nextToken"));
        var query = after == null
                ? jdbc.sql("SELECT arn, name, type, created_at FROM state_machines "
                        + "ORDER BY created_at, arn LIMIT :lim")
                : jdbc.sql("SELECT arn, name, type, created_at FROM state_machines "
                        + "WHERE (created_at, arn) > (:ts, :arn) ORDER BY created_at, arn LIMIT :lim")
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

    public JsonNode update(JsonNode body) {
        String arn = Json.requiredText(body, "stateMachineArn");
        arns.requireStateMachineArn(arn);
        find(arn).orElseThrow(() -> doesNotExist(arn));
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

    /** Deletes a state machine; one with execution history is only marked DELETING (rows are RESTRICTed). */
    public JsonNode delete(JsonNode body) {
        String arn = Json.requiredText(body, "stateMachineArn");
        arns.requireStateMachineArn(arn);
        tx.executeWithoutResult(s -> removeOrMark(arn));
        return mapper.createObjectNode();
    }

    private void removeOrMark(String arn) {
        boolean hasExecutions = jdbc.sql("SELECT EXISTS (SELECT 1 FROM executions WHERE state_machine_arn = :arn)")
                .param("arn", arn).query(Boolean.class).single();
        if (hasExecutions) {
            jdbc.sql("UPDATE state_machines SET status = 'DELETING', updated_at = NOW() WHERE arn = :arn")
                    .param("arn", arn).update();
            return;
        }
        jdbc.sql("UPDATE state_machines SET current_revision_id = NULL WHERE arn = :arn").param("arn", arn).update();
        jdbc.sql("DELETE FROM state_machine_revisions WHERE state_machine_arn = :arn").param("arn", arn).update();
        jdbc.sql("DELETE FROM state_machines WHERE arn = :arn").param("arn", arn).update();
    }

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

    public static AwsStepFunctionsException doesNotExist(String arn) {
        return AwsStepFunctionsException.stateMachineDoesNotExist("State Machine Does Not Exist: '" + arn + "'");
    }

    private void compileOrThrow(String definition) {
        if (compiler != null) {
            compiler.compile(definition);
        }
    }
}
