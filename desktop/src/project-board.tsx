import { AgentIcon } from './agent-icon';
import { useEffect, useState } from 'react';
import type { FormEvent } from 'react';
import { isDelegationActive } from './delegation-api';
import { errorMessage } from './llm';
import type { KernelSnapshot, KernelTask, ProjectResource } from './project-api';

interface BoardProps {
  assignee?: string;
  query?: string;
  snapshot: KernelSnapshot;
  tasks: KernelTask[];
  project: ProjectResource;
  ready: boolean;
  onSession: (sessionId: string) => void;
  onRun: (runId: string) => void;
  selectedTask: string;
  onSelect: (id: string) => void;
  onBack?: () => void;
  onChanged: () => void;
}

const statuses = {
  open: 'В очереди',
  accepted: 'В работе',
  completed: 'Завершено',
  failed: 'Не выполнено',
  stopped: 'Остановлено',
} as const;

export function waitingReason(task: KernelTask, tasks: KernelTask[]) {
  if (task.status !== 'open' && task.status !== 'accepted') return '';
  if (task.transferToAgentId) return 'Ожидает принятия передачи';
  const unmet = task.dependencies.filter((id) => !tasks.some((entry) => entry.id === id && entry.status === 'completed'));
  if (unmet.length) return `Ожидает ${unmet.length} зависимостей`;
  if (task.status === 'open') return task.targetAgentId ? 'Ожидает адресата' : 'Ожидает исполнителя';
  return '';
}

export function ProjectBoard({ assignee, query = '', snapshot, tasks, project, ready, onSession, onRun, onChanged,
  selectedTask, onSelect: setSelectedTask, onBack }: BoardProps) {
  const [creating, setCreating] = useState(false);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const filtered = tasks.filter(item => (!assignee || item.assigneeAgentId === assignee) && (item.title + ' ' + item.id).toLocaleLowerCase().includes(query.trim().toLocaleLowerCase()));
  const task = tasks.find((entry) => entry.id === selectedTask);
  const runTasks = task ? tasks.filter(item => item.runId === task.runId) : [];
  const completed = runTasks.filter(item => item.status === 'completed').length;
  const editableRun = task?.status === 'accepted' ? task.runId : undefined;
  const [reservation, setReservation] = useState<{ runId: string; taskId: string | null }>();
  const [reservationError, setReservationError] = useState('');
  const [retry, setRetry] = useState(0);
  useEffect(() => {
    if (!editableRun || !ready) return;
    let active = true;
    setReservationError('');
    void project.delegation(editableRun).then(data => {
      if (active) setReservation({ runId: editableRun, taskId: isDelegationActive(data.state) ? data.taskId : null });
    }, (failure: unknown) => {
      if (!active) return;
      const message = errorMessage(failure, 'Не удалось проверить состояние поручения.');
      // Older services support ordinary tasks but have no delegation endpoint.
      if (message.includes('(HTTP 404)')) setReservation({ runId: editableRun, taskId: null });
      else setReservationError(message);
    });
    return () => { active = false; };
  }, [project, editableRun, ready, retry, snapshot.cursor]);
  const ownsTask = Boolean(task && reservation?.runId === editableRun && reservation?.taskId === task.id);
  const canComplete = ready && !busy && !reservationError && reservation?.runId === editableRun && !ownsTask;
  const agentName = (id: string | null) => id ? snapshot.graph.agents.find((agent) => agent.id === id)?.name ?? id : '—';

  async function mutate(action: () => Promise<KernelTask>) {
    if (!ready || busy) return;
    setBusy(true);
    try {
      const updated = await action();
      setSelectedTask(updated.id);
      setCreating(false);
      setError('');
      onChanged();
    } catch (failure) {
      setError(errorMessage(failure, 'Не удалось сохранить задачу.'));
    } finally {
      setBusy(false);
    }
  }

  function publish(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const data = new FormData(event.currentTarget);
    const authorSessionId = String(data.get('authorSessionId') ?? '');
    const author = snapshot.sessions.find((session) => session.id === authorSessionId);
    const runId = author?.runId;
    if (!runId) return;
    const targetAgentId = String(data.get('targetAgentId') ?? '');
    void mutate(() => project.publish(runId, {
      commandId: crypto.randomUUID(),
      authorSessionId,
      title: String(data.get('title') ?? '').trim(),
      expectedResult: String(data.get('expectedResult') ?? '').trim(),
      targetAgentId: targetAgentId || undefined,
    }));
  }

  const mutable = ready && !busy;
  return <section className="board-workspace" aria-label="Доска проекта" onKeyDown={(event) => {
    if (event.key === 'Escape' && onBack && !creating) { event.preventDefault(); onBack(); }
  }}>
    <div className="project-toolbar">
      <button type="button" disabled={!mutable || !snapshot.runs.length} onClick={() => setCreating(true)}>Опубликовать задачу</button>
    </div>
    {creating && <form className="surface graph-form" onSubmit={publish}>
      <label>Название <input name="title" required /></label>
      <label>Ожидаемый результат <textarea name="expectedResult" required /></label>
      <label>От чьего имени поставить поручение <select name="authorSessionId" required>
        {snapshot.sessions.filter((session) => session.runId).map((session) => <option key={session.id} value={session.id}>
          {agentName(session.agentId)} · {snapshot.runs.find((run) => run.id === session.runId)?.goal}
        </option>)}
      </select></label>
      <label>Адресат <select name="targetAgentId">
        <option value="">Открытая задача</option>
        {snapshot.graph.agents.map((agent) => <option key={agent.id} value={agent.id}>{agent.name}</option>)}
      </select></label>
      <div className="project-toolbar">
        <button type="submit" className="primary" disabled={!mutable}>Опубликовать</button>
        <button type="button" onClick={() => setCreating(false)}>Отмена</button>
      </div>
    </form>}
    {(query || assignee) && !filtered.length && <p role="status">Поручений по запросу нет.</p>}
    <div className="board-columns">
      {(Object.keys(statuses) as (keyof typeof statuses)[]).filter(status => !['failed', 'stopped'].includes(status) || tasks.some(item => item.status === status)).map((status) =>
        <section key={status} className="board-column" aria-label={statuses[status]}>
          <h3 data-status={status}>{statuses[status]} <small>{filtered.filter(item => item.status === status).length}</small></h3>
          <ul>{filtered.filter((item) => item.status === status).map((item) => <li key={item.id}>
            <button type="button" aria-pressed={selectedTask === item.id} onClick={() => setSelectedTask(item.id)}>
              <small title={item.id}>{item.id.slice(0, 8)}</small>
              <strong>{item.title}</strong>
              <span className="task-state">{waitingReason(item, tasks) || statuses[item.status]}</span>
              <span><AgentIcon name={item.assigneeAgentId ? agentName(item.assigneeAgentId) : ''} entry={!!item.assigneeAgentId && item.assigneeAgentId === snapshot.graph.entryAgentId}/>{item.assigneeAgentId ? agentName(item.assigneeAgentId) : 'Исполнитель не назначен'}</span>
            </button>
          </li>)}</ul>
        </section>,
      )}
    </div>
    {task && <section className="surface selected-task">
      {onBack && <button className="link-button" type="button" onClick={onBack}>← К вершине графа</button>}
      <header><h3 tabIndex={-1}>{task.title}</h3><button type="button" aria-label="Закрыть поручение" onClick={() => setSelectedTask('')}>×</button></header>
      {task.dependencies.length > 0 && <div className="dependencies">Зависимости {task.dependencies.map(id => {
        const dependency = tasks.find(item => item.id === id);
        return <button key={id} disabled={!dependency} onClick={() => setSelectedTask(id)}>{dependency ? dependency.title + ' · ' + statuses[dependency.status] : id}</button>;
      })}</div>}
      <p className="field-note">{statuses[task.status]} · {task.id}</p>
      <p>{task.expectedResult}</p>
      <dl>
        <dt>Автор</dt><dd>{agentName(task.authorAgentId)}</dd>
        <dt>Адресат</dt><dd>{agentName(task.targetAgentId)}</dd>
        <dt>Исполнитель</dt><dd>{agentName(task.assigneeAgentId)}</dd>
        {waitingReason(task, tasks) && <><dt>Причина ожидания</dt><dd>{waitingReason(task, tasks)}</dd></>}
      </dl>
      {runTasks.length > 1 && <section className="task-progress">
        <h4>Поручения запуска · {completed} из {runTasks.length} готово</h4>
        <progress value={completed} max={runTasks.length} aria-label="Завершено поручений" />
        {runTasks.map(item => (
          <button type="button" key={item.id} aria-current={item.id === task.id ? 'true' : undefined}
            onClick={() => setSelectedTask(item.id)}>
            <AgentIcon name={agentName(item.assigneeAgentId ?? item.targetAgentId)}/>
            <span>{item.title}<small>{agentName(item.assigneeAgentId ?? item.targetAgentId)} · {statuses[item.status]}</small></span>
          </button>
        ))}
      </section>}
      {task.sessionId && <button type="button" onClick={() => onSession(task.sessionId!)}>Разговор с исполнителем</button>}
      <button type="button" onClick={() => onRun(task.runId)}>Основной разговор команды</button>
      {task.status === 'open' && <form className="graph-form" onSubmit={(event) => {
        event.preventDefault();
        const data = new FormData(event.currentTarget);
        const agentId = String(data.get('agentId') ?? '');
        if (agentId) void mutate(() => project.claim(task.id, { agentId, commandId: crypto.randomUUID() }));
      }}>
        <label>Принять от имени <select name="agentId" required>
          {snapshot.graph.agents.filter(({ id }) => !task.targetAgentId || id === task.targetAgentId).map((agent) =>
            <option key={agent.id} value={agent.id}>{agent.name}</option>)}
        </select></label>
        <button type="submit" disabled={!mutable || task.dependencies.some(id => !tasks.some(other => other.id === id && other.status === 'completed'))}>Принять задачу</button>
      </form>}
      {task.status === 'accepted' && task.sessionId && <form className="graph-form" onSubmit={(event) => {
        event.preventDefault();
        if (!canComplete) return;
        const data = new FormData(event.currentTarget);
        const result = String(data.get('result') ?? '').trim();
        if (result) void mutate(() => project.complete(task.id, {
          result, sessionId: task.sessionId!, commandId: crypto.randomUUID(),
        }));
      }}>
        {ownsTask && <p className="field-note" role="status">Поручение выполняет агент. Служба завершит его по результату проверки.</p>}
        {reservationError && <p className="notice error" role="alert">{reservationError}{' '}
          <button type="button" disabled={!ready} onClick={() => setRetry(value => value + 1)}>Повторить</button></p>}
        <label>Результат <textarea name="result" disabled={!canComplete} required /></label>
        <button type="submit" disabled={!canComplete}>Завершить задачу</button>
      </form>}
      {task.result && <div><h4>Результат</h4><p>{task.result}</p></div>}
    </section>}
    {error && <p className="notice error" role="alert">{error}</p>}
  </section>;
}
