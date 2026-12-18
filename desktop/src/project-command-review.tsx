import { useCallback, useEffect, useRef, useState } from 'react';
import { errorMessage } from './llm';
import type { ProjectResource } from './project-api';
import type { CommandReview } from './project-owner-api';

interface Props {
  ticketId?: string;
  verification?: {
    runId: string; taskId: string | null; testerId: string; attempt: number;
    patchVersion: number; criteriaVersion: number;
  };
  project: ProjectResource;
  active: boolean;
  ready: boolean;
  agentName: (id: string) => string;
}

const states: Record<string, string> = {
  owner: 'Ожидает решения владельца',
  allowed: 'Разрешена',
  approved: 'Одобрена',
  reviewing: 'На проверке',
  executing: 'Исполняется',
  done: 'Исполнение завершено',
  stale: 'Разрешение устарело',
  denied: 'Отклонена',
  outcome_unknown: 'Результат исполнения неизвестен',
};

const reasons: Record<string, string> = {
  owner_required: 'Для этой команды требуется решение владельца.',
  confirm_repeat_after_unknown: 'Предыдущий результат неизвестен. Для повторного запуска требуется отдельное решение.',
  authorization_changed: 'Изменилась политика или ревизия графа.',
  owner_denied: 'Владелец отклонил команду.',
  worker_restarted: 'Процесс службы перезапустился.',
};

export function ProjectCommandReview({ project, active, ready, agentName, ticketId, verification }: Props) {
  const [tickets, setTickets] = useState<CommandReview[]>([]);
  const [selected, setSelected] = useState('');
  const [confirmed, setConfirmed] = useState('');
  const [pending, setPending] = useState(false);
  const deciding = useRef(false);
  const [readError, setReadError] = useState('');
  const [decisionError, setDecisionError] = useState('');
  const [loaded, setLoaded] = useState(false);
  const latest = useRef(0);

  const refresh = useCallback(async () => {
    const read = ++latest.current;
    try {
      const current = ticketId ? [await project.commandReview(ticketId)] : await project.commandReviews();
      if (latest.current !== read) return false;
      setTickets(current);
      setReadError('');
      setLoaded(true);
      return true;
    } catch (failure) {
      if (latest.current === read) setReadError(errorMessage(failure, 'Не удалось прочитать решения по командам.'));
      return false;
    }
  }, [project, ticketId]);

  useEffect(() => {
    if (!active || !ready) return;
    let stopped = false;
    let timer: number | undefined;
    async function poll() {
      const succeeded = await refresh();
      if (!stopped && succeeded) timer = window.setTimeout(poll, 1800);
    }
    void poll();
    return () => {
      stopped = true;
      latest.current++;
      window.clearTimeout(timer);
    };
  }, [active, ready, refresh]);

  const relevant = verification ? tickets.filter(({ scope, verification: pair }) =>
    scope.runId === verification.runId && scope.agentId === verification.testerId && scope.taskId === verification.taskId &&
    pair?.attempt === verification.attempt && pair.patchVersion === verification.patchVersion &&
    pair.criteriaVersion === verification.criteriaVersion) : tickets;
  const ticket = ticketId ? relevant.find(entry => entry.id === ticketId) : relevant.find(({ id }) => id === selected)
    ?? relevant.find(({ state }) => state === 'owner') ?? relevant[0];
  const approval = ticket?.state === 'owner' ? JSON.stringify([
    ticket.id, ticket.graphRevision, ticket.policyVersion, ticket.scope, ticket.operation, ticket.verification,
  ]) : '';

  useEffect(() => { setConfirmed(''); }, [active, ready, readError, approval]);

  async function decide(approve: boolean) {
    if (!ticket || !ready || !active || readError || deciding.current || ticket.state !== 'owner' || approve && confirmed !== approval) return;
    const id = ticket.id;
    deciding.current = true;
    setSelected(id);
    setPending(true);
    setConfirmed('');
    setDecisionError('');
    try {
      const updated = await project.decideCommand(id, approve);
      latest.current++;
      setTickets((current) => current.map((entry) => entry.id === id ? updated : entry));
      setConfirmed('');
    } catch (failure) {
      setDecisionError(errorMessage(failure, 'Решение не подтверждено. Проверьте текущее состояние команды.'));
    } finally {
      deciding.current = false;
      setPending(false);
      if (active && ready) void refresh();
    }
  }

  return <section className="command-review" aria-label="Решения по командам">
    <h3>{ticketId ? "Запрос разрешения" : "Команды"}</h3>
    {readError && <p className="notice error" role="alert">{readError} <button disabled={!ready} onClick={()=>void refresh()}>Повторить</button></p>}
    {loaded && tickets.length === 0 && !ticketId && <p>В этом проекте нет команд на проверку.</p>}
    {ticketId && loaded && !ticket && <p role="status">Запрос на подтверждение пока недоступен.</p>}
    {!ticketId && tickets.length > 0 && <label>Команда <select value={ticket?.id} onChange={(event) => {
      setSelected(event.target.value);
      setConfirmed('');
      setDecisionError('');
    }}>
      {tickets.map((entry) => <option key={entry.id} value={entry.id}>
        {agentName(entry.scope.agentId)} · {states[entry.state] ?? entry.state} · {entry.id.slice(0, 8)}
      </option>)}
    </select></label>}
    {ticket && <article className="surface command-ticket">
      <h4>{approval ? "Разрешить выполнение команды?" : states[ticket.state] ?? ticket.state}</h4>
      <p className="field-note">ID команды {ticket.id}</p>
      {reasons[ticket.reason] && <p>{reasons[ticket.reason]}</p>}
      {approval && <p className="field-note">Проверьте команду и рабочий каталог. Разрешение действует на один запуск.</p>}
      <pre tabIndex={0} className="patch-diff" aria-label="Точная команда">{ticket.operation.script}</pre>
      <dl className="usage-details">
        <dt>Исполнитель</dt><dd>{agentName(ticket.scope.agentId)} · {ticket.scope.agentId}</dd>

        {ticket.scope.taskId && <><dt>Задача</dt><dd>{ticket.scope.taskId}</dd></>}
        {ticket.verification && <>
          <dt>Проверяемая версия</dt><dd>Патч {ticket.verification.patchVersion} · критерии {ticket.verification.criteriaVersion}</dd>
          <dt>Попытка</dt><dd>{ticket.verification.attempt}</dd>
        </>}
        <dt>Оболочка</dt><dd>{ticket.operation.shell}</dd>
        <dt>Рабочий каталог</dt><dd>{ticket.operation.cwd}</dd>
      </dl>
      <details className="command-details"><summary>Данные запроса</summary>
      <dl className="usage-details">
        <dt>Запуск</dt><dd>{ticket.scope.runId}</dd>
        <dt>Сессия</dt><dd>{ticket.scope.sessionId}</dd>
        <dt>Ревизия графа</dt><dd>{ticket.graphRevision}</dd>
        <dt>Версия политики</dt><dd>{ticket.policyVersion}</dd>
      </dl></details>

      {approval && <>
        <label className="checkbox"><input type="checkbox" checked={confirmed === approval} disabled={!ready || !active || pending || Boolean(readError)}
          onChange={(event) => setConfirmed(event.target.checked ? approval : '')} />
          Разрешаю выполнить указанную команду один раз
        </label>
        <div className="project-toolbar">
          <button type="button" className="primary" disabled={!ready || Boolean(readError) || confirmed !== approval || pending}
            onClick={() => void decide(true)}>Разрешить команду</button>
          <button type="button" disabled={!ready || Boolean(readError) || pending} onClick={() => void decide(false)}>Отклонить команду</button>
        </div>
      </>}
      {pending && <p role="status">Посылаю решение…</p>}
      {decisionError && <p className="notice error" role="alert">{decisionError}</p>}
    </article>}
  </section>;
}
