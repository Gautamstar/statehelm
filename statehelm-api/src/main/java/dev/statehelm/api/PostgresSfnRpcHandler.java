package dev.statehelm.api;

import com.fasterxml.jackson.databind.JsonNode;
import dev.statehelm.api.store.ExecutionStore;
import dev.statehelm.api.store.StateMachineStore;
import dev.statehelm.core.api.SfnAction;
import dev.statehelm.core.api.SfnRpcHandler;

/** {@link SfnRpcHandler} backed by Postgres; write-side execution actions go through {@link ExecutionCommands}. */
public class PostgresSfnRpcHandler implements SfnRpcHandler {

    private final StateMachineStore machines;
    private final ExecutionStore executions;

    public PostgresSfnRpcHandler(StateMachineStore machines, ExecutionStore executions) {
        this.machines = machines;
        this.executions = executions;
    }

    @Override
    public JsonNode handle(SfnAction action, JsonNode body) {
        return switch (action) {
            case CREATE_STATE_MACHINE -> machines.create(body);
            case UPDATE_STATE_MACHINE -> machines.update(body);
            case DELETE_STATE_MACHINE -> machines.delete(body);
            case DESCRIBE_STATE_MACHINE -> machines.describe(body);
            case LIST_STATE_MACHINES -> machines.list(body);
            case START_EXECUTION -> executions.start(body);
            case START_SYNC_EXECUTION -> executions.startSync(body);
            case STOP_EXECUTION -> executions.stop(body);
            case DESCRIBE_EXECUTION -> executions.describe(body);
            case LIST_EXECUTIONS -> executions.list(body);
            case GET_EXECUTION_HISTORY -> executions.history(body);
            case SEND_TASK_SUCCESS -> executions.sendTaskSuccess(body);
            case SEND_TASK_FAILURE -> executions.sendTaskFailure(body);
            case SEND_TASK_HEARTBEAT -> executions.sendTaskHeartbeat(body);
        };
    }
}
