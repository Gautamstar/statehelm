package dev.statehelm.core.asl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.Objects;

/**
 * Runtime metadata exposed as the ASL {@code $$} context object during JSONPath and parameter
 * evaluation.
 */
public record AslContext(
        ExecutionContext execution,
        StateContext state,
        StateMachineContext stateMachine,
        TaskContext task,
        MapItemContext mapItem
) {

    public AslContext {
        Objects.requireNonNull(execution, "execution must not be null");
        Objects.requireNonNull(state, "state must not be null");
        Objects.requireNonNull(stateMachine, "stateMachine must not be null");
    }

    public static AslContext initial(
            String executionId,
            String executionName,
            JsonNode executionInput,
            String roleArn,
            Instant startTime,
            String stateMachineId,
            String stateMachineName,
            String initialStateName
    ) {
        return new AslContext(
                new ExecutionContext(executionId, executionInput, executionName, roleArn, startTime, 0),
                new StateContext(startTime, initialStateName, 0),
                new StateMachineContext(stateMachineId, stateMachineName),
                null,
                null
        );
    }

    public AslContext withState(String stateName, Instant enteredTime) {
        return new AslContext(
                execution,
                new StateContext(enteredTime, stateName, 0),
                stateMachine,
                null,
                mapItem
        );
    }

    public AslContext withRetryCount(int retryCount) {
        return new AslContext(
                execution,
                new StateContext(state.enteredTime(), state.name(), retryCount),
                stateMachine,
                task,
                mapItem
        );
    }

    public AslContext withTaskToken(String token) {
        return new AslContext(
                execution,
                state,
                stateMachine,
                token == null ? null : new TaskContext(token),
                mapItem
        );
    }

    public AslContext withMapItem(int index, JsonNode value) {
        return new AslContext(
                execution,
                state,
                stateMachine,
                task,
                new MapItemContext(index, value)
        );
    }

    /**
     * Serializes this context into an ASL-shaped {@link ObjectNode} rooted at {@code $$}.
     */
    public ObjectNode toJsonNode(ObjectMapper mapper) {
        ObjectNode root = mapper.createObjectNode();

        ObjectNode execNode = root.putObject("Execution");
        execNode.put("Id", execution.id());
        execNode.set("Input", execution.input() == null ? mapper.nullNode() : execution.input().deepCopy());
        execNode.put("Name", execution.name());
        execNode.put("RoleArn", execution.roleArn());
        execNode.put("StartTime", execution.startTime().toString());
        execNode.put("RedriveCount", execution.redriveCount());

        ObjectNode stateNode = root.putObject("State");
        stateNode.put("EnteredTime", state.enteredTime().toString());
        stateNode.put("Name", state.name());
        stateNode.put("RetryCount", state.retryCount());

        ObjectNode smNode = root.putObject("StateMachine");
        smNode.put("Id", stateMachine.id());
        smNode.put("Name", stateMachine.name());

        if (task != null && task.token() != null) {
            root.putObject("Task").put("Token", task.token());
        }

        if (mapItem != null) {
            ObjectNode itemNode = root.putObject("Map").putObject("Item");
            itemNode.put("Index", mapItem.index());
            itemNode.set("Value", mapItem.value() == null ? mapper.nullNode() : mapItem.value().deepCopy());
        }

        return root;
    }

    public record ExecutionContext(
            String id,
            JsonNode input,
            String name,
            String roleArn,
            Instant startTime,
            int redriveCount
    ) {
        public ExecutionContext {
            input = input == null ? null : input.deepCopy();
        }
    }

    public record StateContext(Instant enteredTime, String name, int retryCount) {
    }

    public record StateMachineContext(String id, String name) {
    }

    public record TaskContext(String token) {
    }

    public record MapItemContext(int index, JsonNode value) {
        public MapItemContext {
            value = value == null ? null : value.deepCopy();
        }
    }
}
