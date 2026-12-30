# Running on Kubernetes

Statehelm replicas are stateless and share one PostgreSQL database, so a plain Deployment with several replicas works. This page covers what the application provides for that: probes, graceful shutdown and metrics. The repository does not ship manifests.

## Pod settings

```yaml
spec:
  terminationGracePeriodSeconds: 40        # preStop + STATEHELM_ENGINE_DRAIN_SECONDS + margin
  containers:
    - name: app
      image: statehelm-app
      env:
        - { name: STATEHELM_BIND_ADDRESS, value: "0.0.0.0" }   # the default 127.0.0.1 is unreachable for probes
        - { name: STATEHELM_ENGINE_DRAIN_SECONDS, value: "20" }
      ports: [{ containerPort: 8080 }]
      startupProbe:
        httpGet: { path: /actuator/health/liveness, port: 8080 }
        periodSeconds: 2
        failureThreshold: 60
      livenessProbe:
        httpGet: { path: /actuator/health/liveness, port: 8080 }
      readinessProbe:
        httpGet: { path: /actuator/health/readiness, port: 8080 }
      lifecycle:
        preStop: { exec: { command: ["sleep", "5"] } }
```

The image runs as the user `statehelm`, which is not a numeric id. With `runAsNonRoot: true`, also set `runAsUser: 100`.

## Probes

| Path | Checks | Postgres down |
| :-- | :-- | :-- |
| `/actuator/health/liveness` | `livenessState` | 200 |
| `/actuator/health/readiness` | `readinessState` | 200 |
| `/actuator/health` | everything, including `db` | 503 |

**Liveness never checks Postgres.** Restarting a pod does not repair the database, and a new pod cannot start without it because Flyway runs at startup. A liveness check on the database would turn a short outage into a crash loop of every replica.

**Readiness does not check Postgres by default.** All replicas share the database, so they would all become unready at the same moment. The Service would then have no endpoints, and clients would get connection errors in place of an error response from the API. A short pool or database hiccup would have the same effect. Removing a pod from the Service only helps when another pod can do better, which is not the case here.

The cost is that pods look healthy while Postgres is down and requests to them fail. Detect that with `/actuator/health`, the `hikaricp_connections_*` and `http_server_requests_seconds_*` metrics, or the step gauges turning to NaN.

To include the database anyway, set the standard Spring property:

```sh
MANAGEMENT_ENDPOINT_HEALTH_GROUP_READINESS_INCLUDE=readinessState,db
```

The `db` check waits up to 30 s for a pooled connection (`spring.datasource.hikari.connection-timeout`), so a probe with a shorter `timeoutSeconds` fails by timeout.

## Graceful shutdown

On SIGTERM:

1. Readiness turns to `REFUSING_TRAFFIC` and open event streams are closed. The Studio reconnects to another replica and resumes from its last event.
2. At the same time, for at most `STATEHELM_ENGINE_DRAIN_SECONDS` (default 20):
   - HTTP: new connections are refused and running requests finish.
   - Engine: it stops claiming steps and running the reaper, and the steps it has already claimed finish and commit. The steps that follow them stay `PENDING` for other replicas.
3. The engine closes, then the database pool.

A step that is still running when the limit is reached is left `IN_FLIGHT`, and its late result is dropped. The reaper of another replica returns it to `PENDING` when its lease expires. For a `Task` the lease is the task timeout plus 30 s from the start of the call, so up to 90 s with the default 60 s timeout. The lease is not released early: the target may still be working on the request, and an early release would let a second replica call it at the same time. Raise the drain time if your tasks usually take longer than 20 s, and raise `terminationGracePeriodSeconds` with it.

The listening socket closes as soon as shutdown begins, while other nodes may still route to the pod for a moment. The `preStop` sleep covers that gap.

`SPRING_LIFECYCLE_TIMEOUT_PER_SHUTDOWN_PHASE` overrides the shared limit. If it is shorter than the drain time, steps are cut off at the shorter one.

The JVM exits with status 143 after SIGTERM, which is its normal status for that signal.

## Metrics

`/actuator/prometheus` serves these next to the standard JVM, HTTP and Hikari metrics:

| Name | Type | Meaning |
| :-- | :-- | :-- |
| `statehelm_steps_pending` | gauge | Steps due now and not claimed. Future `Wait` and `Retry` timers are not counted. |
| `statehelm_steps_in_flight` | gauge | Steps claimed under a lease |
| `statehelm_leases_expired_total` | counter | Expired leases this replica's reaper returned to `PENDING` |
| `statehelm_step_duration_seconds` | histogram | Time to run one claimed step, from loading it to committing its transition. Tags: `state_type`, `outcome`. |

**Aggregate the two gauges with `max()`, not `sum()`.** They count rows in the shared database, so every replica reports the same total. The counter and the histogram are per replica: use `sum(rate(...))`.

```promql
max(statehelm_steps_pending)
sum(increase(statehelm_leases_expired_total[5m]))
histogram_quantile(0.95, sum by (le, state_type) (rate(statehelm_step_duration_seconds_bucket[5m])))
```

**Gauges are sampled.** A background thread counts the rows every `STATEHELM_METRICS_SAMPLE_INTERVAL_SECONDS` (default 5) and a scrape returns the last sample, so scrapes do not wait for Postgres or for the connection pool. If sampling stops working, the gauges keep the last value for three intervals and then report `NaN`. A comparison with `NaN` is false in PromQL, so an alert such as `statehelm_steps_pending > 100` does not fire during a database outage. Alert on the outage separately, for example with `max(statehelm_steps_pending) != max(statehelm_steps_pending)`, which is true only for `NaN`.

`state_type` is one of the eight ASL state types. `outcome` is one of:

| Outcome | Meaning |
| :-- | :-- |
| `succeeded` | The state completed |
| `caught` | The state failed and a `Catch` rule applied |
| `retried` | The state failed and a `Retry` rule scheduled another run |
| `deferred` | The state is parked: a `Wait` timer, a task token, or the branches of a `Parallel` or `Map` |
| `failed` | The state failed with no rule left |
| `stale` | Another replica took the step over and this result was dropped |
| `error` | Unexpected error, for example a lost database connection. The step runs again after its lease expires. |

A state can run more than once: a `Wait` is `deferred` first and `succeeded` on its second run. The end of a `Parallel` or `Map`, and a task completed by a token callback, happen inside other work and are not timed. A series appears after its first observation.
