import type { KernelProject, KernelSession, KernelTask, RunAcceptance } from './project-api';

export function taskConversation(task: KernelTask, sessions: KernelSession[]) {
  const id = task.sessionId ?? task.authorSessionId;
  return sessions.find((session) => session.id === id && session.runId === task.runId);
}

export function applicableRound(data: RunAcceptance) {
  const patch = data.patches.at(-1)?.version;
  const criteria = data.criteria.at(-1)?.version;
  const round = data.rounds
    .filter((item) => item.pair.patchVersion === patch && item.pair.criteriaVersion === criteria)
    .at(-1);
  return round?.state === 'accepted' && data.application?.roundId !== round.id ? round : undefined;
}

export function restoreProject(projects: KernelProject[], saved: string) {
  if (projects.some((project) => project.id === saved)) return saved;
  return projects.length === 1 ? projects[0].id : '';
}
