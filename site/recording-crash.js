/* Captured from one real 3-replica run (scripts/capture-crash-replay.py, built by scripts/build-crash-recording.py).
   t is seconds since ExecutionStarted. Sources: execution_events, step_jobs polled every 50 ms, and the harness that sent SIGKILL. */
window.RECORDING_CRASH = {
 "machine": "crash-demo",
 "status": "SUCCEEDED",
 "leaseSeconds": 6,
 "reaperIntervalSeconds": 1,
 "taskTimeoutSeconds": 5,
 "taskCalls": [
  {
   "path": "/validate",
   "replica": "replica-2"
  },
  {
   "path": "/charge",
   "replica": "replica-2"
  },
  {
   "path": "/charge",
   "replica": "replica-1"
  },
  {
   "path": "/notify",
   "replica": "replica-3"
  }
 ],
 "events": [
  {
   "id": 1,
   "type": "ExecutionStarted",
   "t": 0.0
  },
  {
   "id": 2,
   "type": "TaskStateEntered",
   "t": 0.13,
   "name": "Validate"
  },
  {
   "id": 3,
   "type": "TaskStateExited",
   "t": 0.13,
   "name": "Validate"
  },
  {
   "id": 4,
   "type": "TaskStateEntered",
   "t": 11.51,
   "name": "Charge"
  },
  {
   "id": 5,
   "type": "TaskStateExited",
   "t": 11.51,
   "name": "Charge"
  },
  {
   "id": 6,
   "type": "TaskStateEntered",
   "t": 11.69,
   "name": "Notify"
  },
  {
   "id": 7,
   "type": "TaskStateExited",
   "t": 11.69,
   "name": "Notify"
  },
  {
   "id": 8,
   "type": "ExecutionSucceeded",
   "t": 11.69
  }
 ],
 "beats": [
  {
   "t": 0.0,
   "src": "execution_events",
   "kind": "start"
  },
  {
   "t": 0.06,
   "src": "step_jobs",
   "kind": "claim",
   "step": "Validate",
   "replica": "replica-2",
   "attempt": 1,
   "leaseUntil": 66.06
  },
  {
   "t": 0.13,
   "src": "execution_events",
   "kind": "event",
   "eventId": 3,
   "type": "TaskStateExited",
   "step": "Validate"
  },
  {
   "t": 0.28,
   "src": "step_jobs",
   "kind": "claim",
   "step": "Charge",
   "replica": "replica-2",
   "attempt": 1,
   "leaseUntil": 11.25
  },
  {
   "t": 1.85,
   "src": "harness",
   "kind": "kill",
   "replica": "replica-2"
  },
  {
   "t": 11.25,
   "src": "step_jobs",
   "kind": "lease_end",
   "step": "Charge"
  },
  {
   "t": 11.35,
   "src": "step_jobs",
   "kind": "reaped",
   "step": "Charge",
   "attempt": 1
  },
  {
   "t": 11.4,
   "src": "step_jobs",
   "kind": "claim",
   "step": "Charge",
   "replica": "replica-1",
   "attempt": 2,
   "leaseUntil": 17.39
  },
  {
   "t": 11.51,
   "src": "execution_events",
   "kind": "event",
   "eventId": 5,
   "type": "TaskStateExited",
   "step": "Charge"
  },
  {
   "t": 11.63,
   "src": "step_jobs",
   "kind": "claim",
   "step": "Notify",
   "replica": "replica-3",
   "attempt": 1,
   "leaseUntil": 77.62
  },
  {
   "t": 11.69,
   "src": "execution_events",
   "kind": "event",
   "eventId": 7,
   "type": "TaskStateExited",
   "step": "Notify"
  },
  {
   "t": 11.69,
   "src": "execution_events",
   "kind": "event",
   "eventId": 8,
   "type": "ExecutionSucceeded",
   "step": null
  }
 ]
};
