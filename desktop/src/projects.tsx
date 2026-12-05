import { useEffect, useRef, useState } from 'react';
import type { FormEvent } from 'react';
import { errorMessage } from './llm';
import type { Harness, ServiceTarget } from './llm';

export interface KernelProject {
  id: string;
  kind: 'personal' | 'repository';
  directory: string | null;
  personalSessionId: string | null;
}
export interface KernelRun { id: string; goal: string; entrySessionId: string; }
interface KernelSession { id: string; runId: string | null; agentId: string; }
interface KernelEvent { cursor: string; type: string; }
export interface KernelMessage { id: string; role: string; text: string; }
export interface KernelSnapshot {
  project: KernelProject;
  graph: { revision: number; entryAgentId: string | null; agents: { id: string; name?: string }[] };
  runs: KernelRun[];
  sessions: KernelSession[];
  cursor: string;
}
export type KernelChanges =
  | { page: { nextCursor: string; events: KernelEvent[] } }
  | { snapshot: KernelSnapshot };

function projectName(project: KernelProject) {
  return project.directory || 'Личное пространство';
}

interface ProjectsProps { api: Harness; target: ServiceTarget; ready: boolean; }

export function Projects({ api, target, ready }: ProjectsProps) {
  const [projects, setProjects] = useState<KernelProject[]>([]);
  const [project, setProject] = useState<KernelProject>();
  const [directory, setDirectory] = useState('');
  const [pending, setPending] = useState(false);
  const [error, setError] = useState('');

  useEffect(() => {
    if (!ready) return;
    let active = true;
    void api.listKernelProjects(target.id).then(
      (items) => { if (active) { setProjects(items); setError(''); } },
      (failure: unknown) => { if (active) setError(errorMessage(failure, 'Не удалось прочитать проекты.')); },
    );
    return () => { active = false; };
  }, [api, ready, target.id]);

  async function open(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    setPending(true);
    try {
      const opened = await api.openKernelProject(target.id, directory.trim());
      setProjects((current) => current.some(({ id }) => id === opened.id) ? current : [...current, opened]);
      setProject(opened);
      setError('');
    } catch (failure) {
      setError(errorMessage(failure, 'Не удалось открыть репозиторий.'));
    } finally {
      setPending(false);
    }
  }

  return <>
    <header className="page-heading"><h1>Проекты</h1></header>
    <form className="surface" onSubmit={(event) => void open(event)}>
      <label htmlFor="repository-path">Путь к репозиторию на хосте «{target.label}»</label>
      <input id="repository-path" value={directory} onChange={(event) => setDirectory(event.target.value)} required />
      <button className="primary" type="submit" disabled={!ready || pending}>Открыть репозиторий</button>
    </form>
    {error ? <p className="notice error" role="alert">{error}</p> : null}
    <ul className="project-list">
      {projects.map((item) => <li key={item.id}>
        <button type="button" aria-pressed={project?.id === item.id} onClick={() => setProject(item)}>
          {projectName(item)}
        </button>
      </li>)}
    </ul>
    {project && <ProjectDetails key={project.id} api={api} target={target} ready={ready} project={project} />}
  </>;
}

function ProjectDetails({ api, target, ready, project }: ProjectsProps & { project: KernelProject }) {
  const [snapshot, setSnapshot] = useState<KernelSnapshot>();
  const [events, setEvents] = useState<KernelEvent[]>([]);
  const [selectedSession, setSelectedSession] = useState('');
  const [messages, setMessages] = useState<KernelMessage[]>([]);
  const [readError, setReadError] = useState('');
  const [runError, setRunError] = useState('');
  const [goal, setGoal] = useState('');
  const [pending, setPending] = useState(false);
  const cursor = useRef('');
  const pendingCommand = useRef<{ id: string; goal: string } | null>(null);
  const sessionId = selectedSession || snapshot?.sessions[0]?.id;

  useEffect(() => {
    if (!ready) return;
    let stopped = false;
    let timer: number | undefined;
    async function poll() {
      try {
        if (!cursor.current) {
          const next = await api.getKernelSnapshot(target.id, project.id);
          if (stopped) return;
          setSnapshot(next);
          cursor.current = next.cursor;
        } else {
          const changes = await api.getKernelChanges(target.id, project.id, cursor.current);
          if (stopped) return;
          if ('snapshot' in changes) {
            setSnapshot(changes.snapshot);
            setEvents([]);
            cursor.current = changes.snapshot.cursor;
          } else if (changes.page.events.length) {
            const next = await api.getKernelSnapshot(target.id, project.id);
            if (stopped) return;
            setSnapshot(next);
            const { events: received, nextCursor } = changes.page;
            setEvents((current) => [...current, ...received].slice(-100));
            cursor.current = nextCursor;
          }
        }
        setReadError('');
      } catch (failure) {
        if (!stopped) setReadError(errorMessage(failure, 'Не удалось прочитать события проекта.'));
      } finally {
        if (!stopped) timer = window.setTimeout(poll, 2_000);
      }
    }
    void poll();
    return () => { stopped = true; window.clearTimeout(timer); };
  }, [api, ready, target.id, project.id]);

  useEffect(() => {
    if (!ready || !sessionId) return;
    let active = true;
    void api.getKernelMessages(target.id, project.id, sessionId).then(
      (history) => { if (active) setMessages(history); },
      (failure: unknown) => { if (active) setReadError(errorMessage(failure, 'Не удалось прочитать историю сессии.')); },
    );
    return () => { active = false; };
  }, [api, ready, target.id, project.id, sessionId, events]);

  async function startRun(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const text = goal.trim();
    if (!text || pending) return;
    if (pendingCommand.current?.goal !== text) pendingCommand.current = { id: crypto.randomUUID(), goal: text };
    setPending(true);
    try {
      const run = await api.startKernelRun(target.id, project.id, pendingCommand.current.id, text);
      setSelectedSession(run.entrySessionId);
      setGoal('');
      pendingCommand.current = null;
      setRunError('');
    } catch (failure) {
      setRunError(errorMessage(failure, 'Не удалось запустить работу. Повторите после восстановления связи.'));
    } finally {
      setPending(false);
    }
  }

  return <section className="surface project-details" aria-label="Состояние проекта">
    <h2>{projectName(project)}</h2>
    <p className="field-note">ID проекта {project.id}</p>
    {snapshot && <>
      <h3>Граф</h3>
      <ul>{snapshot.graph.agents.map((agent) => <li key={agent.id}>{agent.name || agent.id}</li>)}</ul>
      {snapshot.graph.entryAgentId ? null : <p>Настройте входную вершину проекта.</p>}
      <h3>Запуски</h3>
      <form className="run-form" onSubmit={(event) => void startRun(event)}>
        <label htmlFor="run-goal">Цель запуска</label>
        <input id="run-goal" value={goal} onChange={(event) => setGoal(event.target.value)} required maxLength={1000} />
        <button type="submit" disabled={!ready || pending || !snapshot.graph.entryAgentId}>Запустить</button>
      </form>
      {runError && <p className="notice error" role="alert">{runError}</p>}
      <ul>{snapshot.runs.map((run) => <li key={run.id}>
        <button type="button" onClick={() => { setMessages([]); setSelectedSession(run.entrySessionId); }}>
          {run.goal} · {run.id}
        </button>
      </li>)}</ul>
      <h3>История сессии</h3>
      {sessionId && <p className="field-note">ID сессии {sessionId}</p>}
      <ul>{messages.map((message) => <li key={message.id}>{message.text}</li>)}</ul>
      <h3>События с момента подключения</h3>
      <ul>{events.map((event) => <li key={event.cursor}>{event.type} · {event.cursor}</li>)}</ul>
    </>}
    {readError && <p className="notice error" role="alert">{readError}</p>}
  </section>;
}
