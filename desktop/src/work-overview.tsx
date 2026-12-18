import { Plus, History, ChevronRight, Terminal, FileDiff, Search } from 'lucide-react';
import { AgentIcon } from './agent-icon';
import { useEffect, useState } from 'react';
import type { GraphActivity } from './graph-activity';
import type { KernelRun, KernelSnapshot, KernelTask, ProjectResource } from './project-api';
import type { PendingCommand, PendingPatch, WorkDecisions } from './project-owner-api';
import { errorMessage } from './llm';
import { taskConversation } from './work-overview-model';

export type WorkDecision = { type: 'command'; ticket: PendingCommand } | { type: 'patch'; patch: PendingPatch };
interface Props {
  project: ProjectResource;
  snapshot: KernelSnapshot;
  tasks: KernelTask[];
  boardLoaded: boolean;
  boardError: string;
  activity: GraphActivity;
  ready: boolean;
  activePage: boolean;
  view?: 'overview' | 'board' | 'runs';
  navigate?: (view: 'overview' | 'board' | 'runs') => void;
  assignee?: string;
  onAssignee?: (id: string) => void;
  query?: string;
  onQuery?: (value: string) => void;
  syncError: string;
  onNew: () => void;
  onRun: (run: KernelRun) => void;
  onConversation: (sessionId: string, task: KernelTask) => void;
  onDecision: (decision: WorkDecision) => void;
  onRetryBoard: () => void;
}

export function WorkOverview({
  project,
  snapshot,
  tasks,
  boardLoaded,
  boardError,
  activity,
  ready,
  activePage,
  view = 'overview',
  navigate,
  assignee = '',
  onAssignee,
  query = '',
  onQuery,
  syncError,
  onNew,
  onRun,
  onConversation,
  onDecision,
  onRetryBoard,
}: Props) {
  const [summary, setSummary] = useState<WorkDecisions>();
  const [checking, setChecking] = useState(true);
  const [readIssue, setReadIssue] = useState('');
  const [retry, setRetry] = useState(0);
  useEffect(() => {
    if (!ready || !activePage) return;
    setChecking(true);
    let stopped = false;
    let timer: number;
    async function read() {
      try {
        const next = await project.workDecisions();
        if (stopped) return;
        setSummary(next);
        setReadIssue('');
        setChecking(false);
        timer = window.setTimeout(read, 2500);
      } catch (failure) {
        if (!stopped)
          setReadIssue(
            'Список решений недоступен. ' + errorMessage(failure, 'Не удалось прочитать данные службы.'),
          );
      }
    }
    void read();
    return () => {
      stopped = true;
      window.clearTimeout(timer);
    };
  }, [project, ready, activePage, retry]);

  const runs = snapshot.runs;
  const term = query.trim().toLocaleLowerCase();
  const matches = (text: string) => text.toLocaleLowerCase().includes(term);
  const filteredRuns = runs.filter((run) => matches(run.goal + ' ' + run.id));
  const active = tasks.filter(
    (task) => (task.status === 'accepted' || task.status === 'open') && (!assignee || task.assigneeAgentId === assignee) && matches(task.title + ' ' + task.id),
  );
  const names = new Map(snapshot.graph.agents.map((agent) => [agent.id, agent.name]));
  const decisions: WorkDecision[] = [
    ...(summary?.commands ?? []).map((ticket) => ({ type: 'command' as const, ticket })),
    ...(summary?.patches ?? []).map((patch) => ({ type: 'patch' as const, patch })),
  ];
  const loading = checking || !summary;
  return (
    <section className="work-overview" aria-label="Обзор работ">
      <header className="overview-heading">
        <h2 tabIndex={-1}>Поручения</h2>
        <button className="primary" disabled={!ready} onClick={onNew}>
          <Plus />
          Новое поручение
        </button>
      </header>
      {navigate && (
        <nav className="work-tabs" aria-label="Поручения">
          {(['overview', 'board', 'runs'] as const).map((tab) => (
            <button key={tab} aria-pressed={tab === view} onClick={() => navigate(tab)}>
              {{ overview: 'Обзор', board: 'Доска', runs: 'История' }[tab]}
            </button>
          ))}
          <label>
            <Search />
            <input
              type="search"
              aria-label="Поиск поручений"
              placeholder={view === 'runs' ? 'Найти запуск' : 'Найти поручение'}
              value={query}
              onChange={(event) => onQuery?.(event.target.value)}
            />
          </label>
          {view !== 'runs' && onAssignee && (
            <select className="work-assignee" aria-label="Фильтр по исполнителю" value={assignee}
              onChange={event => onAssignee(event.target.value)}>
              <option value="">Все исполнители</option>
              {snapshot.graph.agents.map(agent => <option key={agent.id} value={agent.id}>{agent.name}</option>)}
            </select>
          )}
        </nav>
      )}
      {!ready && (
        <p className="notice warning" role="status">
          Связь со службой недоступна. Сведения могут быть устаревшими.
        </p>
      )}
      {view === 'overview' && (
        <>
          <section className="work-section">
            <h3>
              Требуют решения{!loading && !readIssue && <span className="decision-count">{decisions.length}</span>}
            </h3>
            {readIssue && (
              <p className="notice error" role="alert">
                {readIssue}{' '}
                <button disabled={!ready} onClick={() => setRetry((value) => value + 1)}>
                  Повторить
                </button>
              </p>
            )}
            {ready && loading && !readIssue && (
              <p className="field-note" role="status">
                Загрузка решений…
              </p>
            )}
            {ready && !loading && !readIssue && !syncError && !decisions.length && (
              <p className="field-note">Сейчас решений нет.</p>
            )}
            <ul className="work-rows">
              {decisions.map((item) => {
                const command = item.type === 'command' ? item.ticket : undefined;
                const runId = item.type === 'patch' ? item.patch.runId : item.ticket.runId;
                const label =
                  item.type === 'patch'
                    ? `Применение патча · версия ${item.patch.patchVersion}`
                    : 'Разрешение на команду';
                const id = item.type === 'patch' ? item.patch.roundId : item.ticket.id;
                return (
                  <li key={id}>
                    <button
                      className="work-row decision-row"
                      data-work-id={id}
                      disabled={!ready || loading || Boolean(syncError) || Boolean(readIssue)}
                      onClick={() => onDecision(item)}
                    >
                      <i aria-hidden="true">{command ? <Terminal /> : <FileDiff />}</i>
                      <span>
                        <strong>{label}</strong>
                        {command && <code className="command-preview">{command.scriptPreview}</code>}
                        <small>
                          {command && `${names.get(command.agentId) ?? command.agentId} · `}
                          {runs.find((run) => run.id === runId)?.goal ?? runId}
                        </small>
                      </span>
                      <ChevronRight/>
                    </button>
                  </li>
                );
              })}
            </ul>
          </section>
          <section className="work-section">
            <h3>
              Активные поручения <small>{active.length}</small>
            </h3>
            {boardError && (
              <p className="notice error" role="alert">
                {boardError}{' '}
                <button disabled={!ready} onClick={onRetryBoard}>
                  Повторить
                </button>
              </p>
            )}
            {!boardLoaded && ready && !boardError && <p className="field-note">Загрузка поручений…</p>}
            {ready && boardLoaded && !boardError && !syncError && !active.length && (
              <p className="field-note">{term || assignee ? 'Поручений по запросу нет.' : 'Активных поручений пока нет.'}</p>
            )}
            <ul className="work-rows">
              {active.map((task) => {
                const session = taskConversation(task, snapshot.sessions);
                const agent = task.assigneeAgentId ?? task.targetAgentId;
                const question = session && activity.questions.get(session.id);
                const waiting = session && activity.states.get(session.id) === 'waiting';
                return (
                  <li key={task.id}>
                    <button
                      className="work-row"
                      data-work-id={task.id}
                      disabled={!session}
                      onClick={() => session && onConversation(session.id, task)}
                    >
                      <i><AgentIcon name={agent ? names.get(agent) ?? '' : ''} entry={agent === snapshot.graph.entryAgentId}/></i>
                      <span>
                        <strong>{task.title}</strong>
                        <small>
                          {agent ? (names.get(agent) ?? agent) : 'Исполнитель не назначен'} ·{' '}
                          {task.id.slice(0,8)}
                          {!task.sessionId && ' · Откроется разговор автора'}
                        </small>
                      </span>
                      <span className={waiting ? 'warning-text' : 'row-chevron'}>
                        {waiting
                          ? question?.status === 'waiting'
                            ? `Ждёт ответа · ${names.get(question.targetAgentId) ?? question.targetAgentId}`
                            : 'Агент ожидает ответа'
                          : task.status === 'accepted' ? 'В работе' : 'В очереди'}
                      </span>
                      <span className="work-arrow" aria-hidden="true">›</span>
                    </button>
                  </li>
                );
              })}
            </ul>
          </section>
        </>
      )}
      {view === 'runs' && (
        <section className="work-section">
          <h3>История запусков <small>{filteredRuns.length}</small></h3>
          {!filteredRuns.length && <p role="status">{term ? 'Запуски не найдены' : 'Запусков пока нет'}</p>}
          <ul className="work-rows">
            {[...filteredRuns].reverse().map((run) => (
              <li key={run.id}>
                <button type="button" className="work-row" data-work-id={run.id} onClick={() => onRun(run)}>
                  <i><History/></i>
                  <span>
                    <strong>{run.goal}</strong>
                    <small>
                      {names.get(run.responsibleAgentId) ?? run.responsibleAgentId} · {run.id.slice(0, 8)}
                    </small>
                  </span>
                  <ChevronRight/>
                </button>
              </li>
            ))}
          </ul>
        </section>
      )}
    </section>
  );
}
