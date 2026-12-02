package dev.statehelm.api;

import java.time.Instant;
import java.util.UUID;

/**
 * Write-side port for execution lifecycle and task token callbacks. The handler validates requests and
 * resolves state machine metadata, then delegates here; the engine module supplies the real implementation.
 */
public interface ExecutionCommands {

    /** A validated StartExecution / StartSyncExecution request. */
    record StartRequest(String stateMachineArn, UUID revisionId, String executionArn, String name,
                        String inputJson, String traceHeader) {
    }

    /** Result of an accepted StartExecution. */
    record Started(String executionArn, Instant startDate) {
    }

    /** Result of a completed StartSyncExecution. */
    record SyncResult(String executionArn, String stateMachineArn, String name, Instant startDate, Instant stopDate,
                      String status, String input, String output, String error, String cause) {
    }

    Started startExecution(StartRequest request);

    SyncResult startSyncExecution(StartRequest request);

    /** Aborts a running execution and returns its stop date. */
    Instant stopExecution(String executionArn, String error, String cause);

    void sendTaskSuccess(String taskToken, String outputJson);

    void sendTaskFailure(String taskToken, String error, String cause);

    void sendTaskHeartbeat(String taskToken);
}
