# Benchmark results (one real run per row, 2026-12-02)

Hardware: Apple M4 Pro, 12 cores, 24 GB RAM, macOS. Everything on one machine: k6, Postgres 16 (docker/OrbStack),
the task stub (single-process Python), and the JVM replicas, so numbers are a floor for a dedicated deployment.
Default engine settings (poll interval 200 ms, batch 20, 200 concurrent steps per replica). 32 VUs, 30 s per scenario.
Raw output: `k6-1replica.json`, `k6-3replica.json`, `run-*.txt`.

| Replicas | Machine | Executions | Transitions/sec | p50 ms | p95 ms | p99 ms | Failures |
|---|---|---|---|---|---|---|---|
| 1 | Pass-only (5 states) | 2244 | 374 | 467 | 888 | 1082 | 0 |
| 1 | Task (3 states) | 2344 | 234 | 453 | 659 | 675 | 0 |
| 3 | Pass-only (5 states) | 5104 | 851 | 153 | 438 | 544 | 0 |
| 3 | Task (3 states) | 3938 | 394 | 218 | 616 | 643 | 0 |

Notes: run-to-run variance is large on a shared laptop (an earlier single-replica run gave 485 and 196 transitions/sec,
p99 1069 and 674 ms). Latency is dominated by the 200 ms engine poll interval and the load generator, not by Postgres.
Transitions are counted only for executions that finished inside the window, so they slightly undercount.
