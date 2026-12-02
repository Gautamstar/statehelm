package dev.statehelm.asl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.core.JsonPointer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.statehelm.core.asl.AslContext;
import dev.statehelm.core.asl.StateMachineDefinition;
import dev.statehelm.core.error.AslRuntimeException;
import dev.statehelm.core.error.AslValidationException;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

class GoldenFixturesTest {

    private static final List<String> FIXTURE_FILES = List.of(
            "01_pass_basic_chain.json",
            "02_input_output_result_paths.json",
            "03_parameters_and_result_selector.json",
            "04_intrinsics_format_and_array.json",
            "05_intrinsics_json_math_uuid.json",
            "06_choice_numeric_and_string.json",
            "07_choice_compound_and_type_checks.json",
            "08_choice_no_match_error.json",
            "09_wait_state_variants.json",
            "10_fail_state_static_and_dynamic.json",
            "11_task_retry_then_succeed.json",
            "12_task_catch_and_error_output.json",
            "13_parallel_branches_and_catch.json",
            "14_map_inline_item_selector.json",
            "15_invalid_definitions.json"
    );

    private final ObjectMapper mapper = new ObjectMapper();
    private final AslCompiler compiler = new AslCompiler(mapper);
    private final AslInterpreter interpreter = new AslInterpreter();

    @TestFactory
    List<DynamicTest> executeAllGoldenFixtures() throws IOException {
        List<DynamicTest> tests = new ArrayList<>();
        for (String file : FIXTURE_FILES) {
            JsonNode fixture = readFixture(file);
            String kind = fixture.get("kind").asText();
            if ("execution".equals(kind)) {
                tests.addAll(buildExecutionTests(file, fixture));
            } else if ("invalid_definitions".equals(kind)) {
                tests.addAll(buildInvalidDefinitionTests(file, fixture));
            } else {
                throw new IllegalStateException("Unknown fixture kind: " + kind);
            }
        }
        return tests;
    }

    private List<DynamicTest> buildExecutionTests(String file, JsonNode fixture) throws IOException {
        String defJson = mapper.writeValueAsString(fixture.get("definition"));
        StateMachineDefinition definition = compiler.compile(defJson);
        JsonNode contextOverride = fixture.get("context");

        List<DynamicTest> tests = new ArrayList<>();
        for (JsonNode testCase : fixture.get("cases")) {
            String caseName = testCase.get("caseName").asText();
            tests.add(DynamicTest.dynamicTest(file + " :: " + caseName, () ->
                    runExecutionCase(definition, contextOverride, testCase)));
        }
        return tests;
    }

    private void runExecutionCase(
            StateMachineDefinition definition, JsonNode contextOverride, JsonNode testCase) {
        JsonNode input = testCase.get("input");
        AslContext context = buildContext(contextOverride, input, definition.startAt());
        AslInterpreter.TaskInvoker taskInvoker = buildMockTaskInvoker(testCase.get("mockTasks"));
        List<AslInterpreter.WaitRecord> observedWaits = new ArrayList<>();

        AslInterpreter.ExecutionResult result =
                interpreter.execute(definition, input, context, taskInvoker, observedWaits::add);

        String expectedStatus = testCase.get("expectedStatus").asText();
        assertThat(result.status().name()).isEqualTo(expectedStatus);

        if (testCase.has("expectedOutputRegex")) {
            JsonNode actual = result.output();
            JsonNode actualWithoutRegexFields = actual.deepCopy();
            Iterator<Map.Entry<String, JsonNode>> regexFields = testCase.get("expectedOutputRegex").fields();
            while (regexFields.hasNext()) {
                Map.Entry<String, JsonNode> entry = regexFields.next();
                String ptr = entry.getKey();
                Pattern pattern = Pattern.compile(entry.getValue().asText());
                JsonNode target = actual.at(JsonPointer.compile(ptr));
                assertThat(target.isTextual())
                        .as("JSONPointer %s should be textual", ptr)
                        .isTrue();
                assertThat(target.asText()).matches(pattern);

                if (ptr.startsWith("/") && ptr.indexOf('/', 1) < 0 && actualWithoutRegexFields instanceof ObjectNode obj) {
                    obj.remove(ptr.substring(1));
                }
            }
            if (testCase.has("expectedOutput")) {
                assertThat(actualWithoutRegexFields).isEqualTo(testCase.get("expectedOutput"));
            }
        } else if (testCase.has("expectedOutput")) {
            assertThat(result.output()).isEqualTo(testCase.get("expectedOutput"));
        }

        if (testCase.has("expectedError")) {
            assertThat(result.error()).isEqualTo(testCase.get("expectedError").asText());
        }
        if (testCase.has("expectedCause")) {
            assertThat(result.cause()).isEqualTo(testCase.get("expectedCause").asText());
        }
        if (testCase.has("expectedWaits")) {
            JsonNode expectedWaits = testCase.get("expectedWaits");
            assertThat(result.waits()).hasSize(expectedWaits.size());
            assertThat(observedWaits).isEqualTo(result.waits());
            for (int i = 0; i < expectedWaits.size(); i++) {
                JsonNode ew = expectedWaits.get(i);
                AslInterpreter.WaitRecord aw = result.waits().get(i);
                assertThat(aw.stateName()).isEqualTo(ew.get("stateName").asText());
                assertThat(aw.type().name()).isEqualTo(ew.get("type").asText());
                if (ew.has("seconds")) {
                    assertThat(aw.seconds()).isEqualTo(ew.get("seconds").asInt());
                }
                if (ew.has("timestamp")) {
                    assertThat(aw.timestamp()).isEqualTo(ew.get("timestamp").asText());
                }
            }
        }
    }

    private List<DynamicTest> buildInvalidDefinitionTests(String file, JsonNode fixture) {
        List<DynamicTest> tests = new ArrayList<>();
        for (JsonNode testCase : fixture.get("cases")) {
            String caseName = testCase.get("caseName").asText();
            String expectedFragment = testCase.get("expectedErrorFragment").asText();
            JsonNode defRawNode = testCase.get("definitionRaw");
            tests.add(DynamicTest.dynamicTest(file + " :: " + caseName, () -> {
                String raw = defRawNode.isTextual()
                        ? defRawNode.asText()
                        : mapper.writeValueAsString(defRawNode);
                assertThatThrownBy(() -> compiler.compile(raw))
                        .isInstanceOf(AslValidationException.class)
                        .hasMessageContaining(expectedFragment);
            }));
        }
        return tests;
    }

    private AslContext buildContext(JsonNode override, JsonNode input, String startAt) {
        String executionId = textOrDefault(override, "executionId", "arn:aws:states:local:000000000000:execution:local:exec-1");
        String executionName = textOrDefault(override, "executionName", "exec-1");
        String smId = textOrDefault(override, "stateMachineId", "arn:aws:states:local:000000000000:stateMachine:local");
        String smName = textOrDefault(override, "stateMachineName", "local");
        String roleArn = textOrDefault(override, "roleArn", "arn:aws:iam::000000000000:role/StatehelmRole");
        Instant startTime = override != null && override.has("startTime")
                ? Instant.parse(override.get("startTime").asText())
                : Instant.parse("2026-12-01T00:00:00Z");
        return AslContext.initial(executionId, executionName, input, roleArn, startTime, smId, smName, startAt);
    }

    private AslInterpreter.TaskInvoker buildMockTaskInvoker(JsonNode mockTasks) {
        Map<String, AtomicInteger> counters = new HashMap<>();
        return (resource, input, context) -> {
            if (mockTasks == null || !mockTasks.has(resource)) {
                throw new AslRuntimeException("States.TaskFailed", "No mock task configured for " + resource);
            }
            JsonNode spec = mockTasks.get(resource);
            if (spec.has("echoInput") && spec.get("echoInput").asBoolean()) {
                return input.deepCopy();
            }
            JsonNode attempts = spec.get("attempts");
            int idx = counters.computeIfAbsent(resource, k -> new AtomicInteger(0)).getAndIncrement();
            JsonNode attemptSpec = attempts.get(Math.min(idx, attempts.size() - 1));
            if (attemptSpec.has("error")) {
                String err = attemptSpec.get("error").asText();
                String cause = attemptSpec.has("cause") ? attemptSpec.get("cause").asText() : "";
                throw new AslRuntimeException(err, cause);
            }
            if (attemptSpec.has("echoInput") && attemptSpec.get("echoInput").asBoolean()) {
                return input.deepCopy();
            }
            return attemptSpec.get("output").deepCopy();
        };
    }

    private String textOrDefault(JsonNode node, String field, String fallback) {
        if (node != null && node.has(field) && !node.get(field).isNull()) {
            return node.get(field).asText();
        }
        return fallback;
    }

    private JsonNode readFixture(String filename) throws IOException {
        try (InputStream in = getClass().getResourceAsStream("/golden/" + filename)) {
            assertThat(in).as("Fixture %s should exist", filename).isNotNull();
            return mapper.readTree(in);
        }
    }
}
