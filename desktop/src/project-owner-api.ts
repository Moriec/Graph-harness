export interface PendingCommand {
  id: string;
  runId: string;
  agentId: string;
  sessionId: string;
  taskId: string | null;
  scriptPreview: string;
}

export interface PendingPatch {
  runId: string;
  roundId: string;
  patchVersion: number;
  criteriaVersion: number;
}

export interface WorkDecisions {
  commands: PendingCommand[];
  patches: PendingPatch[];
}

export interface CommandReview {
  id: string;
  scope: {
    projectId: string;
    runId: string;
    sessionId: string;
    agentId: string;
    taskId?: string | null;
  };
  operation: { shell: string; cwd: string; script: string };
  graphRevision: number;
  policyVersion: number;
  state: string;
  reason: string;
}

export type MemoryFilter = { query: string } | { id: string } | { taskId: string };

export interface MemoryHit {
  finding: {
    id: string;
    kind: string;
    text: string;
    taskId: string | null;
    sourceSessionId: string;
    sourceMessageId: string;
    confirmedAt: string;
  };
  score: number | null;
}

export interface MemorySource {
  projectId: string;
  sessionId: string;
  message: { id: string; role: string; text: string };
}
