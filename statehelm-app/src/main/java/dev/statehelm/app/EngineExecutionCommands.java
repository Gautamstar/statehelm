package dev.statehelm.app;

import dev.statehelm.api.ExecutionCommands;
import dev.statehelm.core.api.SfnAction;
import dev.statehelm.core.error.AwsStepFunctionsException;
import dev.statehelm.engine.EngineException;
import dev.statehelm.engine.ExecutionEngine;
import java.time.Instant;
import java.util.function.Supplier;

/** Adapts the API's {@link ExecutionCommands} port to the durable {@link ExecutionEngine}. */
public class EngineExecutionCommands implements ExecutionCommands {

    private final ExecutionEngine engine;

    public EngineExecutionCommands(ExecutionEngine engine) {
        this.engine = engine;
    }

    @Override
    public Started startExecution(StartRequest request) {
        var started = translate(() -> engine.startExecution(
                request.stateMachineArn(), request.name(), request.inputJson()));
        return new Started(started.executionArn(), started.startDate());
    }

    @Override
    public SyncResult startSyncExecution(StartRequest request) {
        throw AwsStepFunctionsException.notImplemented(SfnAction.START_SYNC_EXECUTION);
    }

    @Override
    public Instant stopExecution(String executionArn, String error, String cause) {
        return translate(() -> engine.stopExecution(executionArn, error, cause));
    }

    @Override
    public void sendTaskSuccess(String taskToken, String outputJson) {
        translate(() -> {
            engine.sendTaskSuccess(taskToken, outputJson);
            return null;
        });
    }

    @Override
    public void sendTaskFailure(String taskToken, String error, String cause) {
        translate(() -> {
            engine.sendTaskFailure(taskToken, error, cause);
            return null;
        });
    }

    @Override
    public void sendTaskHeartbeat(String taskToken) {
        translate(() -> {
            engine.sendTaskHeartbeat(taskToken);
            return null;
        });
    }

    private static <T> T translate(Supplier<T> call) {
        try {
            return call.get();
        } catch (EngineException e) {
            throw switch (e.code()) {
                case "ExecutionAlreadyExists" -> AwsStepFunctionsException.executionAlreadyExists(e.getMessage());
                case "ExecutionDoesNotExist" -> AwsStepFunctionsException.executionDoesNotExist(e.getMessage());
                case "StateMachineDoesNotExist" -> AwsStepFunctionsException.stateMachineDoesNotExist(e.getMessage());
                case "InvalidToken" -> AwsStepFunctionsException.invalidToken(e.getMessage());
                case "TaskTimedOut" -> AwsStepFunctionsException.taskTimedOut(e.getMessage());
                default -> AwsStepFunctionsException.validationException(e.getMessage());
            };
        }
    }
}
