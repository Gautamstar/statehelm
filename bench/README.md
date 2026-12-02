# Statehelm benchmark (k6)

Measures transitions/sec and p99 StartExecution-to-SUCCEEDED latency, closed loop: each virtual user calls
`StartExecution`, polls `DescribeExecution` every 25 ms until the status leaves RUNNING, repeats.
Two scenarios run one after the other: a **Pass-only** machine (5 Pass states = 5 transitions) and a **Task** machine
(Pass, HTTP Task to a local stub, Pass = 3 transitions). Transitions/sec = transitions of executions that reached
SUCCEEDED / 30 s. Latency includes the 25 ms poll granularity.

## Run

    bench/run.sh                       # 1 replica, 32 VUs, 30 s per scenario
    REPLICAS=3 VUS=64 DURATION=60s bench/run.sh

`run.sh` starts Postgres 16 (docker, port 54331), the task stub (`stub.py`, port 18199) and N app JVMs (ports 18100+,
all on the one database, k6 talks to replica 0), runs `k6 run bench.js`, and writes `results/k6-summary.json`.
Needs docker, k6, Java 21, Python 3. Exact k6 command: `ENDPOINT=http://127.0.0.1:18100 VUS=32 DURATION=30s k6 run bench.js`.

Results: `results/RESULTS.md`.
