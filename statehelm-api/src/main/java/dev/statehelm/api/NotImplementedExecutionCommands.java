package dev.statehelm.api;

import dev.statehelm.core.api.SfnAction;
import dev.statehelm.core.error.AwsStepFunctionsException;
import java.time.Instant;

/** Default {@link ExecutionCommands} used until an engine adapter bean replaces it. */
public class NotImplementedExecutionCommands implements ExecutionCommands {

    @Override
    public Started startExecution(StartRequest request) {
        throw AwsStepFunctionsException.notImplemented(SfnAction.START_EXECUTION);
    }

    @Override
    public SyncResult startSyncExecution(StartRequest request) {
        throw AwsStepFunctionsException.notImplemented(SfnAction.START_SYNC_EXECUTION);
    }

    @Override
    public Instant stopExecution(String executionArn, String error, String cause) {
        throw AwsStepFunctionsException.notImplemented(SfnAction.STOP_EXECUTION);
    }

    @Override
    public void sendTaskSuccess(String taskToken, String outputJson) {
        throw AwsStepFunctionsException.notImplemented(SfnAction.SEND_TASK_SUCCESS);
    }

    @Override
    public void sendTaskFailure(String taskToken, String error, String cause) {
        throw AwsStepFunctionsException.notImplemented(SfnAction.SEND_TASK_FAILURE);
    }

    @Override
    public void sendTaskHeartbeat(String taskToken) {
        throw AwsStepFunctionsException.notImplemented(SfnAction.SEND_TASK_HEARTBEAT);
    }
}
