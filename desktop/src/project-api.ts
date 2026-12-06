import type { McpServer } from './project-mcp-api';
import { agentTemplatesApi } from './agent-template-api';
import type { AgentTemplateAdd, AgentTemplateSelection } from './agent-template-api';
import type { BudgetInput, Harness } from './llm';
import type { DocumentEdit } from './project-document-api';
import type { DelegationInput, GraphDelegationInput } from './delegation-api';
import type { MemoryFilter } from './project-owner-api';

export interface KernelProject {
  id: string;
  kind: 'personal' | 'repository';
  directory: string | null;
  personalSessionId: string | null;
}
export interface KernelRun { id: string; goal: string; criteria?: string[]; entrySessionId: string; responsibleAgentId: string; gitBase?: string | null; }
export interface KernelSession { id: string; runId: string | null; agentId: string; }
export interface KernelEvent { cursor: string; type: string; data?: unknown; }
export interface KernelMessage { id: string; role: string; text: string; }
export interface GraphAgent {
  id: string;
  name: string;
  model?: string;
  route?: { connectionId?: string; model?: string; effort?: string; [option: string]: unknown };
  instructions?: string;
  permissions?: string[];
  fileRoots?: string[] | null;
  skillRefs?: string[];
  mcpRefs?: string[];
  [setting: string]: unknown;
}
export interface GraphLink {
  fromAgentId: string;
  toAgentId: string;
  permissions?: string[];
  [setting: string]: unknown;
}
export interface GraphLayout { agentId: string; x: number; y: number; }
export interface KernelGraph {
  revision: number;
  entryAgentId: string | null;
  agents: GraphAgent[];
  links: GraphLink[];
  rules?: Record<string, unknown> | null;
  sourcePreset?: PresetSelection | null;
}
export interface GraphChange extends Omit<KernelGraph, 'revision'> { commandId: string; expectedRevision: number; }
export interface KernelSnapshot {
  project: KernelProject;
  graph: KernelGraph;
  layout: GraphLayout[];
  runs: KernelRun[];
  sessions: KernelSession[];
  cursor: string;
}
export type KernelChanges =
  | { page: { nextCursor: string; events: KernelEvent[] } }
  | { snapshot: KernelSnapshot };

export interface KernelTask {
  id: string;
  runId: string;
  title: string;
  expectedResult: string;
  authorAgentId: string;
  authorSessionId: string;
  targetAgentId: string | null;
  assigneeAgentId: string | null;
  sessionId: string | null;
  dependencies: string[];
  status: 'open' | 'accepted' | 'completed' | 'failed' | 'stopped';
  transferToAgentId: string | null;
  result: string | null;
}

export interface KernelBoard { tasks: KernelTask[]; cursor: string; }

export interface PublishTask {
  commandId: string;
  title: string;
  expectedResult: string;
  authorSessionId: string;
  targetAgentId?: string;
}

export interface PresetConfiguration extends Pick<KernelGraph, 'entryAgentId' | 'agents' | 'links'> {
  rules?: Record<string, unknown> | null;
}
export interface KernelPreset {
  id: string; name: string; version: number; builtIn: boolean; configuration: PresetConfiguration;
}
export interface CreatePreset {
  commandId: string;
  name: string;
  sourcePreset?: PresetSelection;
  sourceProjectId?: string;
  configuration?: PresetConfiguration;
}
export interface PresetVersion { expectedVersion: number; configuration: PresetConfiguration; }
export interface PresetSelection { presetId: string; version: number; }
export interface PresetPreview {
  before: KernelGraph; after: KernelGraph;
  unresolved: { agentId: string; type: string; key: string }[];
}
export interface PresetApplication {
  commandId: string; selection: PresetSelection; expectedRevision: number; confirmed: true;
}

export interface AcceptancePair { patchVersion: number; criteriaVersion: number; }
export interface RunAcceptance {
  admission: string;
  reviewedPair?: AcceptancePair | null;
  criteria: { version: number; items: { id: string; expected: string; method: string }[] }[];
  patches: { version: number; base: string; branch: string; contentHash: string; diff: string; authorIds: string[] }[];
  reports: { pair: AcceptancePair; criterionId: string; checkId: string; status: string; observation: string; artifactRef?: string }[];
  rounds: {
    id: string; pair: AcceptancePair; threshold: number; state: string;
    reviewers: { agentId: string; sessionId: string }[];
    votes: { agentId: string; sessionId: string; decision: string; reason: string; author: boolean }[];
  }[];
  application: { id: string; pair: AcceptancePair; roundId: string | null; state: string; message: string } | null;
}

export interface ApplyPatch {
  commandId: string;
  pair: AcceptancePair;
  roundId: string | null;
  confirmed: true;
}

export interface ComparisonScenario {
  goal: string;
  base: string;
  standVersion: string;
  initialContext: string[];
  criteria: { id: string; expected: string; method: string }[];
}
export interface ComparisonBudget { tokens?: number | null; costMicros?: number | null; currency?: string | null; }
export interface ComparisonInput {
  commandId: string;
  left: PresetSelection;
  right: PresetSelection;
  scenario: ComparisonScenario;
  perSide: ComparisonBudget;
}
export interface ComparisonLabel { selection: PresetSelection; name: string; }
export interface ComparisonSummary {
  id: string;
  goal: string;
  left: ComparisonLabel;
  right: ComparisonLabel;
}
export interface ComparisonPlan {
  scenario: ComparisonScenario;
  left: ComparisonLabel;
  right: ComparisonLabel;
  perSide: ComparisonBudget;
  total: ComparisonBudget;
  memoryBaselineSequence: number;
}
export interface ComparisonSide { runId: string; entrySessionId: string; graph: KernelGraph; }
export interface KernelComparison {
  id: string;
  projectId: string;
  plan: ComparisonPlan;
  left: ComparisonSide;
  right: ComparisonSide;
}
export interface ComparisonResult {
  runId: string;
  patchVersion: number | null;
  observations: { criterionId: string; status: string; observation: string | null; artifactRef: string | null }[];
  reviewState: string | null;
  application: RunAcceptance['application'];
  budgetState: 'registration_required' | 'registered';
  turnState: string | null;
  usage: {
    gatewayTurns: number;
    measuredInput: number;
    measuredCachedInput: number;
    measuredOutput: number;
    inputTokens: number | null;
    cachedInputTokens: number | null;
    outputTokens: number | null;
    models: string[];
  };
  workMs?: number | null;
  waitMs?: number | null;
  turnTiming?: { durationMs: number; measuredTurns: number; tracedTurns: number } | null;
  costMicros: number | null;
}
export interface ComparisonReport {
  comparison: KernelComparison;
  left: ComparisonResult;
  right: ComparisonResult;
}

export type ClaimTask = { commandId: string; agentId: string; };
export type CompleteTask = { commandId: string; sessionId: string; result: string; };

export function projectApi(api: Harness, targetId: number) {
  return {
    llm: api.forTarget(targetId),
    list: () => api.listKernelProjects(targetId),
    remove: (id: string) => api.removeKernelProject(targetId, id),
    presets: () => api.listKernelPresets(targetId),
    createPreset: (body: CreatePreset) => api.createKernelPreset(targetId, body),
    preset: (id: string, version: number) => api.getKernelPreset(targetId, id, version),
    renamePreset: (id: string, name: string) => api.renameKernelPreset(targetId, id, name),
    savePresetVersion: (id: string, body: PresetVersion) => api.saveKernelPresetVersion(targetId, id, body),
    chooseFolder: () => api.chooseKernelFolder(targetId),
    create: (name: string, commandId: string) => api.createKernelProject(targetId, name, commandId),
    open: (directory: string) => api.openKernelProject(targetId, directory),
    openPersonal: () => api.openKernelPersonal(targetId),
    calendarProposals: (sessionId: string) => api.getCalendarProposals(targetId, sessionId),
    confirmCalendarProposal: (id: string, sessionId: string) => api.confirmCalendarProposal(targetId, id, sessionId),
    forProject: (id: string) => ({
      createPersonalSession: (commandId: string) => api.createKernelPersonalSession(targetId, id, commandId),
      listMcpServers: () => api.listProjectMcpServers(targetId, id),
      registerMcpServer: (server: McpServer) => api.registerProjectMcpServer(targetId, id, server),
      discoverMcpTools: (serverId: string) => api.discoverProjectMcpTools(targetId, id, serverId),
      templates: agentTemplatesApi(api, targetId),
      previewAgentTemplate: (selection: AgentTemplateSelection) => api.previewAgentTemplate(targetId, id, selection),
      addAgentTemplate: (input: AgentTemplateAdd) => api.addAgentTemplate(targetId, id, input),
      readBudget: (runId: string | null) => api.getGatewayBudget(targetId, id, runId),
      saveBudget: (runId: string | null, policy: BudgetInput) => api.saveGatewayBudget(targetId, id, runId, policy),
      registerComparisonBudget: (runId: string) => api.registerComparisonBudget(targetId, id, runId),
      previewPreset: (selection: PresetSelection) => api.previewKernelPreset(targetId, id, selection),
      comparisons: () => api.listKernelComparisons(targetId, id),
      previewComparison: (input: ComparisonInput) => api.previewKernelComparison(targetId, id, input),
      startComparison: (input: ComparisonInput) => api.startKernelComparison(targetId, id, input),
      comparison: (comparisonId: string) => api.getKernelComparison(targetId, id, comparisonId),
      allowPresetConnection: (connectionId: string) => api.allowPresetConnection(targetId, id, connectionId),
      applyPreset: (body: PresetApplication) => api.applyKernelPreset(targetId, id, body),
      workDecisions: () => api.getWorkDecisions(targetId, id),
      commandReview: (ticket: string) => api.getCommandReview(targetId, id, ticket),
      commandReviews: () => api.getCommandReviews(targetId, id),
      decideCommand: (ticket: string, approve: boolean) => api.decideCommand(targetId, id, ticket, approve),
      memoryProposals: (sessionId: string) => api.getMemoryProposals(targetId, id, sessionId),
      confirmMemoryProposal: (sessionId: string, proposalId: string) => api.confirmMemoryProposal(targetId, id, sessionId, proposalId),
      skipMemoryProposal: (sessionId: string, proposalId: string) => api.skipMemoryProposal(targetId, id, sessionId, proposalId),
      forgetMemoryProposal: (sessionId: string, proposalId: string) => api.forgetMemoryProposal(targetId, id, sessionId, proposalId),
      savedConversationMemory: (sessionId: string) => api.getSavedConversationMemory(targetId, id, sessionId),
      deletePersonalSession: (sessionId: string, commandId: string, forgetMemoryIds: string[]) =>
        api.deletePersonalSession(targetId, id, sessionId, commandId, forgetMemoryIds),
      searchMemory: (sessionId: string, filter: MemoryFilter) => api.searchMemory(targetId, id, sessionId, filter),
      memorySource: (sessionId: string, findingId: string) => api.getMemorySource(targetId, id, sessionId, findingId),
      usage: (runId: string) => api.getUsageSummary(targetId, { projectId: id, runId }),
      checks: (runId: string) => api.getRunChecks(targetId, id, runId),
      traces: (runId: string) => api.getRunTraces(targetId, id, runId),
      snapshot: () => api.getKernelSnapshot(targetId, id),
      changes: (cursor: string) => api.getKernelChanges(targetId, id, cursor),
      messages: (sessionId: string) => api.getKernelMessages(targetId, id, sessionId),
      startRun: (commandId: string, goal: string, criteria?: string[]) => api.startKernelRun(targetId, id, commandId, goal, criteria),
      startDelegation: (runId: string, input: DelegationInput) => api.startDelegation(targetId, id, runId, input),
      startGraphDelegation: (runId: string, input: GraphDelegationInput) => api.startGraphDelegation(targetId, id, runId, input),
      retryGraphDelegation: (runId: string, commandId: string) => api.retryGraphDelegation(targetId, id, runId, commandId),
      delegation: (runId: string) => api.getDelegation(targetId, id, runId),
      documents: () => api.getProjectDocuments(targetId, id),
      document: (skill: string | null) => api.getProjectDocument(targetId, id, skill),
      saveDocument: (edit: DocumentEdit) => api.saveProjectDocument(targetId, id, edit),
      saveGraph: (graph: GraphChange) => api.saveKernelGraph(targetId, id, graph),
      savePosition: (agentId: string, commandId: string, position: { x: number; y: number }) =>
        api.saveKernelPosition(targetId, id, agentId, commandId, position),
      acceptance: (runId: string) => api.getKernelAcceptance(targetId, id, runId),
      applyPatch: (runId: string, body: ApplyPatch) => api.applyKernelPatch(targetId, id, runId, body),
      executeTurn: (sessionId: string, commandId: string, text: string) => api.executeKernelTurn(
        targetId, id, sessionId, commandId, text,
      ),
      sessionWork: (sessionId: string) => api.getSessionWork(targetId, id, sessionId),
      board: () => api.getKernelBoard(targetId, id),
      publish: (runId: string, task: PublishTask) => api.publishKernelTask(targetId, id, runId, task),
      claim: (taskId: string, body: ClaimTask) => api.claimKernelTask(targetId, id, taskId, body),
      complete: (taskId: string, body: CompleteTask) => api.completeKernelTask(targetId, id, taskId, body),
    }),
  };
}

export type ProjectApi = ReturnType<typeof projectApi>;
export type ProjectResource = ReturnType<ProjectApi['forProject']>;
