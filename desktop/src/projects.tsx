import { useEffect, useMemo, useRef, useState } from 'react';
import type { FormEvent } from 'react';
import { errorMessage } from './llm';
import type { Harness, ServiceTarget } from './llm';
import { projectApi } from './project-api';
import type {
  ComparisonSide, KernelEvent, KernelGraph, KernelMessage, KernelProject, KernelSnapshot, KernelTask, ProjectApi,
} from './project-api';
import { ProjectAcceptance } from './project-acceptance';
import { ProjectBoard } from './project-board';
import { emptyActivity, foldActivity } from './graph-activity';
import { ProjectBudgets } from './project-budgets';
import { ProjectGraph } from './project-graph';
import { ProjectCommandReview } from './project-command-review';
import { ProjectMemory } from './project-memory';
import { ProjectPresetSelector } from './project-preset-selector';
import { ProjectPresets } from './project-presets';
import { ProjectComparison } from './project-comparison';
import { RunObservability } from './usage-dashboard';

function turnStatus(state: string) {
  switch (state) {
    case 'budget_policy_missing': return 'Ход приостановлен. Задайте бюджет проекта и текущего запуска.';
    case 'budget_exhausted': return 'Ход приостановлен. Остатка бюджета не хватает на следующий запрос.';
    case 'budget_unverifiable': return 'Ход приостановлен. Служба не может проверить доступный бюджет.';
    default: return state;
  }
}

function projectName(project: KernelProject) {
  return project.directory?.split(/[\\/]/).filter(Boolean).at(-1) || 'Личное пространство';
}

interface ProjectsProps { api: Harness; target: ServiceTarget; ready: boolean; }

export function Projects({ api, target, ready }: ProjectsProps) {
  const service = useMemo(() => projectApi(api, target.id), [api, target.id]);
  const [projects, setProjects] = useState<KernelProject[]>([]);
  const [showing, setShowing] = useState('');
  const [visited, setVisited] = useState<string[]>([]);
  const [directory, setDirectory] = useState('');
  const [opening, setOpening] = useState(false);
  const [pending, setPending] = useState(false);
  const [error, setError] = useState('');

  useEffect(() => {
    if (!ready) return;
    let active = true;
    void service.list().then(
      (items) => { if (active) { setProjects(items); setError(''); } },
      (failure: unknown) => { if (active) setError(errorMessage(failure, 'Не удалось прочитать проекты.')); },
    );
    return () => { active = false; };
  }, [ready, service]);

  function select(project: KernelProject) {
    setVisited((current) => current.includes(project.id) ? current : [...current, project.id]);
    setShowing(project.id);
    setOpening(false);
  }

  async function open(load: () => Promise<KernelProject>) {
    if (!ready || pending) return;
    setPending(true);
    try {
      const opened = await load();
      setProjects((current) => current.some(({ id }) => id === opened.id) ? current : [...current, opened]);
      select(opened);
      setError('');
    } catch (failure) {
      setError(errorMessage(failure, 'Не удалось открыть пространство.'));
    } finally {
      setPending(false);
    }
  }

  return <>
    <header className="page-heading projects-heading"><h1>Проекты</h1>
      {showing && <button type="button" aria-expanded={opening} onClick={() => setOpening(!opening)}>Открыть проект</button>}
    </header>
    {(!showing || opening) && <form className="surface" onSubmit={(event) => {
      event.preventDefault();
      void open(() => service.open(directory.trim()));
    }}>
      <label htmlFor="repository-path">Путь к репозиторию на хосте «{target.label}»</label>
      <input id="repository-path" value={directory} onChange={(event) => setDirectory(event.target.value)} required />
      <div className="project-toolbar">
        <button className="primary" type="submit" disabled={!ready || pending}>Открыть репозиторий</button>
        <button type="button" disabled={!ready || pending} onClick={() => void open(service.openPersonal)}>Личное пространство</button>
      </div>
    </form>}
    {error ? <p className="notice error" role="alert">{error}</p> : null}
    <ul className="project-list">
      {projects.map((item) => <li key={item.id}>
        <button type="button" aria-pressed={showing === item.id} title={item.directory ?? ''} onClick={() => select(item)}>
          {projectName(item)}
        </button>
      </li>)}
    </ul>
    {projects.filter(({ id }) => visited.includes(id)).map((item) => (
      <div key={item.id} hidden={showing !== item.id}>
        <ProjectDetails service={service} project={item} ready={ready && showing === item.id}
          viewportKey={JSON.stringify([target.mode, target.label, target.address, item.id])} />
      </div>
    ))}
  </>;
}

type ProjectPage = 'graph' | 'board' | 'history' | 'presets' | 'comparisons' | 'commands' | 'memory' | 'budgets';

function ProjectDetails({ service, project, ready, viewportKey }: {
  service: ProjectApi; project: KernelProject; ready: boolean; viewportKey: string;
}) {
  const api = useMemo(() => service.forProject(project.id), [service, project.id]);
  const [snapshot, setSnapshot] = useState<KernelSnapshot>();
  const [tasks, setTasks] = useState<KernelTask[]>([]);
  const [boardRevision, refreshBoard] = useState(0);
  const [activity, setActivity] = useState(emptyActivity);
  const replay = useRef<{
    after: string; until: string; activity: ReturnType<typeof emptyActivity>; live: KernelEvent[];
  } | null>(null);
  const [selectedTask, setSelectedTask] = useState('');
  const [returnAgent, setReturnAgent] = useState('');
  const projectBody = useRef<HTMLElement>(null);
  const [events, setEvents] = useState<KernelEvent[]>([]);
  const [selectedSession, setSelectedSession] = useState('');
  const [selectedRun, setSelectedRun] = useState('');
  const [comparisonGraphs, setComparisonGraphs] = useState<Record<string, KernelGraph>>({});
  const [prompt, setPrompt] = useState('');
  const [turnPending, setTurnPending] = useState(false);
  const [turnState, setTurnState] = useState('');
  const [turnRefresh, setTurnRefresh] = useState(0);
  const [messages, setMessages] = useState<KernelMessage[]>([]);
  const [readError, setReadError] = useState('');
  const [boardError, setBoardError] = useState('');
  const [historyError, setHistoryError] = useState('');
  const [runError, setRunError] = useState('');
  const [goal, setGoal] = useState('');
  const [pending, setPending] = useState(false);
  const [page, setPage] = useState<ProjectPage>('graph');
  const cursor = useRef('');
  const turn = useRef<{ id: string; sessionId: string; text: string } | null>(null);
  const visibleSession = useRef<string | undefined>(undefined);
  const pendingCommand = useRef<{ id: string; goal: string } | null>(null);
  const sessionId = selectedSession || snapshot?.sessions[0]?.id;
  visibleSession.current = sessionId;
  const session = snapshot?.sessions.find((entry) => entry.id === sessionId);
  const activeGraph = session?.runId ? comparisonGraphs[session.runId] ?? snapshot?.graph : snapshot?.graph;
  const selectedAgent = activeGraph?.agents.find((agent) => agent.id === session?.agentId);
  const agentName = (id: string) => (comparisonGraphs[selectedRun] ?? snapshot?.graph)?.agents.find((agent) => agent.id === id)?.name ?? id;

  useEffect(() => {
    if (!ready) return;
    let stopped = false;
    let timer: number | undefined;
    function applySnapshot(next: KernelSnapshot) {
      setSnapshot((previous) => previous && previous.graph.revision > next.graph.revision
        ? { ...next, graph: previous.graph } : next);
    }
    let replaying = false;
    async function restoreActivity() {
      const history = replay.current;
      if (!history || replaying) return;
      replaying = true;
      try {
        while (history.after !== history.until) {
          const past = await api.changes(history.after);
          if (stopped || replay.current !== history) return;
          if ('snapshot' in past || !past.page.events.length) break;
          const end = past.page.events.findIndex((event) => event.cursor === history.until);
          const batch = end < 0 ? past.page.events : past.page.events.slice(0, end + 1);
          history.activity = foldActivity(history.activity, batch);
          history.after = batch[batch.length - 1].cursor;
        }
        setActivity(foldActivity(history.activity, history.live));
        replay.current = null;
      } catch {
        // Resume from the last successful page on the next poll. Live state remains available.
      } finally {
        replaying = false;
      }
    }
    async function poll() {
      try {
        if (!cursor.current) {
          const next = await api.snapshot();
          if (stopped) return;
          applySnapshot(next);
          cursor.current = next.cursor;
          if (project.kind === 'repository') {
            replay.current = { after: project.id + ':0', until: next.cursor, activity: emptyActivity(), live: [] };
          }
        } else {
          const changes = await api.changes(cursor.current);
          if (stopped) return;
          if ('snapshot' in changes) {
            applySnapshot(changes.snapshot);
            setEvents([]);
            setActivity(emptyActivity());
            replay.current = { after: project.id + ':0', until: changes.snapshot.cursor, activity: emptyActivity(), live: [] };
            cursor.current = changes.snapshot.cursor;
          } else if (changes.page.events.length) {
            const next = await api.snapshot();
            if (stopped) return;
            applySnapshot(next);
            const { events: received, nextCursor } = changes.page;
            setEvents((current) => [...current, ...received].slice(-100));
            setActivity((current) => foldActivity(current, received));
            if (replay.current) replay.current.live.push(...received.filter(event =>
              event.type === 'session.state_changed' || event.type.startsWith('question.')));
            cursor.current = nextCursor;
          }
        }
        void restoreActivity();
        setReadError('');
      } catch (failure) {
        if (!stopped) setReadError(errorMessage(failure, 'Не удалось прочитать события проекта.'));
      } finally {
        if (!stopped) timer = window.setTimeout(poll, 1200);
      }
    }
    void poll();
    return () => { stopped = true; window.clearTimeout(timer); };
  }, [api, project.id, project.kind, ready]);

  useEffect(() => {
    if (!ready || !sessionId) return;
    let active = true;
    void api.messages(sessionId).then(
      (history) => { if (active) { setMessages(history); setHistoryError(''); } },
      (failure: unknown) => { if (active) setHistoryError(errorMessage(failure, 'Не удалось прочитать историю сессии.')); },
    );
    return () => { active = false; };
  }, [api, ready, sessionId, events, turnRefresh]);

  useEffect(() => {
    if (!ready || project.kind === 'personal') return;
    let active = true;
    void api.board().then(
      ({ tasks: current }) => { if (active) { setTasks(current); setBoardError(''); } },
      (failure: unknown) => { if (active) setBoardError(errorMessage(failure, 'Не удалось прочитать доску.')); },
    );
    return () => { active = false; };
  }, [api, boardRevision, events, project.kind, ready]);

  function returnToGraph() {
    setPage('graph');
    requestAnimationFrame(() => projectBody.current?.querySelector<HTMLElement>(
      `.react-flow__node[data-id="${CSS.escape(returnAgent)}"]`,
    )?.focus({ preventScroll: true }));
    setReturnAgent('');
  }

  function showTask(id: string, agentId: string) {
    setSelectedTask(id);
    setReturnAgent(agentId);
    setPage('board');
    requestAnimationFrame(() => projectBody.current?.querySelector<HTMLElement>('.selected-task h3')?.focus());
  }

  function openSession(id: string) {
    if (sessionId !== id) {
      setMessages([]);
      setPrompt('');
      setTurnState('');
    }
    setSelectedSession(id);
    const runId = snapshot?.sessions.find(entry => entry.id === id)?.runId;
    if (runId) setSelectedRun(runId);
    setPage('history');
  }

  function openComparisonRun(side: ComparisonSide) {
    setComparisonGraphs((graphs) => ({ ...graphs, [side.runId]: side.graph }));
    setSelectedRun(side.runId);
    openSession(side.entrySessionId);
  }

  async function startRun(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const text = goal.trim();
    if (!text || pending) return;
    if (pendingCommand.current?.goal !== text) pendingCommand.current = { id: crypto.randomUUID(), goal: text };
    setPending(true);
    try {
      const run = await api.startRun(pendingCommand.current.id, text);
      setSelectedRun(run.id);
      openSession(run.entrySessionId);
      setGoal('');
      pendingCommand.current = null;
      setRunError('');
    } catch (failure) {
      setRunError(errorMessage(failure, 'Не удалось запустить работу. Повторите после восстановления связи.'));
    } finally {
      setPending(false);
    }
  }

  async function sendPrompt(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const text = prompt.trim();
    if (!text || !sessionId || !ready || turnPending) return;
    if (turn.current?.sessionId !== sessionId || turn.current.text !== text) {
      turn.current = { id: crypto.randomUUID(), sessionId, text };
    }
    const sending = turn.current;
    setTurnPending(true);
    setTurnState('');
    try {
      const outcome = await api.executeTurn(sessionId, sending.id, text);
      if (outcome.state !== 'running') {
        if (visibleSession.current === sending.sessionId) setPrompt('');
        turn.current = null;
      }
      if (outcome.state !== 'completed' && visibleSession.current === sending.sessionId) setTurnState(turnStatus(outcome.state));
      setTurnRefresh((value) => value + 1);
    } catch (failure) {
      if (visibleSession.current === sending.sessionId) {
        setTurnState(errorMessage(failure, 'Не удалось подтвердить отправку.'));
      }
    } finally {
      setTurnPending(false);
    }
  }

  return <section ref={projectBody} className="surface project-details" aria-label="Состояние проекта">
    <details className="project-id"><summary><h2>{projectName(project)}</h2></summary>
      <p className="field-note">ID проекта {project.id}</p>
      {project.directory && <p className="field-note">{project.directory}</p>}
    </details>
    {snapshot && <>
      <nav className="project-toolbar" aria-label="Раздел проекта">
        <button type="button" aria-pressed={page === 'graph'} onClick={() => returnAgent ? returnToGraph() : setPage('graph')}>Граф</button>
        {project.kind === 'repository' && (
          <button type="button" aria-pressed={page === 'board'} onClick={() => { setReturnAgent(''); setPage('board'); }}>Доска</button>
        )}
        <button type="button" aria-pressed={page === 'history'} onClick={() => setPage('history')}>История</button>
        {project.kind === 'repository' && <>
          <button type="button" aria-pressed={page === 'presets'} onClick={() => setPage('presets')}>Пресеты</button>
          <button type="button" aria-pressed={page === 'comparisons'} onClick={() => setPage('comparisons')}>Сравнение</button>
        </>}
        {project.kind === 'repository' && <button type="button" aria-pressed={page === 'commands'}
          onClick={() => setPage('commands')}>Команды</button>}
        <button type="button" aria-pressed={page === 'memory'} onClick={() => setPage('memory')}>Память</button>
        <button type="button" aria-pressed={page === 'budgets'} onClick={() => setPage('budgets')}>Бюджет</button>
      </nav>
      <div className="project-options">
        <details className="run-entry"><summary>Новый запуск</summary>
          <form className="run-form" onSubmit={(event) => void startRun(event)}>
            <label htmlFor={`run-goal-${project.id}`}>Цель запуска</label>
            <input id={`run-goal-${project.id}`} value={goal} onChange={(event) => setGoal(event.target.value)} required maxLength={1000} />
            <button type="submit" disabled={!ready || pending || !snapshot.graph.entryAgentId}>Запустить</button>
          </form>
        </details>
        {project.kind === 'repository' && page === 'graph' && <details className="project-presets">
          <summary>Пресет проекта</summary>
          <ProjectPresetSelector loadPresets={service.presets} createPreset={service.createPreset} project={api} ready={ready}
            onApplied={(graph) => setSnapshot((current) => current && { ...current, graph })} />
        </details>}
      </div>
      {runError && <p className="notice error" role="alert">{runError}</p>}
      <div hidden={page !== 'graph'}>
        <ProjectGraph snapshot={snapshot} project={api} tasks={tasks} viewportKey={viewportKey} ready={ready}
          visible={page === 'graph'} activity={activity} boardError={boardError} onTask={showTask}
          onGraph={(graph) => setSnapshot((current) => current && { ...current, graph })} onSession={openSession} />
      </div>
      {project.kind === 'repository' && <div hidden={page !== 'board'}>
        {boardError
          ? <p className="notice error" role="alert">{boardError}</p>
          : <ProjectBoard snapshot={snapshot} tasks={tasks} project={api} ready={ready}
              selectedTask={selectedTask} onSelect={setSelectedTask} onBack={returnAgent ? returnToGraph : undefined} onSession={openSession}
              onRun={(runId) => {
                const session = snapshot.runs.find((run) => run.id === runId)?.entrySessionId;
                setSelectedRun(runId);
                if (session) openSession(session);
              }} onChanged={() => refreshBoard((revision) => revision + 1)} />}
      </div>}
      {project.kind === 'repository' && <>
        <div hidden={page !== 'presets'}>
          <ProjectPresets service={service} project={api} projectId={project.id} ready={ready && page === 'presets'}
            onApplied={(graph) => setSnapshot((current) => current && { ...current, graph })} />
        </div>
        <div hidden={page !== 'comparisons'}>
          <ProjectComparison service={service} project={api} ready={ready && page === 'comparisons'}
            suggestedBase={snapshot.runs.slice().reverse().find((run) => run.gitBase)?.gitBase}
            onOpenRun={openComparisonRun} />
        </div>
      </>}
      {project.kind === 'repository' && <div hidden={page !== 'commands'}>
        <ProjectCommandReview project={api} active={page === 'commands'} ready={ready} agentName={agentName} />
      </div>}
      {page === 'budgets' && <ProjectBudgets project={api} ready={ready} runs={snapshot.runs} />}
      {page === 'memory' && (sessionId
        ? <ProjectMemory key={sessionId} project={api} sessionId={sessionId} ready={ready} />
        : <p className="field-note">Откройте сессию проекта для поиска по памяти.</p>)}
      <div hidden={page !== 'history'} className="project-history">
        <h3>Запуски</h3>
        <ul>{snapshot.runs.map((run) => <li key={run.id}>
          <button type="button" aria-pressed={selectedRun === run.id} onClick={() => {
            setSelectedRun(run.id);
            openSession(run.entrySessionId);
          }}>{run.goal} · {run.id}</button>
          <p className="field-note">Ответственный {agentName(run.responsibleAgentId)}</p>
        </li>)}</ul>
        <h3>История сессии</h3>
        {sessionId && <p className="field-note">ID сессии {sessionId}</p>}
        {historyError && <p className="notice error" role="alert">{historyError}</p>}
        <ul>{messages.map((message) => <li key={message.id}>{message.text}</li>)}</ul>
        {selectedAgent?.route?.connectionId && selectedAgent.route.model && <form className="graph-form" onSubmit={(event) => void sendPrompt(event)}>
          <label>Сообщение <textarea name="prompt" value={prompt} onChange={(event) => setPrompt(event.target.value)}
            required maxLength={32000} /></label>
          <button type="submit" disabled={!ready || turnPending}>Отправить</button>
        </form>}
        {turnState && <p className="notice" role="status">{turnState}</p>}
        {selectedRun && <RunObservability key={`observability:${selectedRun}`} project={api} runId={selectedRun}
          ready={ready && page === 'history'} cursor={events.at(-1)?.cursor ?? ''} />}
        {selectedRun && <ProjectAcceptance key={`acceptance:${selectedRun}`} project={api} runId={selectedRun}
          ready={ready && page === 'history'} eventCursor={events.at(-1)?.cursor ?? ''} agentName={agentName} />}
        <h3>События с момента подключения</h3>
        <ul>{events.map((event) => <li key={event.cursor}>{event.type} · {event.cursor}</li>)}</ul>
      </div>
    </>}
    {readError && <p className="notice error" role="alert">{readError}</p>}
  </section>;
}
