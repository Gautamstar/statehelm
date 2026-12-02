package dev.statehelm.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.statehelm.api.ExecutionCommands.StartRequest;
import dev.statehelm.engine.ExecutionEngine;
import dev.statehelm.engine.ExecutionEngine.ExecutionResult;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class EngineExecutionCommandsTest {

    private static final String SM = "arn:aws:states:us-east-1:000000000000:stateMachine:m";
    private static final String EXEC = "arn:aws:states:us-east-1:000000000000:execution:m:e1";

    @Test
    void startSyncPinsRevisionAndArnThenReturnsTheTerminalResult() throws Exception {
        ExecutionEngine engine = mock(ExecutionEngine.class);
        UUID revision = UUID.randomUUID();
        Instant t0 = Instant.parse("2026-01-01T00:00:00Z");
        Instant t1 = t0.plusSeconds(2);
        when(engine.startExecution(SM, "e1", "{\"a\":1}", revision, EXEC))
                .thenReturn(new ExecutionEngine.StartedExecution(EXEC, t0));
        when(engine.awaitCompletion(EXEC)).thenReturn(new ExecutionResult(
                EXEC, SM, "e1", "FAILED", t0, t1, "{\"a\":1}", null, "Boom", "bad"));

        var result = new EngineExecutionCommands(engine)
                .startSyncExecution(new StartRequest(SM, revision, EXEC, "e1", "{\"a\":1}", "Root=1-abc"));

        assertThat(result.status()).isEqualTo("FAILED");
        assertThat(result.error()).isEqualTo("Boom");
        assertThat(result.cause()).isEqualTo("bad");
        assertThat(result.executionArn()).isEqualTo(EXEC);
        assertThat(result.stateMachineArn()).isEqualTo(SM);
        assertThat(result.startDate()).isEqualTo(t0);
        assertThat(result.stopDate()).isEqualTo(t1);
        assertThat(result.input()).isEqualTo("{\"a\":1}");
    }

    @Test
    void startExecutionDoesNotWait() throws Exception {
        ExecutionEngine engine = mock(ExecutionEngine.class);
        when(engine.startExecution(any(), any(), any(), any(), any()))
                .thenReturn(new ExecutionEngine.StartedExecution(EXEC, Instant.EPOCH));
        var started = new EngineExecutionCommands(engine)
                .startExecution(new StartRequest(SM, UUID.randomUUID(), EXEC, "e1", "{}", null));
        assertThat(started.executionArn()).isEqualTo(EXEC);
        verify(engine, never()).awaitCompletion(any());
    }
}
