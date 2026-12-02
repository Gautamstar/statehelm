# Statehelm Golden ASL Fixtures

Deterministic input -> expected-output test suite for `statehelm-asl`.

## ASL Data-Flow Pipeline Reference
For states supporting full I/O filtering (`Pass`, `Task`, `Parallel`, `Map`):
1. `InputPath` selects from the **raw state input** (`$` = raw input; `null` produces `{}`).
2. `Parameters` (if present) constructs a new effective input from `InputPath` output (`$` = `InputPath` output, `$$` = `AslContext`).
3. State execution runs on effective input to produce the **state result** (`Task` invocation, `Pass` `Result` or pass-through, `Parallel` array of branch outputs, `Map` array of item outputs).
4. `ResultSelector` (if present, on `Task`/`Parallel`/`Map`) transforms the state result (`$` = state result, `$$` = `AslContext`).
5. `ResultPath` merges the selected result into the **raw state input** without mutating the raw input (`"$"` replaces output with result; `null` discards result and keeps raw input; `"$.a.b"` sets nested path creating missing parent objects).
6. `OutputPath` filters the post-`ResultPath` JSON (`null` outputs `{}`).

## Fixture Schema

### `"kind": "execution"`
- `definition`: ASL JSON state machine object.
- `context` *(optional)*: deterministic overrides (`executionId`, `executionName`, `stateMachineId`, `stateMachineName`, `roleArn`, `startTime`).
- `cases`: array of test cases:
  - `caseName`: test case identifier.
  - `input`: JSON value passed as execution input.
  - `mockTasks` *(optional)*: map of Task `Resource` URI -> `{ "echoInput": true }` OR `{ "attempts": [ ... ] }`, where each attempt is `{ "output": <JsonNode> }`, `{ "echoInput": true }`, or `{ "error": "...", "cause": "..." }`. Repeated invocations beyond the list size reuse the final attempt.
  - `expectedStatus`: `"SUCCEEDED"` or `"FAILED"`.
  - `expectedOutput` *(optional)*: exact JSON output expected when `SUCCEEDED`.
  - `expectedOutputRegex` *(optional)*: map of JSONPointer (e.g. `"/id"`) -> Java regex string for non-deterministic values like `States.UUID()`.
  - `expectedError` / `expectedCause` *(optional)*: expected error & cause when `FAILED`.
  - `expectedWaits` *(optional)*: ordered array of `{ "stateName", "type": "SECONDS"|"TIMESTAMP", "seconds"?, "timestamp"? }` captured by the interpreter without sleeping.

### `"kind": "invalid_definitions"`
- `cases`: array of `{ "caseName", "definitionRaw", "expectedErrorFragment" }` where `definitionRaw` is either a JSON object or an invalid raw JSON string, each expected to throw `AslValidationException`.
