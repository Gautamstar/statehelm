/** Thin client for the AWS JSON 1.0 Step Functions RPC endpoint (POST /). */

export interface StateMachineSummary { stateMachineArn: string; name: string; type?: string; creationDate?: number | string }
export interface ExecutionSummary { executionArn: string; name: string; status: string; startDate?: number | string; stopDate?: number | string }

export class ApiError extends Error {
  constructor(public code: string, message: string) {
    super(message);
  }
}

const base = (): string => (import.meta.env.BASE_URL === './' ? '' : import.meta.env.BASE_URL.replace(/\/$/, ''));

export async function rpc<T>(action: string, body: object, fetchFn: typeof fetch = fetch): Promise<T> {
  const res = await fetchFn(`${base()}/`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-amz-json-1.0', 'X-Amz-Target': `AWSStepFunctions.${action}` },
    body: JSON.stringify(body),
  });
  const text = await res.text();
  const json = text ? JSON.parse(text) : {};
  if (!res.ok) {
    const code = String(json.__type ?? 'Error').split('#').pop() ?? 'Error';
    throw new ApiError(code, json.message ?? json.Message ?? `HTTP ${res.status}`);
  }
  return json as T;
}

export const listStateMachines = async () =>
  (await rpc<{ stateMachines: StateMachineSummary[] }>('ListStateMachines', { maxResults: 100 })).stateMachines ?? [];

export const describeStateMachine = (stateMachineArn: string) =>
  rpc<{ name: string; definition: string; stateMachineArn: string }>('DescribeStateMachine', { stateMachineArn });

export const listExecutions = async (stateMachineArn: string) =>
  (await rpc<{ executions: ExecutionSummary[] }>('ListExecutions', { stateMachineArn, maxResults: 50 })).executions ?? [];

export const startExecution = (stateMachineArn: string, input: string) =>
  rpc<{ executionArn: string; startDate?: number }>('StartExecution', { stateMachineArn, input });

/** SSE URL for an execution (contract: docs/architecture.md, SSE event stream). */
export const eventsUrl = (executionArn: string) => `${base()}/api/executions/${encodeURIComponent(executionArn)}/events`;
