#!/usr/bin/env python3
"""3-replica SIGKILL crash-recovery test for Statehelm.

Starts Postgres (docker) and three statehelm-app JVMs on one database, launches N executions of a
multi-step machine (Pass, Wait 1s, Task to a local HTTP stub, Parallel, Map), SIGKILLs a random
replica at random intervals (restarting it after a short pause) while they run, then asserts:
  * every execution SUCCEEDED
  * each event history is gap-free, ordered, and matches a no-fault baseline multiset
    (extra entries = duplicates, missing entries = lost transitions)
  * no step_job is left IN_FLIGHT (or anywhere but DONE)
Exit code 0 only when lost transitions == 0 and all assertions hold.

Run: tests/chaos/run.sh [--executions 200]
"""
from __future__ import annotations

import argparse
import collections
import json
import os
import random
import signal
import subprocess
import sys
import threading
import time
import urllib.request
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import boto3
import psycopg
from botocore.config import Config

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent
JAR = ROOT / "statehelm-app/target/statehelm-app-0.1.0-SNAPSHOT.jar"
LOGS = HERE / "logs"
PG_PORT = 54329
BASE_PORT = 18081
STUB_PORT = 18099
JAVA = os.environ.get("JAVA_HOME", "/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home") + "/bin/java"
if not Path(JAVA).exists():
    JAVA = "java"


class Stub(BaseHTTPRequestHandler):
    calls: collections.Counter = collections.Counter()
    lock = threading.Lock()

    def do_POST(self):  # noqa: N802
        body = self.rfile.read(int(self.headers.get("Content-Length", 0) or 0))
        try:
            key = json.loads(body).get("id", "?")
        except Exception:
            key = "?"
        with Stub.lock:
            Stub.calls[key] += 1
        out = json.dumps({"ok": True}).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(out)))
        self.end_headers()
        self.wfile.write(out)

    def log_message(self, *a):
        pass


def definition() -> str:
    return json.dumps({
        "StartAt": "Init",
        "States": {
            "Init": {"Type": "Pass", "Next": "Pause"},
            "Pause": {"Type": "Wait", "Seconds": 1, "Next": "Call"},
            "Call": {"Type": "Task", "Resource": f"http://127.0.0.1:{STUB_PORT}/task",
                     "ResultPath": "$.task", "Next": "Fan"},
            "Fan": {"Type": "Parallel", "ResultPath": "$.par", "Next": "Each", "Branches": [
                {"StartAt": "A", "States": {"A": {"Type": "Pass", "End": True}}},
                {"StartAt": "B", "States": {"B": {"Type": "Pass", "End": True}}}]},
            "Each": {"Type": "Map", "ItemsPath": "$.items", "ResultPath": "$.map", "End": True,
                     "ItemProcessor": {"ProcessorConfig": {"Mode": "INLINE"}, "StartAt": "Item",
                                       "States": {"Item": {"Type": "Pass", "End": True}}}},
        }})


class Replica:
    def __init__(self, idx: int, pg_url: str, lease: int):
        self.idx, self.port, self.pg_url, self.lease = idx, BASE_PORT + idx, pg_url, lease
        self.proc: subprocess.Popen | None = None
        self.kills = 0

    def start(self):
        env = dict(os.environ, STATEHELM_AUTH_MODE="DEV_BYPASS", STATEHELM_DB_URL=self.pg_url,
                   STATEHELM_DB_USER="statehelm", STATEHELM_DB_PASSWORD="statehelm")
        log = open(LOGS / f"replica{self.idx}.log", "ab")
        self.proc = subprocess.Popen(
            [JAVA, "-Xmx384m", "-jar", str(JAR), f"--server.port={self.port}",
             f"--statehelm.engine.lease-seconds={self.lease}",
             "--statehelm.engine.reaper-interval-seconds=1",
             "--statehelm.targets.allow-private-addresses=true"],
            env=env, stdout=log, stderr=log)

    def healthy(self) -> bool:
        try:
            with urllib.request.urlopen(f"http://127.0.0.1:{self.port}/actuator/health", timeout=1) as r:
                return r.status == 200
        except Exception:
            return False

    def wait_healthy(self, timeout=90):
        end = time.time() + timeout
        while time.time() < end:
            if self.proc.poll() is not None:
                raise RuntimeError(f"replica {self.idx} exited early, see logs")
            if self.healthy():
                return
            time.sleep(0.5)
        raise RuntimeError(f"replica {self.idx} not healthy in {timeout}s")

    def kill(self):
        self.proc.send_signal(signal.SIGKILL)
        self.proc.wait()
        self.kills += 1

    def alive(self):
        return self.proc is not None and self.proc.poll() is None


def client(port: int):
    return boto3.client("stepfunctions", endpoint_url=f"http://127.0.0.1:{port}", region_name="us-east-1",
                        aws_access_key_id="x", aws_secret_access_key="x",
                        config=Config(retries={"max_attempts": 1}, inject_host_prefix=False,
                                      connect_timeout=2, read_timeout=10))


def start_postgres(args) -> tuple[str, str | None]:
    if args.postgres == "external":
        return args.jdbc_url, None
    name = f"statehelm-chaos-pg-{uuid.uuid4().hex[:6]}"
    subprocess.run(["docker", "run", "-d", "--rm", "--name", name, "-e", "POSTGRES_DB=statehelm",
                    "-e", "POSTGRES_USER=statehelm", "-e", "POSTGRES_PASSWORD=statehelm",
                    "-p", f"127.0.0.1:{PG_PORT}:5432", "postgres:16-alpine"], check=True, capture_output=True)
    for _ in range(60):
        r = subprocess.run(["docker", "exec", name, "pg_isready", "-U", "statehelm", "-d", "statehelm"],
                           capture_output=True)
        if r.returncode == 0:
            time.sleep(1)
            return f"jdbc:postgresql://127.0.0.1:{PG_PORT}/statehelm", name
        time.sleep(1)
    raise RuntimeError("postgres did not become ready")


def wait_done(dsn, arns, timeout):
    end = time.time() + timeout
    with psycopg.connect(dsn, autocommit=True) as c:
        while time.time() < end:
            n = c.execute("SELECT count(*) FROM executions WHERE arn = ANY(%s) AND status='RUNNING'",
                          (arns,)).fetchone()[0]
            if n == 0:
                return True
            time.sleep(1)
    return False


def event_signature(rows):
    return collections.Counter((t, (d or {}).get("name")) for _, t, d in rows)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--executions", type=int, default=200)
    ap.add_argument("--replicas", type=int, default=3)
    ap.add_argument("--lease", type=int, default=3, help="step lease seconds")
    ap.add_argument("--timeout", type=int, default=180, help="seconds to wait for completion after last start")
    ap.add_argument("--postgres", choices=["docker", "external"], default="docker")
    ap.add_argument("--jdbc-url", default=None)
    ap.add_argument("--spacing", type=float, default=0.1, help="seconds between StartExecution calls")
    ap.add_argument("--seed", type=int, default=None)
    args = ap.parse_args()
    seed = args.seed if args.seed is not None else int(time.time())
    rnd = random.Random(seed)
    print(f"seed={seed}")
    if not JAR.exists():
        sys.exit(f"missing {JAR}; run: mvn -pl statehelm-app -am package -DskipTests")
    LOGS.mkdir(exist_ok=True)

    stub = ThreadingHTTPServer(("127.0.0.1", STUB_PORT), Stub)
    threading.Thread(target=stub.serve_forever, daemon=True).start()
    jdbc, container = start_postgres(args)
    dsn = jdbc.replace("jdbc:postgresql://", "postgresql://statehelm:statehelm@")
    replicas = [Replica(i, jdbc, args.lease) for i in range(args.replicas)]
    ok = False
    try:
        replicas[0].start(); replicas[0].wait_healthy()  # first replica runs Flyway alone
        for r in replicas[1:]:
            r.start()
        for r in replicas[1:]:
            r.wait_healthy()
        sm = client(replicas[0].port).create_state_machine(
            name="chaos", definition=definition(), roleArn="arn:aws:iam::123456789012:role/x")["stateMachineArn"]

        # baseline: one fault-free execution defines the expected event multiset
        sfn = client(replicas[0].port)
        base = sfn.start_execution(stateMachineArn=sm, name="baseline",
                                   input=json.dumps({"id": "baseline", "items": [1, 2, 3]}))["executionArn"]
        if not wait_done(dsn, [base], 60):
            raise RuntimeError("baseline execution did not finish")
        with psycopg.connect(dsn) as c:
            st = c.execute("SELECT status FROM executions WHERE arn=%s", (base,)).fetchone()[0]
            rows = c.execute("SELECT event_id, type, details_json FROM execution_events WHERE execution_arn=%s "
                             "ORDER BY event_id", (base,)).fetchall()
        assert st == "SUCCEEDED", f"baseline status {st}"
        expected = event_signature(rows)
        print(f"baseline: {len(rows)} events, {sum(v for (t, _), v in expected.items() if t.endswith('StateEntered'))} state entries")

        stop = threading.Event()

        def killer():
            while not stop.is_set():
                time.sleep(rnd.uniform(1.0, 2.5))
                if stop.is_set():
                    return
                live = [r for r in replicas if r.alive()]
                if len(live) < 2:
                    continue
                v = rnd.choice(live)
                v.kill()
                print(f"  SIGKILL replica{v.idx} (kill #{sum(r.kills for r in replicas)})", flush=True)
                time.sleep(rnd.uniform(0.5, 1.5))
                v.start()

        kt = threading.Thread(target=killer, daemon=True)
        kt.start()

        arns, lock = [], threading.Lock()

        def submit(i):
            name = f"chaos-{i}"
            for attempt in range(40):
                live = [r for r in replicas if r.alive()]
                r = rnd.choice(live) if live else replicas[0]
                try:
                    out = client(r.port).start_execution(
                        stateMachineArn=sm, name=name, input=json.dumps({"id": name, "items": [1, 2, 3]}))
                    arn = out["executionArn"]
                    break
                except Exception as e:  # noqa: BLE001
                    if "ExecutionAlreadyExists" in str(e):
                        arn = sm.replace(":stateMachine:", ":execution:") + ":" + name
                        break
                    time.sleep(0.5)
            else:
                raise RuntimeError(f"could not start {name}")
            with lock:
                arns.append(arn)

        t0 = time.time()
        threads = []
        for i in range(args.executions):
            t = threading.Thread(target=submit, args=(i,)); t.start(); threads.append(t)
            time.sleep(args.spacing)
        for t in threads:
            t.join()
        print(f"started {len(arns)} executions in {time.time()-t0:.1f}s")
        finished = wait_done(dsn, arns, args.timeout)
        stop.set(); kt.join(timeout=10)
        for r in replicas:
            if not r.alive():
                r.start()

        failures, lost, dup, bad_status, gaps = [], 0, 0, 0, 0
        with psycopg.connect(dsn) as c:
            stats = dict(c.execute("SELECT status, count(*) FROM executions WHERE arn = ANY(%s) GROUP BY status",
                                   (arns,)).fetchall())
            for arn in arns:
                st = c.execute("SELECT status FROM executions WHERE arn=%s", (arn,)).fetchone()[0]
                rows = c.execute("SELECT event_id, type, details_json FROM execution_events WHERE execution_arn=%s "
                                 "ORDER BY id", (arn,)).fetchall()
                if st != "SUCCEEDED":
                    bad_status += 1; failures.append(f"{arn}: status {st}")
                ids = [r[0] for r in rows]
                if ids != list(range(1, len(ids) + 1)):
                    gaps += 1; failures.append(f"{arn}: event ids not 1..N in insert order: {ids[:30]}")
                if rows and (rows[0][1] != "ExecutionStarted" or (st == "SUCCEEDED" and rows[-1][1] != "ExecutionSucceeded")):
                    failures.append(f"{arn}: bad first/last event {rows[0][1]} / {rows[-1][1]}")
                sig = event_signature(rows)
                missing, extra = expected - sig, sig - expected
                lost += sum(missing.values()); dup += sum(extra.values())
                if missing:
                    failures.append(f"{arn}: MISSING {dict(missing)}")
                if extra:
                    failures.append(f"{arn}: DUPLICATE {dict(extra)}")
            jobs = dict(c.execute("SELECT status, count(*) FROM step_jobs WHERE execution_arn = ANY(%s) GROUP BY status",
                                  (arns,)).fetchall())
        inflight = jobs.get("IN_FLIGHT", 0)
        not_done = sum(v for k, v in jobs.items() if k != "DONE")
        task_calls = sum(Stub.calls[f"chaos-{i}"] for i in range(args.executions))
        dup_calls = sum(max(0, Stub.calls[f"chaos-{i}"] - 1) for i in range(args.executions))
        result = {
            "seed": seed, "executions": len(arns), "replicas": args.replicas, "lease_seconds": args.lease,
            "sigkills": sum(r.kills for r in replicas), "finished_before_timeout": finished,
            "status_counts": stats, "lost_transitions": lost, "duplicate_events": dup,
            "event_gap_executions": gaps, "non_succeeded": bad_status,
            "step_jobs_by_status": jobs, "step_jobs_in_flight": inflight,
            "task_http_calls": task_calls, "task_redeliveries_at_least_once": dup_calls,
        }
        (LOGS / "chaos-result.json").write_text(json.dumps(result, indent=2))
        print(json.dumps(result, indent=2))
        for f in failures[:20]:
            print("FAIL", f)
        ok = finished and lost == 0 and dup == 0 and gaps == 0 and bad_status == 0 and not_done == 0 and not failures
        print("RESULT:", "PASS" if ok else "FAIL", f"(lost transitions = {lost})")
    finally:
        for r in replicas:
            if r.alive():
                r.proc.terminate()
        for r in replicas:
            if r.proc:
                try:
                    r.proc.wait(10)
                except Exception:
                    r.proc.kill()
        stub.shutdown()
        if container:
            subprocess.run(["docker", "rm", "-f", container], capture_output=True)
    sys.exit(0 if ok else 1)


if __name__ == "__main__":
    main()
