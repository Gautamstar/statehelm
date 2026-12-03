package dev.statehelm.api.store;

import dev.statehelm.core.error.AwsStepFunctionsException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Builds, parses and validates Step Functions ARNs and resource names. */
public final class ArnSupport {

    private static final Pattern STATE_MACHINE_ARN =
            Pattern.compile("^arn:aws:states:[a-z0-9-]+:\\d{12}:stateMachine:([^:\\s]{1,80})$");
    private static final Pattern EXECUTION_ARN =
            Pattern.compile("^arn:aws:states:[a-z0-9-]+:\\d{12}:execution:([^:\\s]{1,80}):([^:\\s]{1,80})$");
    private static final Pattern INVALID_NAME_CHARS = Pattern.compile("[<>{}\\[\\]?*\"#%\\\\^|~`$&,;:/\\p{Cntrl}\\s]");

    private final String region;
    private final String accountId;

    public ArnSupport(String region, String accountId) {
        this.region = region;
        this.accountId = accountId;
    }

    /** Builds the state machine ARN for this region and account. */
    public String stateMachineArn(String name) {
        return "arn:aws:states:" + region + ":" + accountId + ":stateMachine:" + name;
    }

    /** Builds the execution ARN for this region and account. */
    public String executionArn(String stateMachineName, String executionName) {
        return "arn:aws:states:" + region + ":" + accountId + ":execution:" + stateMachineName + ":" + executionName;
    }

    /** Validates a state machine ARN and returns its name. */
    public String requireStateMachineArn(String arn) {
        Matcher m = STATE_MACHINE_ARN.matcher(arn == null ? "" : arn);
        if (!m.matches()) {
            throw AwsStepFunctionsException.invalidArn("Invalid Arn: '" + arn + "'");
        }
        return m.group(1);
    }

    /** Validates an execution ARN and returns the execution's state machine ARN. */
    public String requireExecutionArn(String arn) {
        Matcher m = EXECUTION_ARN.matcher(arn == null ? "" : arn);
        if (!m.matches()) {
            throw AwsStepFunctionsException.invalidArn("Invalid Arn: '" + arn + "'");
        }
        return stateMachineArn(m.group(1));
    }

    /** Rejects names that are empty, longer than 80 characters or contain disallowed characters. */
    public static void requireValidName(String name) {
        if (name == null || name.isEmpty() || name.length() > 80 || INVALID_NAME_CHARS.matcher(name).find()) {
            throw AwsStepFunctionsException.invalidName("Invalid Name: '" + name + "'");
        }
    }
}
