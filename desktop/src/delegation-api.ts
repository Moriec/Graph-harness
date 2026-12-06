import type { GraphAgent } from './project-api';

export interface DelegationInput {
  commandId: string;
  agentId: string;
  checkScript: string;
}

export interface Delegation {
  state: 'idle' | 'queued' | 'developing' | 'checking' | 'passed' | 'failed' | 'interrupted';
  commandId: string | null;
  agentId: string | null;
  checkScript: string | null;
  sessionId: string | null;
  taskId: string | null;
  attempt: number;
  patchVersion: number | null;
  criteriaVersion: number | null;
  exitCode: number | null;
  output: string | null;
  reason: string | null;
}

export function canDevelop(agent: GraphAgent) {
  return Boolean(agent.route?.connectionId && agent.route.model &&
    agent.permissions?.includes('file_read') && agent.permissions.includes('file_edit'));
}

export function isDelegationActive(state: Delegation['state']) {
  return state === 'queued' || state === 'developing' || state === 'checking';
}
