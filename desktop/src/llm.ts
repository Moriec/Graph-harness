import type {
  AgentConfiguration, AgentTemplate, AgentTemplateAdd, AgentTemplateEdit, AgentTemplatePreview, AgentTemplateSelection,
} from './agent-template-api';
import type { McpServer, McpTool } from './project-mcp-api';
import type { Delegation, DelegationInput, GraphDelegationInput } from './delegation-api';
import type { DocumentCatalog, DocumentEdit, DocumentVersion } from './project-document-api';
import type { WorkDecisions } from './project-owner-api';
import type { SessionWork } from './graph-activity';
import type { CalendarProposal, CommandReview, MemoryFilter, MemoryHit, MemoryProposal, MemorySource, OwnerCalendarEvent } from './project-owner-api';
import type { RunCheck, RunTrace, UsageFilter, UsageSummary } from './observability-api';
import type {
  ApplyPatch, ClaimTask, CompleteTask, ComparisonInput, ComparisonPlan, ComparisonReport, ComparisonSummary, CreatePreset, GraphChange, GraphLayout, KernelBoard, KernelChanges, KernelGraph,
  KernelMessage, KernelProject, KernelRun, KernelSession, KernelSnapshot, KernelTask, KernelPreset, PresetApplication, PresetPreview, PresetSelection, PresetVersion, KernelComparison, PublishTask, RunAcceptance,
} from './project-api';

export const apiKeyProviders = {
  OPENAI: 'OpenAI',
  ANTHROPIC: 'Anthropic',
  GEMINI: 'Gemini',
  ZAI: 'Z.AI (GLM)',
} as const;

export type ApiKeyProvider = keyof typeof apiKeyProviders;

export interface Connection {
  id: string;
  label: string;
  kind: 'CHATGPT_PLUS' | `${ApiKeyProvider}_API_KEY`;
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
  reasoningEfforts?: string[];
  defaultReasoningEffort?: string;
}

export interface Settings {
  connections: Connection[];
  roles: Role[];
  oauth: {
    status: 'IDLE' | 'PENDING' | 'ERROR';
    message: string | null;
    verificationUrl: string | null;
    userCode: string | null;
  };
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

export interface BudgetInput {
  expectedVersion: number;
  tokenLimit: number | null;
  moneyLimit: { currency: string; amountMicros: number } | null;
}
export interface BudgetView {
  policy: BudgetInput;
  remaining: { tokens: number | null; money: number | null };
}

export interface TelegramStatus {
  configured: boolean;
  bound: boolean;
  botUsername: string | null;
  modelReplies: boolean;
  managedExternally: boolean;
}

export interface TelegramReplacement { confirmationId: string; botUsername: string }

export interface TelegramBinding { code: string; expiresAt: string }

export interface CalendarConnection {
  connected: boolean;
  managedExternally: boolean;
  clientConfigured: boolean;
  signingIn: boolean;
  error?: string;
}

export interface Harness {
  getCalendarConnection(targetId: number): Promise<CalendarConnection>;
  connectCalendar(targetId: number): Promise<void>;
  getTelegramStatus(targetId: number): Promise<TelegramStatus>;
  configureTelegram(targetId: number, token: string): Promise<TelegramStatus>;
  configureTelegramFile(targetId: number): Promise<TelegramStatus | null>;
  previewTelegramReplacement(targetId: number, token: string): Promise<TelegramReplacement>;
  previewTelegramReplacementFile(targetId: number): Promise<TelegramReplacement | null>;
  confirmTelegramReplacement(targetId: number, confirmationId: string): Promise<TelegramStatus>;
  createTelegramBinding(targetId: number): Promise<TelegramBinding>;
  listProjectMcpServers(targetId: number, project: string): Promise<McpServer[]>;
  registerProjectMcpServer(targetId: number, project: string, server: McpServer): Promise<McpTool[]>;
  discoverProjectMcpTools(targetId: number, project: string, serverId: string): Promise<McpTool[]>;
  listAgentTemplates(targetId: number): Promise<AgentTemplate[]>;
  createAgentTemplate(targetId: number, configuration: AgentConfiguration): Promise<AgentTemplate>;
  editAgentTemplate(targetId: number, id: string, input: AgentTemplateEdit): Promise<AgentTemplate>;
  removeAgentTemplate(targetId: number, id: string, version: number): Promise<void>;
  previewAgentTemplate(targetId: number, project: string, selection: AgentTemplateSelection): Promise<AgentTemplatePreview>;
  addAgentTemplate(targetId: number, project: string, input: AgentTemplateAdd): Promise<KernelGraph>;
  getGatewayBudget(targetId: number, id: string, runId: string | null): Promise<BudgetView | null>;
  saveGatewayBudget(targetId: number, id: string, runId: string | null, policy: BudgetInput): Promise<{ version: number }>;
  registerComparisonBudget(targetId: number, id: string, runId: string): Promise<void>;
  getWorkDecisions(targetId: number, project: string): Promise<WorkDecisions>;
  getCommandReview(targetId: number, project: string, ticket: string): Promise<CommandReview>;
  getCommandReviews(targetId: number, id: string): Promise<CommandReview[]>;
  decideCommand(targetId: number, id: string, ticket: string, approve: boolean): Promise<CommandReview>;
  getMemoryProposals(targetId: number, id: string, sessionId: string): Promise<MemoryProposal[]>;
  confirmMemoryProposal(targetId: number, id: string, sessionId: string, proposalId: string): Promise<MemoryHit['finding']>;
  skipMemoryProposal(targetId: number, id: string, sessionId: string, proposalId: string): Promise<null>;
  forgetMemoryProposal(targetId: number, id: string, sessionId: string, proposalId: string): Promise<null>;
  getSavedConversationMemory(targetId: number, id: string, sessionId: string): Promise<MemoryHit['finding'][]>;
  deletePersonalSession(targetId: number, id: string, sessionId: string, commandId: string, forgetMemoryIds: string[]): Promise<{ deletedSessionId: string; personalSessionId: string }>;
  searchMemory(targetId: number, id: string, sessionId: string, filter: MemoryFilter): Promise<MemoryHit[]>;
  getMemorySource(targetId: number, id: string, sessionId: string, findingId: string): Promise<MemorySource>;
  getUsageSummary(targetId: number, filter: UsageFilter): Promise<UsageSummary>;
  getRunChecks(targetId: number, id: string, runId: string): Promise<RunCheck[]>;
  getRunTraces(targetId: number, id: string, runId: string): Promise<RunTrace[]>;
  getServiceTarget(): Promise<ServiceTarget>;
  selectService(input: ServiceInput): Promise<ServiceTarget>;
  createKernelPreset(targetId: number, body: CreatePreset): Promise<KernelPreset>;
  getKernelPreset(targetId: number, id: string, version: number): Promise<KernelPreset>;
  renameKernelPreset(targetId: number, id: string, name: string): Promise<KernelPreset>;
  saveKernelPresetVersion(targetId: number, id: string, body: PresetVersion): Promise<KernelPreset>;
  listKernelComparisons(targetId: number, id: string): Promise<ComparisonSummary[]>;
  previewKernelComparison(targetId: number, id: string, body: ComparisonInput): Promise<ComparisonPlan>;
  startKernelComparison(targetId: number, id: string, body: ComparisonInput): Promise<KernelComparison>;
  getKernelComparison(targetId: number, id: string, comparisonId: string): Promise<ComparisonReport>;
  listKernelPresets(targetId: number): Promise<KernelPreset[]>;
  previewKernelPreset(targetId: number, id: string, selection: PresetSelection): Promise<PresetPreview>;
  allowPresetConnection(targetId: number, project: string, connectionId: string): Promise<null>;
  applyKernelPreset(targetId: number, id: string, body: PresetApplication): Promise<KernelGraph>;
  listKernelProjects(targetId: number): Promise<KernelProject[]>;
  removeKernelProject(targetId: number, id: string): Promise<void>;
  chooseKernelFolder(targetId: number): Promise<KernelProject | null>;
  createKernelProject(targetId: number, name: string, commandId: string): Promise<KernelProject>;
  openKernelProject(targetId: number, directory: string): Promise<KernelProject>;
  getKernelSnapshot(targetId: number, id: string): Promise<KernelSnapshot>;
  getKernelChanges(targetId: number, id: string, cursor: string): Promise<KernelChanges>;
  getKernelMessages(targetId: number, id: string, sessionId: string): Promise<KernelMessage[]>;
  startKernelRun(targetId: number, id: string, commandId: string, goal: string, criteria?: string[]): Promise<KernelRun>;
  startDelegation(targetId: number, id: string, runId: string, input: DelegationInput): Promise<Delegation>;
  startGraphDelegation(targetId: number, id: string, runId: string, input: GraphDelegationInput): Promise<Delegation>;
  retryGraphDelegation(targetId: number, id: string, runId: string, commandId: string): Promise<Delegation>;
  getDelegation(targetId: number, id: string, runId: string): Promise<Delegation>;
  getKernelAcceptance(targetId: number, id: string, runId: string): Promise<RunAcceptance>;
  applyKernelPatch(targetId: number, id: string, runId: string, body: ApplyPatch): Promise<{ state: string; message?: string }>;
  executeKernelTurn(targetId: number, id: string, sessionId: string, commandId: string, text: string): Promise<{ state: string }>;
  openKernelPersonal(targetId: number): Promise<KernelProject>;
  createKernelPersonalSession(targetId: number, id: string, commandId: string): Promise<KernelSession>;
  getCalendarProposals(targetId: number, sessionId: string): Promise<CalendarProposal[]>;
  confirmCalendarProposal(targetId: number, id: string, sessionId: string): Promise<OwnerCalendarEvent>;
  getSessionWork(targetId: number, id: string, sessionId: string): Promise<SessionWork>;
  getKernelBoard(targetId: number, id: string): Promise<KernelBoard>;
  getProjectDocuments(targetId: number, id: string): Promise<DocumentCatalog>;
  getProjectDocument(targetId: number, id: string, skill: string | null): Promise<DocumentVersion>;
  saveProjectDocument(targetId: number, id: string, edit: DocumentEdit): Promise<DocumentVersion>;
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
  addApiKeyConnection(input: { provider: ApiKeyProvider; label: string; apiKey: string }): Promise<Connection>;
  openChatGptDevicePage(): Promise<void>;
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

const providerByKind = {
  OPENAI_API_KEY: apiKeyProviders.OPENAI,
  ANTHROPIC_API_KEY: apiKeyProviders.ANTHROPIC,
  GEMINI_API_KEY: apiKeyProviders.GEMINI,
  ZAI_API_KEY: apiKeyProviders.ZAI,
};

export function connectionName(connection: Connection) {
  return connection.kind === 'CHATGPT_PLUS'
    ? connection.label
    : `${connection.label} · ${providerByKind[connection.kind]}`;
}

export function errorMessage(error: unknown, fallback: string) {
  if (!(error instanceof Error)) return fallback;
  const message = error.message.replace(/^Error invoking remote method '[^']+': (?:Error: )?/, '').trim();
  const internalId = /\b[\da-f]{8}-(?:[\da-f]{4}-){3}[\da-f]{12}\b/i;
  if (internalId.test(message) || /^(?:\{|\[)|\bHARNESS_[A-Z_]+/.test(message)) return fallback;
  return message || fallback;
}
