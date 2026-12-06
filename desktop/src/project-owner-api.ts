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
  verification?: { attempt: number; patchVersion: number; criteriaVersion: number } | null;
  graphRevision: number;
  policyVersion: number;
  state: string;
  reason: string;
}

export type MemoryFilter = { query: string } | { id: string } | { taskId: string };

export interface MemoryProposal {
  id: string;
  targetFindingId?: string | null;
  sessionId: string;
  messageId: string;
  kind: string;
  text: string;
  taskId: string | null;
}

export interface MemoryHit {
  finding: {
    id: string;
    kind: string;
    text: string;
    taskId: string | null;
    sourceSessionId: string | null;
    sourceMessageId: string | null;
    sourceUrl: string | null;
    confirmedAt: string;
  };
  score: number | null;
}

export interface MemorySource {
  projectId: string;
  sessionId: string;
  message: { id: string; role: string; text: string };
}

export interface CalendarProposal {
  id: string;
  summary: string;
  startsAt: string;
  endsAt: string;
  zone: string;
  expiresAt: string;
  state: 'waiting_for_owner';
}

export interface OwnerCalendarEvent {
  id: string;
  summary: string;
  start: string;
  end: string;
  zone: string | null;
}
