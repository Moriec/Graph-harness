import { useRef, useState } from 'react';
import delegationReasons from '../../backend/src/main/resources/kernel/delegation-reasons.json';
import type { CollectiveWork, Delegation } from './delegation-api';
import { errorMessage } from './llm';
import type { ProjectResource } from './project-api';

const reasons: Record<string, string> = delegationReasons;
const votes = { APPROVE: 'Одобрить', REVISE: 'Доработать' };
const outcomes = { approved: 'Результат одобрен', revise: 'Нужна доработка', tie: 'Голоса разделились поровну' };

export function ProjectCollective({ work, state, project, runId, ready, onSession, onRetry }: {
  work: CollectiveWork; state: Delegation['state']; project: ProjectResource; runId: string; ready: boolean;
  onSession?: (id: string) => void; onRetry: (data: Delegation) => void;
}) {
  const [pending, setPending] = useState(false);
  const [error, setError] = useState('');
  const sending = useRef(false);
  const commandId = useRef('');
  const answered = work.members.filter(member => member.contribution).length;
  const voting = answered > 0 && answered === work.members.length && Boolean(work.summary);
  const voted = work.members.filter(member => member.vote).length;

  async function retry() {
    if (!ready || sending.current || state !== 'waiting_for_members') return;
    sending.current = true;
    setPending(true);
    setError('');
    commandId.current ||= crypto.randomUUID();
    try {
      const next = await project.retryGraphDelegation(runId, commandId.current);
      commandId.current = '';
      onRetry(next);
    } catch (failure) {
      setError(errorMessage(failure, 'Не удалось повторить незавершённый этап.'));
    } finally {
      sending.current = false;
      setPending(false);
    }
  }

  return <section className="work-section" aria-label="Коллективное поручение">
    <h4>Ответы участников · {answered} из {work.members.length}</h4>
    <ul className="collective-members">{work.members.map(member => <li key={member.agentId}>
      {member.sessionId && onSession
        ? <button type="button" className="link-button" aria-label={`Открыть разговор: ${member.name}`}
            onClick={() => onSession(member.sessionId!)}>{member.name}</button>
        : <strong>{member.name}</strong>}
      {member.assignment && <p className="delegation-prose"><strong>Задание</strong> · {member.assignment}</p>}
      {member.contribution
        ? <p className="delegation-prose"><strong>Ответ</strong> · {member.contribution}</p>
        : <p>Ответ пока не получен</p>}
      {member.reason && <p className="notice delegation-prose">Ошибка участника · {reasons[member.reason] ?? member.reason}</p>}
    </li>)}</ul>
    {voting && <>
      <h4>Сводка для голосования</h4>
      <p className="delegation-prose">{work.summary}</p>
      <h4>Голоса · {voted} из {work.members.length}</h4>
      <ul>{work.members.map(member => <li key={member.agentId}>{member.name} · {member.vote ? votes[member.vote] : 'Голос пока не получен'}</li>)}</ul>
      {state === 'collective_completed' && voted === work.members.length && work.outcome && <p><strong>{outcomes[work.outcome]}</strong></p>}
    </>}
    {state === 'waiting_for_members' && <button type="button" disabled={!ready || pending} onClick={() => void retry()}>
      {pending ? 'Отправляем запрос…' : answered < work.members.length ? 'Запросить недостающие ответы'
        : voting ? 'Запросить недостающие голоса' : 'Повторить подготовку сводки'}
    </button>}
    {error && <p role="alert" className="notice error">{error}</p>}
  </section>;
}
