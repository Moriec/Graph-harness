import type { KernelMessage, KernelProject, KernelSession, KernelTask, RunAcceptance } from './project-api';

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

export function personalChatTitle(messages: KernelMessage[]) {
  const first = messages.find(message => message.role === 'user' && message.text.trim());
  const title = first?.text.trim().replace(/\s+/gu, ' ') ?? '';
  const letters = Array.from(title);
  return letters.length > 64 ? letters.slice(0, 63).join('') + '…' : title;
}

export function personalChatChoices(sessions: KernelSession[], canonicalId: string | null, titles: Record<string, string>) {
  return sessions.filter(session => session.runId === null).map((session, index) => {
    const name = session.id === canonicalId ? 'Основной разговор · Telegram' : `Разговор ${index + 1}`;
    return { id: session.id, label: titles[session.id] ? name + ' · ' + titles[session.id] : name };
  });
}
