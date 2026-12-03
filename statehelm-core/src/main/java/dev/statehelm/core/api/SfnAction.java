package dev.statehelm.core.api;

import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The 19 AWS Step Functions RPC operations exposed under {@code X-Amz-Target: AWSStepFunctions.<Action>}.
 */
public enum SfnAction {
    CREATE_STATE_MACHINE("CreateStateMachine"),
    UPDATE_STATE_MACHINE("UpdateStateMachine"),
    DELETE_STATE_MACHINE("DeleteStateMachine"),
    DESCRIBE_STATE_MACHINE("DescribeStateMachine"),
    LIST_STATE_MACHINES("ListStateMachines"),
    START_EXECUTION("StartExecution"),
    START_SYNC_EXECUTION("StartSyncExecution"),
    STOP_EXECUTION("StopExecution"),
    DESCRIBE_EXECUTION("DescribeExecution"),
    LIST_EXECUTIONS("ListExecutions"),
    GET_EXECUTION_HISTORY("GetExecutionHistory"),
    SEND_TASK_SUCCESS("SendTaskSuccess"),
    SEND_TASK_FAILURE("SendTaskFailure"),
    SEND_TASK_HEARTBEAT("SendTaskHeartbeat"),
    VALIDATE_STATE_MACHINE_DEFINITION("ValidateStateMachineDefinition"),
    LIST_STATE_MACHINE_VERSIONS("ListStateMachineVersions"),
    LIST_TAGS_FOR_RESOURCE("ListTagsForResource"),
    TAG_RESOURCE("TagResource"),
    UNTAG_RESOURCE("UntagResource");

    public static final String TARGET_PREFIX = "AWSStepFunctions.";

    private static final Map<String, SfnAction> BY_NAME = Arrays.stream(values())
            .collect(Collectors.toUnmodifiableMap(SfnAction::actionName, Function.identity()));

    private final String actionName;

    SfnAction(String actionName) {
        this.actionName = actionName;
    }

    public String actionName() {
        return actionName;
    }

    public String targetHeader() {
        return TARGET_PREFIX + actionName;
    }

    /**
     * Parses an {@code X-Amz-Target} HTTP header into an {@link SfnAction}.
     */
    public static Optional<SfnAction> fromTargetHeader(String header) {
        if (header == null || !header.startsWith(TARGET_PREFIX)) {
            return Optional.empty();
        }
        String name = header.substring(TARGET_PREFIX.length());
        return Optional.ofNullable(BY_NAME.get(name));
    }
}
