#!/usr/bin/env python3
"""Turns the raw JSON from capture-crash-replay.py into site/recording-crash.js.
Every beat is read from the captured step_jobs polls and execution_events, except the SIGKILL,
which comes from the capture harness.
Usage: python3 scripts/build-crash-recording.py raw.json site/recording-crash.js"""
import json, sys
from datetime import datetime

raw = json.load(open(sys.argv[1]))
P = datetime.fromisoformat
start = P(raw["execution"]["started_at"])
rel = lambda s: round((P(s) - start).total_seconds(), 2)
rep_of = {c["worker"]: c["replica"] for c in raw["calls"] if c["replica"]}
# offset between the harness clock and the database clock, from one sample that carries both
off = raw["samples"][1]["t"] - (P(raw["samples"][1]["now"]) - start).total_seconds()

beats = [{"t": 0.0, "src": "execution_events", "kind": "start"}]
prev = {}
for s in raw["samples"]:
    for j in s["jobs"]:
        old = prev.get(j["id"])
        sig = (j["status"], j["attempt"])
        if old != sig:
            t = rel(s["now"])
            if j["status"] == "IN_FLIGHT" and j["attempt"] != (old or (None, 0))[1]:
                b = {"t": t, "src": "step_jobs", "kind": "claim", "step": j["state"],
                     "replica": rep_of.get(j["worker"]), "attempt": j["attempt"]}
                if j["lease_until"]:
                    b["leaseUntil"] = rel(j["lease_until"])
                beats.append(b)
            elif j["status"] == "PENDING" and old and old[0] == "IN_FLIGHT":
                beats.append({"t": t, "src": "step_jobs", "kind": "reaped", "step": j["state"], "attempt": j["attempt"]})
        prev[j["id"]] = sig

beats.append({"t": round(raw["killed"]["t"] - off, 2), "src": "harness", "kind": "kill", "replica": raw["killed"]["replica"]})
for e in raw["events"]:
    if e["type"] in ("TaskStateExited", "ExecutionSucceeded"):
        beats.append({"t": rel(e["timestamp"]), "src": "execution_events", "kind": "event",
                      "eventId": e["id"], "type": e["type"], "step": e["details"].get("name")})
first_charge = [b for b in beats if b["kind"] == "claim" and b["step"] == "Charge" and b["attempt"] == 1][0]
beats.append({"t": first_charge["leaseUntil"], "src": "step_jobs", "kind": "lease_end", "step": "Charge"})
beats.sort(key=lambda b: b["t"])

out = {"machine": "crash-demo", "status": raw["execution"]["status"], "leaseSeconds": raw["lease_seconds"],
       "reaperIntervalSeconds": raw["reaper_interval_seconds"], "taskTimeoutSeconds": 5,
       "taskCalls": [{"path": c["path"], "replica": c["replica"]} for c in raw["calls"]],
       "events": [{"id": e["id"], "type": e["type"], "t": rel(e["timestamp"]),
                   **({"name": e["details"]["name"]} if "name" in e["details"] else {})} for e in raw["events"]],
       "beats": beats}
header = ("/* Captured from one real 3-replica run (scripts/capture-crash-replay.py, built by scripts/build-crash-recording.py).\n"
          "   t is seconds since ExecutionStarted. Sources: execution_events, step_jobs polled every 50 ms, and the harness that sent SIGKILL. */\n")
open(sys.argv[2], "w").write(header + "window.RECORDING_CRASH = " + json.dumps(out, indent=1) + ";\n")
