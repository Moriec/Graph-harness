import type { KernelEvent, KernelTask } from './project-api';

export const sessionLabels = {
  ready: 'Готова', running: 'Работает', waiting: 'Ожидает',
  completed: 'Завершена', outcome_unknown: 'Исход неизвестен',
} as const;
export type SessionStatus = keyof typeof sessionLabels;
export interface SessionWork { sessionId: string; status: SessionStatus; }
interface Question { id: string; targetAgentId: string; text: string; status: 'waiting' | 'blocked'; blockReason?: string; }
export interface GraphActivity { questions: Map<string, Question>; states: Map<string, SessionStatus>; }
export function emptyActivity(): GraphActivity { return { questions: new Map(), states: new Map() }; }

export function foldActivity(previous: GraphActivity, events: Pick<KernelEvent, 'type' | 'data'>[]): GraphActivity {
  const relevant = events.filter(({ type }) => type === 'session.state_changed' || type.startsWith('question.'));
  if (!relevant.length) return previous;
  const questions = new Map(previous.questions);
  const states = new Map(previous.states);
  for (const { type, data } of relevant) {
    if (!data || typeof data !== 'object') continue;
    const record = data as Record<string, unknown>;
    const { id, originSessionId, targetAgentId, status, text, sessionId } = record;
    if (type === 'session.state_changed') {
      if (typeof sessionId === 'string' && typeof status === 'string' && Object.hasOwn(sessionLabels, status)) {
        states.set(sessionId, status as SessionStatus);
      }
    } else if (typeof originSessionId === 'string' && typeof id === 'string') {
      if (status === 'answered' && questions.get(originSessionId)?.id === id) questions.delete(originSessionId);
      if ((status === 'waiting' || status === 'blocked') && typeof targetAgentId === 'string' && typeof text === 'string') {
        questions.set(originSessionId, { id, targetAgentId, text, status,
          blockReason: typeof record.blockReason === 'string' ? record.blockReason : undefined });
      }
    }
  }
  return { questions, states };
}

export function sessionTasks(id: string, tasks: KernelTask[]) {
  return tasks.filter(task => task.sessionId === id || task.authorSessionId === id);
}
