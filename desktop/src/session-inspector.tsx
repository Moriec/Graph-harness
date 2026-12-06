import { useEffect, useState } from 'react';
import { sessionLabels, sessionTasks } from './graph-activity';
import type { GraphActivity, SessionWork } from './graph-activity';
import type { GraphAgent, KernelSnapshot, KernelTask, ProjectResource } from './project-api';

interface InspectorProps {
  agent: GraphAgent;
  snapshot: KernelSnapshot;
  tasks: KernelTask[];
  activity: GraphActivity;
  boardError: string;
  project: ProjectResource;
  ready: boolean;
  onSession: (id: string) => void;
  onTask: (id: string, agentId: string) => void;
}
const taskLabels = { open: 'В очереди', accepted: 'Принято', completed: 'Завершено', failed: 'Не выполнено', stopped: 'Остановлено' };

export function SessionInspector({ agent, snapshot, tasks, activity, boardError, project, ready, onSession, onTask }: InspectorProps) {
  const sessions = snapshot.sessions.filter(s => s.agentId === agent.id);
  const [picked, setPicked] = useState('');
  const session = sessions.find(s => s.id === picked) ?? sessions.find(s => activity.states.get(s.id) === 'waiting') ?? sessions.at(-1);
  const id = session?.id;
  const [work, setWork] = useState<SessionWork>();
  const [readError, setReadError] = useState(false);
  useEffect(() => {
    if (!id || !ready) return;
    let active = true;
    setReadError(false);
    void project.sessionWork(id).then(
      value => { if (active && value.sessionId === id) { setWork(value); setReadError(false); } },
      () => { if (active) setReadError(true); },
    );
    return () => { active = false; };
  }, [id, project, ready, snapshot.cursor]);
  const status = !readError && work?.sessionId === id ? work?.status : id ? activity.states.get(id) : undefined;
  const question = id ? activity.questions.get(id) : undefined;
  const related = id ? sessionTasks(id, tasks) : [];
  const name = (agentId: string) => snapshot.graph.agents.find(a => a.id === agentId)?.name ?? agentId;
  return <div className="session-inspection">
    <div className="inspector-eyebrow">Агент проекта</div>
    <h3>{agent.name}</h3>
    {!session ? <p className="inspector-note">У этого агента пока нет разговоров. Назначьте ему поручение в обзоре работ.</p> : <>
      <div className="session-heading">
        <h4>Разговор</h4>
        <span className={`state-label state-${status ?? 'unknown'}`}>{status && sessionLabels[status] || 'Нет данных'}</span>
      </div>
      {sessions.length === 1 ? <div className="session-identity">
        <code title={session.id}>{session.id.slice(0, 8)}</code>
        <span>{snapshot.runs.find(r => r.id === session.runId)?.goal ?? 'Личный разговор'}</span>
      </div> : <label className="session-select">
        <span className="sr-only">Разговор агента</span>
        <select value={session.id} onChange={(event) => setPicked(event.target.value)}>
          {sessions.map(item => <option key={item.id} value={item.id}>
            {snapshot.runs.find(r => r.id === item.runId)?.goal ?? 'Личный разговор'} · {item.id.slice(0, 8)}
          </option>)}
        </select>
      </label>}
      {(!ready || readError) && <p className="inspector-note" role="status">Не удалось обновить состояние разговора.</p>}
      {status === 'waiting' && <div className="wait-cause">
        <strong>{question?.status === 'blocked' ? 'Ответ заблокирован' : 'Причина ожидания'}</strong>
        <p>{question ? (question.status === 'blocked' ? 'Вопрос заблокирован' : 'Ждёт ответа') + ' · ' + name(question.targetAgentId)
          : 'Ядро не сообщило причину ожидания.'}</p>
        {question?.status === 'blocked' && question.blockReason === 'question_link_revoked' &&
          <p>Разрешение на вопрос отозвано.</p>}
        {question && <blockquote>{question.text}</blockquote>}
      </div>}
      <div className="session-heading"><h4>Связанные поручения</h4><span className="item-count">{related.length}</span></div>
      {boardError && <p className="inspector-note">{boardError}</p>}
      {related.length > 0 ? <ul className="inspector-tasks">{related.map(task => <li key={task.id}>
        <button type="button" onClick={() => onTask(task.id, agent.id)}>
          <span className="task-meta">{task.sessionId === id ? 'Исполняет' : 'Поставил поручение'} · {taskLabels[task.status]}</span>
          <strong>{task.title}<span aria-hidden="true">↗</span></strong>
          {task.transferToAgentId && <small>Передача · {name(task.transferToAgentId)}</small>}
        </button>
      </li>)}</ul> : !boardError && <p className="inspector-note">В этом разговоре пока нет поручений на доске.</p>}
      <button className="link-button session-history-link" type="button" onClick={() => onSession(session.id)}>Открыть разговор →</button>
    </>}
  </div>;
}
