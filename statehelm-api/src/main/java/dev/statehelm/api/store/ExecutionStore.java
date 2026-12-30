package dev.statehelm.api.store;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.statehelm.api.ExecutionCommands;
import dev.statehelm.core.error.AwsStepFunctionsException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Postgres reads for executions and history, plus validation for the engine-backed write RPCs. */
public class ExecutionStore {

    private static final Set<String> STATUSES = Set.of("RUNNING", "SUCCEEDED", "FAILED", "TIMED_OUT", "ABORTED");

    private final JdbcClient jdbc;
    private final ObjectMapper mapper;
    private final ArnSupport arns;
    private final StateMachineStore machines;
    private final ExecutionCommands commands;

    public ExecutionStore(JdbcClient jdbc, ObjectMapper mapper, ArnSupport arns, StateMachineStore machines,
                          ExecutionCommands commands) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.arns = arns;
        this.machines = machines;
        this.commands = commands;
    }

    /** StartExecution: starts a standard execution and returns its ARN and start date. */
    public JsonNode start(JsonNode body) {
        ExecutionCommands.StartRequest request = buildStartRequest(body, null);
        ExecutionCommands.Started started = commands.startExecution(request);
        ObjectNode out = mapper.createObjectNode().put("executionArn", started.executionArn());
        Json.putTimestamp(out, "startDate", started.startDate());
        return out;
    }

    /** StartSyncExecution: runs an EXPRESS execution to completion and returns its result. */
    public JsonNode startSync(JsonNode body) {
        ExecutionCommands.StartRequest request = buildStartRequest(body, "EXPRESS");
        ExecutionCommands.SyncResult r = commands.startSyncExecution(request);
        ObjectNode out = mapper.createObjectNode();
        out.put("executionArn", r.executionArn()).put("stateMachineArn", r.stateMachineArn())
                .put("name", r.name()).put("status", r.status()).put("input", r.input());
        Json.putTimestamp(out, "startDate", r.startDate());
        Json.putTimestamp(out, "stopDate", r.stopDate());
        putIfPresent(out, "output", r.output());
        putIfPresent(out, "error", r.error());
        putIfPresent(out, "cause", r.cause());
        return out;
    }

    private ExecutionCommands.StartRequest buildStartRequest(JsonNode body, String requiredType) {
        String smArn = Json.requiredText(body, "stateMachineArn");
        arns.requireStateMachineArn(smArn);
        StateMachineStore.Row sm = machines.find(smArn).orElseThrow(() -> StateMachineStore.doesNotExist(smArn));
        if ("DELETING".equals(sm.status())) {
            throw StateMachineStore.deleting(smArn);
        }
        if (requiredType != null && !sm.type().equals(requiredType)) {
            throw new AwsStepFunctionsException("StateMachineTypeNotSupported", 400,
                    "This operation is not supported by this state machine type");
        }
        String name = Json.optionalText(body, "name");
        if (name == null) {
            name = UUID.randomUUID().toString();
        }
        ArnSupport.requireValidName(name);
        String input = validInput(Json.optionalText(body, "input"));
        String execArn = arns.executionArn(sm.name(), name);
        if (requiredType == null && exists(execArn)) {
            throw AwsStepFunctionsException.executionAlreadyExists("Execution Already Exists: '" + execArn + "'");
        }
        return new ExecutionCommands.StartRequest(smArn, sm.revisionId(), execArn, name, input,
                Json.optionalText(body, "traceHeader"));
    }

    private String validInput(String input) {
        String value = input == null ? "{}" : input;
        try {
            JsonNode parsed = mapper.readTree(value);
            if (parsed == null || parsed.isMissingNode() || !parsed.isObject()) {
                throw invalidInput();
            }
            return value;
        } catch (JsonProcessingException ex) {
            throw invalidInput();
        }
    }

    private AwsStepFunctionsException invalidInput() {
        return new AwsStepFunctionsException("InvalidExecutionInput", 400,
                "Invalid State Machine Execution Input: 'Input is not a valid JSON object'");
    }

    private boolean exists(String execArn) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM executions WHERE arn = :arn)")
                .param("arn", execArn).query(Boolean.class).single();
    }

    /** StopExecution: aborts a running execution; stopping a finished one returns its recorded stop date. */
    public JsonNode stop(JsonNode body) {
        String arn = Json.requiredText(body, "executionArn");
        requireExecution(arn);
        Instant stopDate = commands.stopExecution(arn, Json.optionalText(body, "error"),
                Json.optionalText(body, "cause"));
        ObjectNode out = mapper.createObjectNode();
        Json.putTimestamp(out, "stopDate", stopDate);
        return out;
    }

    /** DescribeExecution: returns the execution row in the AWS response shape. */
    public JsonNode describe(JsonNode body) {
        String arn = Json.requiredText(body, "executionArn");
        arns.requireExecutionArn(arn);
        return jdbc.sql("SELECT arn, state_machine_arn, name, status, input_json::text AS input, "
                        + "output_json::text AS output, error, cause, started_at, stopped_at "
                        + "FROM executions WHERE arn = :arn")
                .param("arn", arn).query((rs, i) -> {
                    ObjectNode n = mapper.createObjectNode();
                    n.put("executionArn", rs.getString("arn")).put("stateMachineArn", rs.getString("state_machine_arn"))
                            .put("name", rs.getString("name")).put("status", rs.getString("status"))
                            .put("input", rs.getString("input"));
                    Json.putTimestamp(n, "startDate", rs.getTimestamp("started_at").toInstant());
                    Timestamp stopped = rs.getTimestamp("stopped_at");
                    Json.putTimestamp(n, "stopDate", stopped == null ? null : stopped.toInstant());
                    putIfPresent(n, "output", rs.getString("output"));
                    putIfPresent(n, "error", rs.getString("error"));
                    putIfPresent(n, "cause", rs.getString("cause"));
                    return (JsonNode) n;
                }).optional().orElseThrow(() -> executionDoesNotExist(arn));
    }

    /** ListExecutions: pages through a state machine's executions, newest first, with an optional status filter. */
    public JsonNode list(JsonNode body) {
        String smArn = Json.requiredText(body, "stateMachineArn");
        arns.requireStateMachineArn(smArn);
        machines.find(smArn).orElseThrow(() -> StateMachineStore.doesNotExist(smArn));
        String status = Json.optionalText(body, "statusFilter");
        if (status != null && !STATUSES.contains(status)) {
            throw AwsStepFunctionsException.validationException("Value '" + status
                    + "' at 'statusFilter' failed to satisfy constraint: Member must satisfy enum value set: "
                    + "[TIMED_OUT, SUCCEEDED, ABORTED, FAILED, RUNNING]");
        }
        int limit = PageToken.pageSize(Json.optionalInt(body, "maxResults"));
        PageToken after = PageToken.decode(Json.optionalText(body, "nextToken"));
        StringBuilder sql = new StringBuilder("SELECT arn, state_machine_arn, name, status, started_at, stopped_at "
                + "FROM executions WHERE state_machine_arn = :sm");
        if (status != null) {
            sql.append(" AND status = :status");
        }
        if (after != null) {
            sql.append(" AND (started_at, arn) < (:ts, :after)");
        }
        sql.append(" ORDER BY started_at DESC, arn DESC LIMIT :lim");
        var spec = jdbc.sql(sql.toString()).param("sm", smArn).param("lim", limit + 1);
        if (status != null) {
            spec = spec.param("status", status);
        }
        if (after != null) {
            spec = spec.param("ts", Timestamp.from(after.timestamp())).param("after", after.arn());
        }
        List<ObjectNode> rows = new ArrayList<>();
        List<Instant> starts = new ArrayList<>();
        spec.query(rs -> {
            ObjectNode n = mapper.createObjectNode();
            n.put("executionArn", rs.getString("arn")).put("stateMachineArn", rs.getString("state_machine_arn"))
                    .put("name", rs.getString("name")).put("status", rs.getString("status"));
            Instant start = rs.getTimestamp("started_at").toInstant();
            Json.putTimestamp(n, "startDate", start);
            Timestamp stopped = rs.getTimestamp("stopped_at");
            Json.putTimestamp(n, "stopDate", stopped == null ? null : stopped.toInstant());
            rows.add(n);
            starts.add(start);
        });
        ObjectNode out = mapper.createObjectNode();
        ArrayNode arr = out.putArray("executions");
        rows.stream().limit(limit).forEach(arr::add);
        if (rows.size() > limit) {
            out.put("nextToken", new PageToken(starts.get(limit - 1),
                    rows.get(limit - 1).get("executionArn").asText()).encode());
        }
        return out;
    }

    /** GetExecutionHistory: pages through the execution's event log in id order (or reverse). */
    public JsonNode history(JsonNode body) {
        String arn = Json.requiredText(body, "executionArn");
        requireExecution(arn);
        boolean reverse = body.path("reverseOrder").asBoolean(false);
        int limit = PageToken.pageSize(Json.optionalInt(body, "maxResults"));
        String token = Json.optionalText(body, "nextToken");
        int cursor = parseEventCursor(token);
        String sql = "SELECT event_id, previous_event_id, type, details_json::text AS details, timestamp "
                + "FROM execution_events WHERE execution_arn = :arn"
                + (token == null ? "" : reverse ? " AND event_id < :cur" : " AND event_id > :cur")
                + " ORDER BY event_id " + (reverse ? "DESC" : "ASC") + " LIMIT :lim";
        var spec = jdbc.sql(sql).param("arn", arn).param("lim", limit + 1);
        if (token != null) {
            spec = spec.param("cur", cursor);
        }
        List<ObjectNode> events = spec.query((rs, i) -> eventNode(rs.getInt("event_id"),
                rs.getInt("previous_event_id"), rs.getString("type"), rs.getString("details"),
                rs.getTimestamp("timestamp").toInstant())).list();
        ObjectNode out = mapper.createObjectNode();
        ArrayNode arr = out.putArray("events");
        events.stream().limit(limit).forEach(arr::add);
        if (events.size() > limit) {
            out.put("nextToken", "e" + events.get(limit - 1).get("id").asInt());
        }
        return out;
    }

    /** Returns whether an execution with this ARN exists (no ARN format check). */
    public boolean executionExists(String arn) {
        return exists(arn);
    }

    /**
     * Returns up to {@code limit} history events with {@code event_id > afterEventId} in ascending order, shaped
     * like the entries of GetExecutionHistory plus a top-level {@code stateName}. AWS failure events do not name the
     * state, and the Studio needs it to mark the right node when branches run in parallel.
     */
    public List<ObjectNode> eventsAfter(String arn, int afterEventId, int limit) {
        return jdbc.sql("SELECT event_id, previous_event_id, type, details_json::text AS details, "
                        + "details_json->>'name' AS state_name, timestamp "
                        + "FROM execution_events WHERE execution_arn = :arn AND event_id > :cur "
                        + "ORDER BY event_id ASC LIMIT :lim")
                .param("arn", arn).param("cur", afterEventId).param("lim", limit)
                .query((rs, i) -> {
                    ObjectNode n = eventNode(rs.getInt("event_id"), rs.getInt("previous_event_id"),
                            rs.getString("type"), rs.getString("details"), rs.getTimestamp("timestamp").toInstant());
                    putIfPresent(n, "stateName", rs.getString("state_name"));
                    return n;
                }).list();
    }

    /** Returns {@code {status, output?, error?, cause?}} for an execution, or empty when it does not exist. */
    public Optional<ObjectNode> outcome(String arn) {
        return jdbc.sql("SELECT status, output_json::text AS output, error, cause FROM executions WHERE arn = :arn")
                .param("arn", arn).query((rs, i) -> {
                    ObjectNode n = mapper.createObjectNode().put("status", rs.getString("status"));
                    putIfPresent(n, "output", rs.getString("output"));
                    putIfPresent(n, "error", rs.getString("error"));
                    putIfPresent(n, "cause", rs.getString("cause"));
                    return n;
                }).optional();
    }

    private int parseEventCursor(String token) {
        if (token == null) {
            return 0;
        }
        try {
            if (!token.startsWith("e")) {
                throw new NumberFormatException();
            }
            return Integer.parseInt(token.substring(1));
        } catch (NumberFormatException ex) {
            throw AwsStepFunctionsException.invalidToken("Invalid Token: 'Invalid token'");
        }
    }

    private ObjectNode eventNode(int id, int previous, String type, String details, Instant ts) {
        ObjectNode n = mapper.createObjectNode();
        n.put("id", id).put("previousEventId", previous).put("type", HistoryEventShape.type(type));
        Json.putTimestamp(n, "timestamp", ts);
        try {
            HistoryEventShape.putDetails(n, type, mapper.readTree(details));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Corrupt event details for event " + id, ex);
        }
        return n;
    }

    /** SendTaskSuccess: completes a waiting task; rejects output that is not valid JSON. */
    public JsonNode sendTaskSuccess(JsonNode body) {
        String token = requireToken(body);
        String output = Json.requiredText(body, "output");
        try {
            mapper.readTree(output);
        } catch (JsonProcessingException ex) {
            throw AwsStepFunctionsException.validationException("Invalid Output: 'Output is not valid JSON'");
        }
        commands.sendTaskSuccess(token, output);
        return mapper.createObjectNode();
    }

    /** SendTaskFailure: fails a waiting task so its Retry and Catch rules apply. */
    public JsonNode sendTaskFailure(JsonNode body) {
        String token = requireToken(body);
        commands.sendTaskFailure(token, Json.optionalText(body, "error"), Json.optionalText(body, "cause"));
        return mapper.createObjectNode();
    }

    /** SendTaskHeartbeat: extends the heartbeat deadline of a waiting task. */
    public JsonNode sendTaskHeartbeat(JsonNode body) {
        commands.sendTaskHeartbeat(requireToken(body));
        return mapper.createObjectNode();
    }

    private String requireToken(JsonNode body) {
        String token = Json.requiredText(body, "taskToken");
        if (token.length() > 1024) {
            throw AwsStepFunctionsException.invalidToken("Invalid Token: 'Token is too long'");
        }
        return token;
    }

    private void requireExecution(String arn) {
        arns.requireExecutionArn(arn);
        if (!exists(arn)) {
            throw executionDoesNotExist(arn);
        }
    }

    private static AwsStepFunctionsException executionDoesNotExist(String arn) {
        return AwsStepFunctionsException.executionDoesNotExist("Execution Does Not Exist: '" + arn + "'");
    }

    private static void putIfPresent(ObjectNode node, String field, String value) {
        if (value != null) {
            node.put(field, value);
        }
    }
}
