import { useEffect, useState } from 'react';
import type { GraphActivity } from './graph-activity';
import type { KernelRun, KernelSnapshot, KernelTask, ProjectResource } from './project-api';
import type { PendingCommand, PendingPatch, WorkDecisions } from './project-owner-api';
import { errorMessage } from './llm';
import { taskConversation } from './work-overview-model';

export type WorkDecision =
  | { type: 'command'; ticket: PendingCommand }
  | { type: 'patch'; patch: PendingPatch };
interface Props {
  project: ProjectResource;
  snapshot: KernelSnapshot;
  tasks: KernelTask[];
  boardLoaded: boolean;
  boardError: string;
  activity: GraphActivity;
  ready: boolean;
  activePage: boolean;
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
            'Список решений недоступен. ' + errorMessage(failure, 'Не удалось прочитать данные службы.')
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
  const active = tasks.filter((task) => task.status === 'accepted' || task.status === 'open');
  const names = new Map(snapshot.graph.agents.map((agent) => [agent.id, agent.name]));
  const decisions: WorkDecision[] = [
    ...(summary?.commands ?? []).map((ticket) => ({ type: 'command' as const, ticket })),
    ...(summary?.patches ?? []).map((patch) => ({ type: 'patch' as const, patch })),
  ];
  const loading = checking || !summary;
  return (
    <section className="work-overview" aria-label="Обзор работ">
      <header className="overview-heading">
        <h2 tabIndex={-1}>Обзор работ</h2>
        <button className="primary" disabled={!ready} onClick={onNew}>
          Новое поручение
        </button>
      </header>
      {!ready && (
        <p className="notice warning" role="status">
          Связь со службой недоступна. Сведения могут быть устаревшими.
        </p>
      )}
      <section className="work-section">
        <h3>Требуют решения</h3>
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
                  <span>
                    <strong>{label}</strong>
                    {command && <code className="command-preview">{command.scriptPreview}</code>}
                    <small>
                      {command && `${names.get(command.agentId) ?? command.agentId} · `}
                      {runs.find((run) => run.id === runId)?.goal ?? runId}
                    </small>
                  </span>
                  <span aria-hidden="true">→</span>
                </button>
              </li>
            );
          })}
        </ul>
      </section>
      <section className="work-section">
        <h3>Активные поручения</h3>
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
          <p className="field-note">Активных поручений пока нет.</p>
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
                  <span>
                    <strong>{task.title}</strong>
                    <small>
                      {agent ? (names.get(agent) ?? agent) : 'Исполнитель не назначен'} ·{' '}
                      {task.status === 'accepted' ? 'В работе' : 'В очереди'}
                      {!task.sessionId && ' · Откроется разговор автора'}
                    </small>
                  </span>
                  <span className={waiting ? 'warning-text' : 'row-chevron'}>
                    {waiting
                      ? question?.status === 'waiting'
                        ? `Ждёт ответа · ${names.get(question.targetAgentId) ?? question.targetAgentId}`
                        : 'Агент ожидает ответа'
                      : '→'}
                  </span>
                </button>
              </li>
            );
          })}
        </ul>
      </section>
      {runs.length > 0 && <details className="work-section">
        <summary>История запусков ({runs.length})</summary>
        <ul className="work-rows">{[...runs].reverse().map(run => <li key={run.id}>
          <button type="button" className="work-row" data-work-id={run.id} onClick={() => onRun(run)}>
            <span><strong>{run.goal}</strong><small>{run.id.slice(0, 8)}</small></span><span aria-hidden="true">→</span>
          </button>
        </li>)}</ul>
      </details>}
    </section>
  );
}
