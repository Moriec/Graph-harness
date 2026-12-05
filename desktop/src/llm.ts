import type { CommandReview, MemoryFilter, MemoryHit, MemorySource } from './project-owner-api';
import type { RunCheck, RunTrace, UsageFilter, UsageSummary } from './observability-api';
import type {
  ApplyPatch, ClaimTask, CompleteTask, CreatePreset, GraphChange, GraphLayout, KernelBoard, KernelChanges, KernelGraph,
  KernelMessage, KernelProject, KernelRun, KernelSnapshot, KernelTask, KernelPreset, PresetApplication, PresetPreview, PresetSelection, PublishTask, RunAcceptance,
} from './project-api';

export interface Connection {
  id: string;
  label: string;
  kind: 'CHATGPT_PLUS' | 'OPENAI_API_KEY';
  connected: boolean;
}

export interface Role {
  id: string;
  name: string;
  connectionId: string | null;
  model: string | null;
}

export interface Model {
  id: string;
  label: string;
}

export interface Settings {
  connections: Connection[];
  roles: Role[];
  oauth: { status: 'IDLE' | 'PENDING' | 'ERROR'; message: string | null };
  storagePersistent: boolean;
  storageMessage: string | null;
}

export interface Reply {
  model: string;
  text: string;
  inputTokens: number | null;
  outputTokens: number | null;
}

export type ServiceInput =
  | { mode: 'local' }
  | { mode: 'remote'; label: string; address: string; token: string };

export interface ServiceTarget {
  mode: ServiceInput['mode'];
  label: string;
  address: string;
  id: number;
  needsToken?: boolean;
}

export interface Harness {
  getCommandReviews(targetId: number, id: string): Promise<CommandReview[]>;
  decideCommand(targetId: number, id: string, ticket: string, approve: boolean): Promise<CommandReview>;
  searchMemory(targetId: number, id: string, sessionId: string, filter: MemoryFilter): Promise<MemoryHit[]>;
  getMemorySource(targetId: number, id: string, sessionId: string, findingId: string): Promise<MemorySource>;
  getUsageSummary(targetId: number, filter: UsageFilter): Promise<UsageSummary>;
  getRunChecks(targetId: number, id: string, runId: string): Promise<RunCheck[]>;
  getRunTraces(targetId: number, id: string, runId: string): Promise<RunTrace[]>;
  getServiceTarget(): Promise<ServiceTarget>;
  selectService(input: ServiceInput): Promise<ServiceTarget>;
  createKernelPreset(targetId: number, body: CreatePreset): Promise<KernelPreset>;
  listKernelPresets(targetId: number): Promise<KernelPreset[]>;
  previewKernelPreset(targetId: number, id: string, selection: PresetSelection): Promise<PresetPreview>;
  applyKernelPreset(targetId: number, id: string, body: PresetApplication): Promise<KernelGraph>;
  listKernelProjects(targetId: number): Promise<KernelProject[]>;
  openKernelProject(targetId: number, directory: string): Promise<KernelProject>;
  getKernelSnapshot(targetId: number, id: string): Promise<KernelSnapshot>;
  getKernelChanges(targetId: number, id: string, cursor: string): Promise<KernelChanges>;
  getKernelMessages(targetId: number, id: string, sessionId: string): Promise<KernelMessage[]>;
  startKernelRun(targetId: number, id: string, commandId: string, goal: string): Promise<KernelRun>;
  getKernelAcceptance(targetId: number, id: string, runId: string): Promise<RunAcceptance>;
  applyKernelPatch(targetId: number, id: string, runId: string, body: ApplyPatch): Promise<{ state: string; message?: string }>;
  executeKernelTurn(targetId: number, id: string, sessionId: string, commandId: string, text: string): Promise<{ state: string }>;
  openKernelPersonal(targetId: number): Promise<KernelProject>;
  getKernelBoard(targetId: number, id: string): Promise<KernelBoard>;
  saveKernelGraph(targetId: number, id: string, graph: GraphChange): Promise<KernelGraph>;
  saveKernelPosition(targetId: number, id: string, agentId: string, commandId: string,
    position: { x: number; y: number }): Promise<GraphLayout>;
  publishKernelTask(targetId: number, id: string, runId: string, task: PublishTask): Promise<KernelTask>;
  claimKernelTask(targetId: number, id: string, taskId: string, body: ClaimTask): Promise<KernelTask>;
  completeKernelTask(targetId: number, id: string, taskId: string, body: CompleteTask): Promise<KernelTask>;
  getBackendHealth(): Promise<boolean>;
  forTarget(targetId: number): LlmOperations;
}

export interface LlmOperations {
  getLlmSettings(): Promise<Settings>;
  addOpenAiConnection(input: { label: string; apiKey: string }): Promise<Connection>;
  removeLlmConnection(id: string): Promise<void>;
  startChatGptSignIn(): Promise<void>;
  cancelChatGptSignIn(): Promise<void>;
  forgetChatGptRegistration(): Promise<void>;
  listLlmModels(id: string): Promise<Model[]>;
  saveLlmRole(id: string, input: Omit<Role, 'id'>): Promise<Role>;
  deleteLlmRole(id: string): Promise<void>;
  respondAsLlmRole(id: string, input: { prompt: string }): Promise<Reply>;
  testLlmRole(id: string): Promise<Reply>;
}

declare global {
  interface Window {
    harness?: Harness;
  }
}

export const chatGptConnectionId = 'chatgpt-plus';

export function connectionName(connection: Connection) {
  return connection.kind === 'CHATGPT_PLUS'
    ? connection.label
    : `${connection.label} · API-ключ OpenAI`;
}

export function errorMessage(error: unknown, fallback: string) {
  if (!(error instanceof Error)) return fallback;
  return error.message.replace(/^Error invoking remote method '[^']+': (?:Error: )?/, '').trim() || fallback;
}
