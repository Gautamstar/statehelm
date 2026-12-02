package dev.statehelm.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.statehelm.asl.AslCompiler;
import dev.statehelm.core.asl.AslContext;
import dev.statehelm.core.asl.AslState;
import dev.statehelm.core.asl.MapState;
import dev.statehelm.core.asl.ParallelState;
import dev.statehelm.core.asl.StateMachineDefinition;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Loads step jobs with their execution and compiled definition, and inserts new step jobs. */
final class StepRepository {

    private static final String LOAD_SQL = """
            SELECT j.id, j.execution_arn, j.branch_id, j.barrier_id, j.branch_index, j.state_name,
                   j.input_json::text AS input_json, j.retry_state::text AS retry_state,
                   j.context_json::text AS context_json, j.status, j.attempt,
                   e.name AS exec_name, e.input_json::text AS exec_input, e.started_at, e.state_machine_arn,
                   e.revision_id, sm.name AS sm_name, sm.role_arn
            FROM step_jobs j
            JOIN executions e ON e.arn = j.execution_arn
            JOIN state_machines sm ON sm.arn = e.state_machine_arn
            WHERE j.id = :id
            """;

    private final JdbcClient jdbc;
    private final AslCompiler compiler = new AslCompiler();
    private final ConcurrentHashMap<UUID, StateMachineDefinition> definitions = new ConcurrentHashMap<>();

    StepRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Loads a step job. When {@code expectedAttempt} is not null and the row is no longer IN_FLIGHT at
     * that attempt (the lease was lost and the step reaped or re-claimed), returns empty so the caller drops the stale work.
     */
    Optional<StepContext> load(UUID jobId, Integer expectedAttempt) {
        Optional<Row> found = jdbc.sql(LOAD_SQL).param("id", jobId).query((rs, n) -> new Row(
                rs.getObject("id", UUID.class),
                rs.getString("execution_arn"),
                rs.getString("branch_id"),
                rs.getObject("barrier_id", UUID.class),
                (Integer) rs.getObject("branch_index"),
                rs.getString("state_name"),
                rs.getString("input_json"),
                rs.getString("retry_state"),
                rs.getString("context_json"),
                rs.getString("status"),
                rs.getInt("attempt"),
                rs.getString("exec_name"),
                rs.getString("exec_input"),
                rs.getTimestamp("started_at").toInstant(),
                rs.getString("state_machine_arn"),
                rs.getObject("revision_id", UUID.class),
                rs.getString("sm_name"),
                rs.getString("role_arn"))).optional();
        if (found.isEmpty() || (expectedAttempt != null
                && (found.get().attempt() != expectedAttempt || !"IN_FLIGHT".equals(found.get().status())))) {
            return Optional.empty();
        }
        return Optional.of(build(found.get()));
    }

    private StepContext build(Row r) {
        ObjectNode retryState = Json.parseObject(r.retryState());
        ObjectNode contextJson = Json.parseObject(r.contextJson());
        StateMachineDefinition def = branchDefinition(rootDefinition(r.revisionId()), contextJson.path("path"));
        AslState state = def.requireState(r.stateName());
        AslContext ctx = AslContext.initial(
                        r.executionArn(),
                        r.execName(),
                        Json.parse(r.execInput()),
                        r.roleArn(),
                        r.startedAt(),
                        r.stateMachineArn(),
                        r.smName(),
                        r.stateName())
                .withState(r.stateName(), enteredAt(retryState))
                .withRetryCount(retryState.path("retryCount").asInt(0));
        JsonNode item = contextJson.get("mapItem");
        if (item != null) {
            ctx = ctx.withMapItem(item.path("index").asInt(), item.get("value"));
        }
        return new StepContext(r.id(), r.executionArn(), r.branchId(), r.barrierId(), r.branchIndex(), r.stateName(),
                Json.parse(r.inputJson()), retryState, contextJson, r.status(), r.attempt(), state, ctx);
    }

    private record Row(UUID id, String executionArn, String branchId, UUID barrierId, Integer branchIndex,
            String stateName, String inputJson, String retryState, String contextJson, String status, int attempt,
            String execName, String execInput, Instant startedAt, String stateMachineArn, UUID revisionId,
            String smName, String roleArn) {}

    private static Instant enteredAt(ObjectNode retryState) {
        String s = retryState.path("enteredAt").asText(null);
        return s == null ? Instant.now() : Instant.parse(s);
    }

    private StateMachineDefinition rootDefinition(UUID revisionId) {
        StateMachineDefinition cached = definitions.get(revisionId);
        if (cached != null) {
            return cached;
        }
        String json = jdbc.sql("SELECT definition_json::text FROM state_machine_revisions WHERE revision_id = :r")
                .param("r", revisionId)
                .query(String.class)
                .single();
        return definitions.computeIfAbsent(revisionId, k -> compiler.compile(json));
    }

    /** Walks the {@code path} entries ({@code {state, branch}}) from the root to the branch definition. */
    private static StateMachineDefinition branchDefinition(StateMachineDefinition root, JsonNode path) {
        StateMachineDefinition def = root;
        for (JsonNode step : path) {
            AslState s = def.requireState(step.path("state").asText());
            def = switch (s) {
                case ParallelState p -> p.branches().get(step.path("branch").asInt());
                case MapState m -> m.iterator();
                default -> throw new IllegalStateException("State " + s.name() + " has no branches");
            };
        }
        return def;
    }

    /** Returns the {@code StartAt} state of a revision's definition. */
    String startState(UUID revisionId) {
        return rootDefinition(revisionId).startAt();
    }

    /** Inserts a PENDING step job on the same branch as {@code from}. */
    void insertNext(StepContext from, String stateName, JsonNode input) {
        insertJob(from.executionArn(), from.branchId(), from.barrierId(), from.branchIndex(), stateName, input,
                from.contextJson(), "PENDING", "{}");
    }

    /** Inserts one step job row. */
    void insertJob(String executionArn, String branchId, UUID barrierId, Integer branchIndex, String stateName,
            JsonNode input, ObjectNode contextJson, String status, String retryStateJson) {
        jdbc.sql("""
                        INSERT INTO step_jobs (execution_arn, branch_id, barrier_id, branch_index, state_name,
                                               input_json, context_json, status, retry_state)
                        VALUES (:a, :bid, :b, :bi, :s, CAST(:i AS jsonb), CAST(:c AS jsonb), :st, CAST(:rs AS jsonb))
                        """)
                .param("a", executionArn)
                .param("bid", branchId)
                .param("b", barrierId)
                .param("bi", branchIndex)
                .param("s", stateName)
                .param("i", Json.write(input))
                .param("c", Json.write(contextJson))
                .param("st", status)
                .param("rs", retryStateJson)
                .update();
    }

    /** Pushes the lease of an in-flight step out by {@code extra}, for long task invocations. */
    void extendLease(UUID jobId, int attempt, Duration extra) {
        jdbc.sql("""
                        UPDATE step_jobs
                        SET lease_until = GREATEST(lease_until, NOW() + make_interval(secs => :s))
                        WHERE id = :id AND status = 'IN_FLIGHT' AND attempt = :att
                        """)
                .param("s", (double) extra.toSeconds())
                .param("id", jobId)
                .param("att", attempt)
                .update();
    }
}
