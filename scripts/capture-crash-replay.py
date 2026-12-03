#!/usr/bin/env python3
"""Captures the data behind site/recording-crash.js from a real 3-replica run.

Starts Postgres (docker) and three statehelm-app JVMs, runs one execution of a 3-task machine whose
middle task blocks in a local HTTP stub, SIGKILLs the replica that holds the step lease, and records
execution_events plus a poll of step_jobs (status, worker_id, attempt, lease_until). Replica identity
comes from the TCP source port of each task call (lsof), matched to step_jobs.worker_id. Raw output
goes to the path given as argv[1] (JSON). Usage: tests/chaos/.venv/bin/python scripts/capture-crash-replay.py out.json
"""
import json, os, signal, subprocess, sys, threading, time, uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import boto3, psycopg
from botocore.config import Config

ROOT = Path(__file__).resolve().parent.parent
JAR = ROOT / "statehelm-app/target/statehelm-app-0.1.0-SNAPSHOT.jar"
PG_PORT, BASE_PORT, STUB_PORT, LEASE = 55433, 18181, 18199, 6
JAVA = os.path.join(os.environ["JAVA_HOME"], "bin", "java") if os.environ.get("JAVA_HOME") else "java"
T0 = time.time()
calls, pids = [], {}
state = {"slow_calls": 0}
dsn = f"postgresql://statehelm:statehelm@127.0.0.1:{PG_PORT}/statehelm"


def replica_of_port(port):
    out = subprocess.run(["lsof", "-nP", f"-iTCP:{port}", "-sTCP:ESTABLISHED", "-Fp"], capture_output=True, text=True).stdout
    for line in out.split():
        if line.startswith("p") and int(line[1:]) in pids.values():
            return [k for k, v in pids.items() if v == int(line[1:])][0]
    return None


class Stub(BaseHTTPRequestHandler):
    def do_POST(self):
        self.rfile.read(int(self.headers.get("Content-Length", 0) or 0))
        rep = replica_of_port(self.client_address[1])
        with psycopg.connect(dsn, autocommit=True) as c:
            row = c.execute("SELECT worker_id FROM step_jobs WHERE status='IN_FLIGHT' AND state_name=%s",
                            (self.path.strip("/").capitalize(),)).fetchone()
        calls.append({"t": time.time() - T0, "path": self.path, "replica": rep, "worker": row and row[0]})
        if self.path == "/charge" and state["slow_calls"] == 0:
            state["slow_calls"] += 1
            time.sleep(60)  # the replica is killed while this call is open
        out = b'{"ok":true}'
        try:
            self.send_response(200); self.send_header("Content-Length", str(len(out))); self.end_headers(); self.wfile.write(out)
        except Exception:
            pass

    def log_message(self, *a): pass


def main():
    out_path = sys.argv[1]
    name = f"capture-pg-{uuid.uuid4().hex[:6]}"
    subprocess.run(["docker", "run", "-d", "--rm", "--name", name, "-e", "POSTGRES_DB=statehelm", "-e", "POSTGRES_USER=statehelm",
                    "-e", "POSTGRES_PASSWORD=statehelm", "-p", f"127.0.0.1:{PG_PORT}:5432", "postgres:16-alpine"], check=True, capture_output=True)
    procs = {}
    try:
        for _ in range(60):
            if subprocess.run(["docker", "exec", name, "pg_isready", "-U", "statehelm"], capture_output=True).returncode == 0:
                break
            time.sleep(1)
        time.sleep(1)
        ThreadingHTTPServer.daemon_threads = True
        stub = ThreadingHTTPServer(("127.0.0.1", STUB_PORT), Stub)
        threading.Thread(target=stub.serve_forever, daemon=True).start()
        for i in range(3):
            env = dict(os.environ, STATEHELM_AUTH_MODE="DEV_BYPASS", STATEHELM_DB_URL=f"jdbc:postgresql://127.0.0.1:{PG_PORT}/statehelm",
                       STATEHELM_DB_USER="statehelm", STATEHELM_DB_PASSWORD="statehelm")
            p = subprocess.Popen([JAVA, "-Xmx384m", "-jar", str(JAR), f"--server.port={BASE_PORT + i}",
                                  f"--statehelm.engine.lease-seconds={LEASE}", "--statehelm.engine.reaper-interval-seconds=1",
                                  "--statehelm.targets.allow-private-addresses=true"], env=env, stdout=open(f"/private/tmp/claude-501/-Users-gautam-statehelm-statehelm/f0d646c5-b3f2-4f2e-b653-3bd9edd8d43c/scratchpad/cr-replica{i}.log", "wb"), stderr=subprocess.STDOUT)
            procs[f"replica-{i + 1}"] = p; pids[f"replica-{i + 1}"] = p.pid
            import urllib.request
            for _ in range(120):
                try:
                    urllib.request.urlopen(f"http://127.0.0.1:{BASE_PORT + i}/actuator/health", timeout=1); break
                except Exception:
                    time.sleep(0.5)
        sfn = boto3.client("stepfunctions", endpoint_url=f"http://127.0.0.1:{BASE_PORT}", region_name="us-east-1",
                           aws_access_key_id="x", aws_secret_access_key="x", config=Config(inject_host_prefix=False))
        task = lambda p, nxt: {"Type": "Task", "Resource": f"http://127.0.0.1:{STUB_PORT}/{p}", "ResultPath": f"$.{p}", **nxt}
        d = {"StartAt": "Validate", "States": {"Validate": task("validate", {"Next": "Charge"}),
             "Charge": task("charge", {"Next": "Notify", "TimeoutSeconds": 5}), "Notify": task("notify", {"End": True})}}
        sm = sfn.create_state_machine(name="crash-demo", definition=json.dumps(d), roleArn="arn:aws:iam::123456789012:role/x")["stateMachineArn"]

        samples, stop = [], threading.Event()

        def poll():
            last = None
            with psycopg.connect(dsn, autocommit=True) as c:
                while not stop.is_set():
                    rows = c.execute("SELECT id::text, state_name, status, worker_id, attempt, lease_until, NOW() FROM step_jobs ORDER BY created_at").fetchall()
                    snap = [(r[0], r[1], r[2], r[3], r[4], r[5].isoformat() if r[5] else None) for r in rows]
                    if snap != last:
                        samples.append({"t": time.time() - T0, "now": rows[0][6].isoformat() if rows else None,
                                        "jobs": [dict(zip(["id", "state", "status", "worker", "attempt", "lease_until"], s)) for s in snap]})
                        last = snap
                    time.sleep(0.05)
        threading.Thread(target=poll, daemon=True).start()

        arn = sfn.start_execution(stateMachineArn=sm, name="crash-1", input="{}")["executionArn"]
        killed = None
        while killed is None:
            time.sleep(0.05)
            for c in calls:
                if c["path"] == "/charge" and c["replica"]:
                    time.sleep(1.5)  # let it sit in the step for a moment
                    procs[c["replica"]].send_signal(signal.SIGKILL); procs[c["replica"]].wait()
                    killed = {"replica": c["replica"], "t": time.time() - T0}
                    break
        print("killed", killed, flush=True)
        with psycopg.connect(dsn, autocommit=True) as c:
            for _ in range(120):
                if c.execute("SELECT status FROM executions WHERE arn=%s", (arn,)).fetchone()[0] != "RUNNING":
                    break
                time.sleep(0.5)
            time.sleep(0.5); stop.set(); time.sleep(0.2)
            ex = c.execute("SELECT status, started_at, stopped_at FROM executions WHERE arn=%s", (arn,)).fetchone()
            ev = c.execute("SELECT event_id, type, details_json, timestamp FROM execution_events WHERE execution_arn=%s ORDER BY event_id", (arn,)).fetchall()
        json.dump({"lease_seconds": LEASE, "reaper_interval_seconds": 1, "killed": killed, "calls": calls, "samples": samples,
                   "execution": {"status": ex[0], "started_at": ex[1].isoformat(), "stopped_at": ex[2] and ex[2].isoformat()},
                   "events": [{"id": e[0], "type": e[1], "details": e[2], "timestamp": e[3].isoformat()} for e in ev],
                   "t0_epoch": T0}, open(out_path, "w"), indent=1, default=str)
    finally:
        for p in procs.values():
            if p.poll() is None: p.kill()
        subprocess.run(["docker", "rm", "-f", name], capture_output=True)


if __name__ == "__main__":
    main()
