/* Recorded from one real run of the built-in demo-parallel-catch machine (input {"amount":150}).
   Event ids, types and state names are the engine's own GetExecutionHistory output; t is seconds since ExecutionStarted. */
window.RECORDING = {
 "machine": "demo-parallel-catch",
 "status": "SUCCEEDED",
 "events": [
  {
   "id": 1,
   "type": "ExecutionStarted",
   "t": 0.0
  },
  {
   "id": 2,
   "type": "ParallelStateEntered",
   "t": 0.221,
   "name": "Fan"
  },
  {
   "id": 3,
   "type": "TaskStateEntered",
   "t": 0.476,
   "name": "Fast"
  },
  {
   "id": 4,
   "type": "TaskStateExited",
   "t": 0.476,
   "name": "Fast"
  },
  {
   "id": 5,
   "type": "TaskStateEntered",
   "t": 0.477,
   "name": "Boom"
  },
  {
   "id": 6,
   "type": "TaskFailed",
   "t": 0.477,
   "name": "Boom",
   "error": "States.TaskFailed"
  },
  {
   "id": 7,
   "type": "ParallelFailed",
   "t": 0.477,
   "name": "Fan",
   "error": "States.TaskFailed"
  },
  {
   "id": 8,
   "type": "ParallelStateExited",
   "t": 0.477,
   "name": "Fan"
  },
  {
   "id": 9,
   "type": "PassStateEntered",
   "t": 0.64,
   "name": "Recovered"
  },
  {
   "id": 10,
   "type": "PassStateExited",
   "t": 0.64,
   "name": "Recovered"
  },
  {
   "id": 11,
   "type": "SucceedStateEntered",
   "t": 0.854,
   "name": "Done"
  },
  {
   "id": 12,
   "type": "SucceedStateExited",
   "t": 0.854,
   "name": "Done"
  },
  {
   "id": 13,
   "type": "ExecutionSucceeded",
   "t": 0.854
  }
 ]
};
