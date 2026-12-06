import type { GraphAgent, KernelGraph } from './project-api';

export type DelegationInput = {
  commandId: string;
  agentId: string;
} & (
  | { dispatcherId: string; testerId: string; checkScript?: string }
  | { dispatcherId?: never; testerId?: never; checkScript: string }
);

export interface GraphDelegationInput { commandId: string; checkScript?: string; }

export interface CollectiveWork {
  members: {
    agentId: string;
    name: string;
    sessionId: string | null;
    assignment: string | null;
    contribution: string | null;
    reason: string | null;
    vote: 'APPROVE' | 'REVISE' | null;
  }[];
  summary: string | null;
  outcome: 'approved' | 'revise' | 'tie' | null;
}

export interface Delegation {
  criteria?: string[] | null;
  state: 'idle' | 'queued' | 'dispatching' | 'developing' | 'planning_check' | 'awaiting_check_approval'
    | 'checking' | 'reviewing' | 'passed' | 'failed' | 'interrupted' | 'collecting' | 'aggregating'
    | 'voting' | 'waiting_for_members' | 'collective_completed';
  collective?: CollectiveWork | null;
  commandId: string | null;
  agentId: string | null;
  checkScript: string | null;
  checkTicketId?: string | null;
  checkSource?: 'owner' | 'tester' | null;
  sessionId: string | null;
  taskId: string | null;
  attempt: number;
  patchVersion: number | null;
  criteriaVersion: number | null;
  exitCode: number | null;
  output: string | null;
  reason: string | null;
  team?: {
    dispatcherId: string;
    testerId: string | null;
    dispatcherSessionId: string | null;
    testerSessionId: string | null;
    handoff: string | null;
    verdict: string | null;
    review: string | null;
    reviews?: {
      patchVersion: number;
      criteriaVersion: number;
      checkId: string;
      verdict: 'PASS' | 'REVISE';
      review: string;
      feedbackDelivered: boolean;
    }[] | null;
  } | null;
}

function hasRoute(agent: GraphAgent) {
  return Boolean(agent.route?.connectionId?.trim() && agent.route.model?.trim());
}

export function canDevelop(agent: GraphAgent) {
  return Boolean(hasRoute(agent) &&
    (agent.fileRoots === undefined || agent.fileRoots?.some(root => root.trim())) &&
    agent.permissions?.includes('file_read') && agent.permissions.includes('file_edit'));
}

function canReview(agent: GraphAgent) {
  return hasRoute(agent) && agent.permissions?.includes('file_read') && agent.permissions.includes('review') &&
    (agent.fileRoots === undefined || agent.fileRoots?.includes('.'));
}

function specialist(agents: GraphAgent[], id: string, name: string) {
  return agents.find(agent => agent.id === id) ?? agents.find(agent =>
    [id, name].includes(agent.name.trim().toLowerCase()));
}

export function singleDevelopers(agents: GraphAgent[]) {
  const capable = agents.filter(canDevelop);
  const named = specialist(capable, 'developer', 'разработчик');
  return named ? [named, ...capable.filter(agent => agent !== named)] : capable;
}

export function delegationTeam(graph: KernelGraph, developerId: string, testerId: string) {
  const dispatcher = graph.agents.find(agent => agent.id === graph.entryAgentId);
  const developers = graph.agents.filter(agent => agent.id !== graph.entryAgentId);
  const namedDeveloper = specialist(developers, 'developer', 'разработчик');
  const namedTester = specialist(developers, 'tester', 'тестировщик');
  const successors = new Map<string, Set<string>>();
  for (const link of graph.links ?? []) {
    if (!link.permissions?.includes('handoff')) continue;
    const targets = successors.get(link.fromAgentId) ?? new Set<string>();
    targets.add(link.toAgentId);
    successors.set(link.fromAgentId, targets);
  }
  const selectedTester = developers.find(agent => agent.id === testerId) ?? namedTester;
  const reviewers = selectedTester ? [selectedTester].filter(canReview) : developers.filter(canReview);
  const connectedReviewer = (dev: GraphAgent) => reviewers.find(agent =>
    agent.id !== dev.id && successors.get(dev.id)?.has(agent.id));
  const developer = developers.find(agent => agent.id === developerId) ?? namedDeveloper ??
    developers.find(agent => canDevelop(agent) && dispatcher && successors.get(dispatcher.id)?.has(agent.id) && connectedReviewer(agent)) ??
    developers.find(agent => agent.id !== selectedTester?.id && canDevelop(agent)) ??
    developers.find(agent => agent.id !== selectedTester?.id);
  const testers = developers.filter(agent => agent.id !== developer?.id);
  const tester = testers.find(agent => agent.id === selectedTester?.id) ??
    (developer && connectedReviewer(developer)) ?? testers.find(canReview) ?? testers[0];
  const problems: string[] = [];
  if (!dispatcher) problems.push('Выберите входного агента.');
  else if (!hasRoute(dispatcher)) problems.push(`Для «${dispatcher.name}» выберите подключение и модель.`);
  if (!developer || !tester) problems.push('Выберите три разные вершины для диспетчера, разработчика и тестировщика.');
  if (developer && !canDevelop(developer)) problems.push(`Для «${developer.name}» нужны подключение, модель и права на чтение и изменение файлов хотя бы в одном каталоге.`);
  if (tester && !canReview(tester)) problems.push(`Для «${tester.name}» нужны подключение, модель, право на проверку результата и чтение всего проекта (корень «.»).`);
  for (const [from, to] of [[dispatcher, developer], [developer, tester]]) {
    if (from && to && !successors.get(from.id)?.has(to.id))
      problems.push(`Разрешите передачу поручений по связи «${from.name}» → «${to.name}».`);
  }
  const hasTeamPath = dispatcher && developers.some(dev => successors.get(dispatcher.id)?.has(dev.id) &&
    developers.some(other => other !== dev && successors.get(dev.id)?.has(other.id)));
  return { dispatcher, developer, tester, developers, testers, problems,
    preferred: graph.agents.length >= 3 && Boolean(namedDeveloper && namedTester || hasTeamPath) };
}

export function isDelegationActive(state: Delegation['state']) {
  return ['queued', 'dispatching', 'developing', 'planning_check', 'awaiting_check_approval',
    'checking', 'reviewing', 'collecting', 'aggregating', 'voting', 'waiting_for_members'].includes(state);
}
