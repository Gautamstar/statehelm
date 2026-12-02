package dev.statehelm.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.statehelm.core.asl.AslContext;
import dev.statehelm.core.asl.AslState;
import java.util.UUID;

/**
 * Everything needed to interpret one step job: the job row, the execution and the state it runs.
 *
 * @param status status the job row had when loaded; transitions guard on it
 * @param attempt attempt number when loaded; transitions guard on it
 * @param aslContext the {@code $$} context object for this state
 */
record StepContext(
        UUID jobId,
        String executionArn,
        String branchId,
        UUID barrierId,
        Integer branchIndex,
        String stateName,
        JsonNode input,
        ObjectNode retryState,
        ObjectNode contextJson,
        String status,
        int attempt,
        AslState state,
        AslContext aslContext) {}
