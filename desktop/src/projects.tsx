import { useEffect, useId, useMemo, useRef, useState } from 'react';
import { createPortal } from 'react-dom';
import { NewWork } from './new-work';
import { WorkOverview } from './work-overview';
import type { WorkDecision } from './work-overview';
import { personalChatChoices, personalChatTitle, restoreProject } from './work-overview-model';
import type { FormEvent } from 'react';
import { errorMessage } from './llm';
import type { Harness, ServiceTarget } from './llm';
import { projectApi } from './project-api';
import type {
  ComparisonSide, KernelEvent, KernelGraph, KernelMessage, KernelProject, KernelSnapshot, KernelTask, ProjectApi,
} from './project-api';
import { ProjectAcceptance } from './project-acceptance';
import { ProjectDelegation } from './project-delegation';
import { PersonalCalendarProposals } from './personal-calendar-proposals';
import { ProjectBoard } from './project-board';
import { emptyActivity, foldActivity } from './graph-activity';
import { ProjectBudgets } from './project-budgets';
import { ProjectGraph } from './project-graph';
import { ProjectCommandReview } from './project-command-review';
import { ConversationMessages, DeleteConversation } from './project-memory';
import { ProjectDocuments } from './project-documents';
import { ProjectMcp } from './project-mcp';
import { ProjectPresets } from './project-presets';
import { ProjectComparison } from './project-comparison';
import { RunObservability } from './usage-dashboard';

function turnStatus(state: string, projectKind: KernelProject['kind']) {
  switch (state) {
    case 'budget_policy_missing': return projectKind === 'personal'
      ? 'Откройте «Инструменты» → «Бюджет» и задайте общий бюджет личного пространства.'
      : 'Ход приостановлен. Задайте бюджет проекта и текущего запуска.';
    case 'budget_exhausted': return 'Ход приостановлен. Остатка бюджета не хватает на следующий запрос.';
    case 'budget_unverifiable': return 'Ход приостановлен. Служба не может проверить доступный бюджет.';
    default: return state;
  }
}

function projectName(project: KernelProject) {
  return project.directory?.split(/[\\/]/).filter(Boolean).at(-1) || 'Личное пространство';
}

interface ProjectWorkspace {
  projects: KernelProject[];
  showing: string;
  visited: string[];
}

function withSelection(projects: KernelProject[], showing: string, visited: string[]): ProjectWorkspace {
  const available = visited.filter(id => projects.some(item => item.id === id));
  if (showing && !available.includes(showing)) available.push(showing);
  return { projects, showing, visited: available };
}

function RemoveProjectDialog({ project, ready, remove, onCancel, onRemoved }: {
  project: KernelProject; ready: boolean; remove: (id: string) => Promise<void>;
  onCancel: () => void; onRemoved: () => void;
}) {
  const dialog = useRef<HTMLDialogElement>(null);
  const title = useId();
  const description = useId();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');

  useEffect(() => {
    const element = dialog.current!;
    element.showModal();
    return () => element.close();
  }, []);

  async function confirm() {
    if (!ready || busy) return;
    setBusy(true);
    setError('');
    try {
      await remove(project.id);
      onRemoved();
    } catch (failure) {
      setError(errorMessage(failure, 'Не удалось убрать проект.'));
      setBusy(false);
    }
  }

  return <dialog ref={dialog} className="remove-project-dialog" aria-labelledby={title} aria-describedby={description}
    onCancel={event => { event.preventDefault(); if (!busy) onCancel(); }}>
    <h3 id={title}>Убрать «{projectName(project)}» из Graph Harness?</h3>
    <div id={description}><p className="field-note">{project.directory}</p>
      <p>Папка и Git останутся на диске. Откройте эту папку снова, чтобы вернуть разговоры, граф и поручения.</p></div>
    {error && <p className="notice error" role="alert">{error}</p>}
    <div className="actions">
      <button type="button" autoFocus disabled={busy} onClick={onCancel}>Отмена</button>
      <button type="button" disabled={!ready || busy} onClick={() => void confirm()}>{busy ? 'Убираю…' : 'Убрать проект'}</button>
    </div>
  </dialog>;
}

interface ProjectsProps { api: Harness; target: ServiceTarget; ready: boolean; navigation:HTMLElement | null; onShow:()=>void; }

export function Projects({ api, target, ready, navigation, onShow }: ProjectsProps) {
  const service = useMemo(() => projectApi(api, target.id), [api, target.id]);
  const [{ projects, showing, visited }, setWorkspace] = useState<ProjectWorkspace>({ projects: [], showing: '', visited: [] });
  const listChanges = useRef<Map<string, KernelProject | null> | null>(null);
  const [menu, setMenu] = useState('');
  const [confirming, setConfirming] = useState<KernelProject | null>(null);
  const menuTrigger = useRef<HTMLButtonElement | null>(null);
  const list = useRef<HTMLUListElement>(null);
  const addButton = useRef<HTMLButtonElement>(null);
  const restoreFocus = useRef(false);
  const [loaded,setLoaded] = useState(false);
  const preference='graph-harness:project:'+JSON.stringify([target.mode,target.address]);
  const [directory, setDirectory] = useState('');
  const [newName, setNewName] = useState('');
  const createRequest = useRef<{ name: string; id: string } | null>(null);
  const [opening, setOpening] = useState(false);
  const [pending, setPending] = useState(false);
  const [error, setError] = useState('');

  useEffect(() => {
    if (!ready) return;
    const changes = new Map<string, KernelProject | null>();
    listChanges.current = changes;
    void service.list().then(
      (items) => {
        if (listChanges.current !== changes) return;
        listChanges.current = null;
        const latest = new Map(items.map(item => [item.id, item]));
        for (const [id, project] of changes) {
          if (project) latest.set(id, project);
          else latest.delete(id);
        }
        const available = [...latest.values()];
        let saved = '';
        try { saved = localStorage.getItem(preference) ?? ''; } catch { /* Optional local preference. */ }
        setWorkspace(current => withSelection(available,
          restoreProject(available, current.showing || saved), current.visited));
        setLoaded(true);
        setError('');
      },
      (failure: unknown) => {
        if (listChanges.current !== changes) return;
        listChanges.current = null;
        setError(errorMessage(failure, 'Не удалось прочитать проекты.'));
      },
    );
    return () => { listChanges.current = null; };
  }, [ready, service, preference]);

  useEffect(() => {
    if (!loaded) return;
    try {
      if (showing) localStorage.setItem(preference, showing);
      else localStorage.removeItem(preference);
    } catch { /* Optional local preference. */ }
  }, [loaded, showing, preference]);

  useEffect(() => {
    if (confirming || !restoreFocus.current) return;
    restoreFocus.current = false;
    const target = menuTrigger.current?.isConnected ? menuTrigger.current
      : list.current?.querySelector<HTMLButtonElement>('[aria-pressed="true"]') ?? addButton.current;
    target?.focus();
  }, [confirming]);

  function select(project: KernelProject) {
    setWorkspace(current => withSelection(
      current.projects.some(item => item.id === project.id) ? current.projects : [...current.projects, project],
      project.id, current.visited));
    setMenu('');
    onShow();
    setOpening(false);
  }

  async function open(load: () => Promise<KernelProject | null>) {
    if (!ready || pending) return;
    setPending(true);
    try {
      setError('');
      const opened = await load();
      if (!opened) return;
      listChanges.current?.set(opened.id, opened);
      select(opened);
      setNewName('');
      createRequest.current = null;
      setError('');
    } catch (failure) {
      setError(errorMessage(failure, 'Не удалось открыть пространство.'));
    } finally {
      setPending(false);
    }
  }

  function finishRemoval(project: KernelProject) {
    listChanges.current?.set(project.id, null);
    setWorkspace(current => {
      const remaining = current.projects.filter(item => item.id !== project.id);
      const next = current.showing === project.id ? restoreProject(remaining, '') : current.showing;
      return withSelection(remaining, next, current.visited);
    });
    setConfirming(null);
  }

  const projectList = <><ul className="project-list" ref={list}>{projects.map(item =>
    <li key={item.id} className="project-list-row"
      onBlur={event => { if (!event.currentTarget.contains(event.relatedTarget)) setMenu(current => current === item.id ? '' : current); }}
      onKeyDown={event => {
        if (menu === item.id && event.key === 'Escape') {
          event.preventDefault();
          setMenu('');
          menuTrigger.current?.focus();
        }
      }}>
      <button type="button" aria-pressed={showing === item.id} title={item.directory ?? ''} onClick={() => select(item)}>{projectName(item)}</button>
      {item.kind === 'repository' && <button type="button" className="project-actions-toggle"
        aria-label={`Действия с проектом «${projectName(item)}»`} aria-expanded={menu === item.id}
        onClick={event => {
          menuTrigger.current = event.currentTarget;
          setMenu(menu === item.id ? '' : item.id);
        }}>⋯</button>}
      {menu === item.id && <button type="button" className="project-remove-action" disabled={pending}
        onClick={() => { setMenu(''); setConfirming(item); restoreFocus.current = true; onShow(); }}>Убрать из Graph Harness…</button>}
    </li>)}</ul>
    <button ref={addButton} className="link-button open-project" onClick={() => { onShow(); setOpening(true); }}>Добавить проект</button></>;
  return <>
    {navigation ? createPortal(projectList, navigation) : projectList}
    {confirming && <RemoveProjectDialog project={confirming} ready={ready} remove={service.remove}
      onCancel={() => setConfirming(null)} onRemoved={() => finishRemoval(confirming)} />}
    {(!showing || opening) && <section className="surface project-opening"><h1>{opening || !projects.length ? 'Добавить проект' : 'Выберите проект'}</h1>
      {!ready && <p className="notice" role="status">Проверяем связь со службой. Доступность указана в боковой панели.</p>}
      {ready && !loaded && !error && <p role="status">Загрузка проектов…</p>}
      {loaded && !opening && projects.length>1 && <p>Выберите рабочий проект в боковой панели.</p>}
      {(opening || loaded && !projects.length) && <div className="graph-form">
        <form className="graph-form" onSubmit={event => {
          event.preventDefault();
          const name = newName.trim();
          if (!name) return;
          if (createRequest.current?.name !== name) createRequest.current = { name, id: crypto.randomUUID() };
          const id = createRequest.current.id;
          void open(() => service.create(name, id));
        }}>
          <label>Название нового проекта<input required maxLength={80} value={newName} onChange={event => setNewName(event.target.value)} /></label>
          <div><button className="primary" disabled={!ready || pending || !newName.trim()}>Создать проект</button></div>
          <small>Папка и Git-репозиторий будут созданы на хосте «{target.label}».</small>
        </form>
        {target.mode === 'local'
          ? <div><button disabled={!ready || pending} onClick={() => void open(service.chooseFolder)}>Открыть папку проекта…</button></div>
          : <form className="graph-form" onSubmit={event => {event.preventDefault(); void open(() => service.open(directory.trim()));}}>
              <label>Путь к папке Git на сервере «{target.label}»<input value={directory} onChange={event => setDirectory(event.target.value)} required /></label>
              <div><button disabled={!ready || pending}>Открыть папку на сервере</button></div>
            </form>}
        <div className="actions"><button disabled={!ready || pending} onClick={() => void open(service.openPersonal)}>Личный разговор</button>
          {showing && <button disabled={pending} onClick={() => setOpening(false)}>Отмена</button>}</div>
      </div>}
    </section>}
    {error && <p className="notice error" role="alert">{error}</p>}
    {projects.filter(({ id }) => visited.includes(id)).map((item) => (
      <div key={item.id} hidden={opening || showing !== item.id}>
        <ProjectDetails service={service} project={item} ready={ready && showing === item.id}
          viewportKey={JSON.stringify([target.mode, target.label, target.address, item.id])} />
      </div>
    ))}
  </>;
}

type ProjectPage = 'overview' | 'new' | 'decision' | 'graph' | 'board' | 'history' | 'presets' | 'comparisons' | 'commands' | 'budgets' | 'documents' | 'mcp';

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
  const [deletingSession, setDeletingSession] = useState('');
  const [selectedRun, setSelectedRun] = useState('');
  const [comparisonGraphs, setComparisonGraphs] = useState<Record<string, KernelGraph>>({});
  const [drafts, setDrafts] = useState<Record<string, string>>({});
  const [chatTitles, setChatTitles] = useState<Record<string, string>>({});
  const [turnPending, setTurnPending] = useState(false);
  const [turnState, setTurnState] = useState('');
  const [turnRefresh, setTurnRefresh] = useState(0);
  const [history, setHistory] = useState<{ sessionId: string; messages: KernelMessage[]; error: string }>();
  const [readError, setReadError] = useState('');
  const [boardError, setBoardError] = useState('');
  const [runError, setRunError] = useState('');
  const [goal, setGoal] = useState('');
  const [pending, setPending] = useState(false);
  const [page, setPage] = useState<ProjectPage>(project.kind==='personal'?'history':'overview');
  const [overviewTask,setOverviewTask] = useState<KernelTask>();
  const [decision,setDecision] = useState<WorkDecision>();
  const [workOrigin,setWorkOrigin] = useState('');
  const [boardLoaded,setBoardLoaded] = useState(false);
  const overviewScroll=useRef(0);
  const cursor = useRef('');
  const turnCommands = useRef(new Map<string, { id: string; text: string }>());
  const visibleSession = useRef<string | undefined>(undefined);
  const createPersonalCommand = useRef<string | null>(null);
  const creatingPersonal = useRef(false);
  const pendingCommand = useRef<{ id: string; goal: string } | null>(null);
  const canonicalSession = snapshot?.project.personalSessionId ?? project.personalSessionId;
  const selectionExists = project.kind === 'repository' || snapshot?.sessions.some(item => item.id === selectedSession);
  const sessionId = (selectionExists && selectedSession) || canonicalSession || snapshot?.sessions[0]?.id;
  visibleSession.current = sessionId;
  const session = snapshot?.sessions.find((entry) => entry.id === sessionId);
  const personalChoices = project.kind === 'personal' && snapshot
    ? personalChatChoices(snapshot.sessions, canonicalSession, chatTitles) : [];
  const personalChoice = personalChoices.find(choice => choice.id === sessionId);
  const prompt = sessionId ? drafts[sessionId] ?? '' : '';
  const shownHistory = history?.sessionId === sessionId ? history : undefined;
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
      (messages) => {
        if (!active) return;
        setHistory({ sessionId, messages, error: '' });
        if (project.kind === 'personal') {
          const title = personalChatTitle(messages);
          if (title) setChatTitles(current => current[sessionId] === title ? current : { ...current, [sessionId]: title });
        }
      },
      (failure: unknown) => {
        if (!active) return;
        setHistory(current => ({
          sessionId, messages: current?.sessionId === sessionId ? current.messages : [],
          error: errorMessage(failure, 'Не удалось прочитать историю разговора.'),
        }));
      },
    );
    return () => { active = false; };
  }, [api, ready, sessionId, events, turnRefresh, project.kind]);

  useEffect(() => {
    if (!ready || project.kind === 'personal') return;
    let active = true;
    void api.board().then(
      ({ tasks: current }) => { if (active) { setTasks(current); setBoardLoaded(true); setBoardError(''); } },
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

  function backToOverview() {
    setPage('overview'); setOverviewTask(undefined); setDecision(undefined);
    requestAnimationFrame(()=>{
      const container=projectBody.current;
      const row=workOrigin && container?.querySelector<HTMLElement>(`[data-work-id="${CSS.escape(workOrigin)}"]`);
      (row || container?.querySelector<HTMLElement>('.work-row:not(:disabled), .overview-heading h2'))?.focus({preventScroll:true});
      window.scrollTo(0,overviewScroll.current); setWorkOrigin('');
    });
  }
  function leaveOverview(id:string) { setWorkOrigin(id); overviewScroll.current=window.scrollY; }
  function openSession(id: string, contextTask?: KernelTask) {
    setOverviewTask(contextTask);
    if (!contextTask) setWorkOrigin('');
    if (sessionId !== id) {
      setHistory(undefined);
      setTurnState('');
      visibleSession.current = id;
    }
    setSelectedSession(id);
    const runId = snapshot?.sessions.find(entry => entry.id === id)?.runId;
    if (runId !== undefined) setSelectedRun(runId ?? '');
    setPage('history'); requestAnimationFrame(()=>projectBody.current?.querySelector<HTMLElement>('.conversation-heading h2')?.focus());
  }

  function onConversationDeleted(deleted: string, canonical: string) {
    setDeletingSession('');
    turnCommands.current.delete(deleted);
    setDrafts(current => { const next = { ...current }; delete next[deleted]; return next; });
    setChatTitles(current => { const next = { ...current }; delete next[deleted]; return next; });
    setSnapshot(current => current && {
      ...current, project: { ...current.project, personalSessionId: canonical },
      sessions: current.sessions.filter(item => item.id !== deleted),
    });
    openSession(canonical);
  }

  async function createPersonalChat() {
    if (!ready || creatingPersonal.current) return;
    creatingPersonal.current = true;
    createPersonalCommand.current ??= crypto.randomUUID();
    setPending(true);
    setRunError('');
    try {
      const created = await api.createPersonalSession(createPersonalCommand.current);
      createPersonalCommand.current = null;
      setSnapshot(current => !current || current.sessions.some(item => item.id === created.id)
        ? current : { ...current, sessions: [...current.sessions, created] });
      setSelectedRun('');
      openSession(created.id);
    } catch (failure) {
      setRunError(errorMessage(failure, 'Не удалось открыть новый разговор. Попробуйте ещё раз.'));
    } finally {
      creatingPersonal.current = false;
      setPending(false);
    }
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
    if (!text || !sessionId || !ready || turnPending || creatingPersonal.current) return;
    let sending = turnCommands.current.get(sessionId);
    if (!sending || sending.text !== text) {
      sending = { id: crypto.randomUUID(), text };
      turnCommands.current.set(sessionId, sending);
    }
    setTurnPending(true);
    setTurnState('');
    try {
      const outcome = await api.executeTurn(sessionId, sending.id, text);
      if (outcome.state !== 'running') {
        setDrafts(current => current[sessionId]?.trim() === text ? { ...current, [sessionId]: '' } : current);
        turnCommands.current.delete(sessionId);
      }
      if (outcome.state !== 'completed' && visibleSession.current === sessionId) setTurnState(turnStatus(outcome.state, project.kind));
      setTurnRefresh((value) => value + 1);
    } catch (failure) {
      if (visibleSession.current === sessionId) {
        setTurnState(errorMessage(failure, 'Не удалось подтвердить отправку.'));
      }
    } finally {
      setTurnPending(false);
    }
  }

  useEffect(() => {
    if (!workOrigin || (page !== 'history' && page !== 'decision' && page !== 'new')) return;
    function onKey(event: KeyboardEvent) {
      if (event.key === 'Escape' && !event.defaultPrevented && projectBody.current?.checkVisibility()) {
        event.preventDefault();
        backToOverview();
      }
    }
    document.addEventListener('keydown', onKey);
    return () => document.removeEventListener('keydown', onKey);
  }, [page, workOrigin]);

  return <section ref={projectBody} className="surface project-details" aria-label="Состояние проекта">
    <details className="project-id"><summary><h2>{projectName(project)}</h2></summary>
      <p className="field-note">ID проекта {project.id}</p>
      {project.directory && <p className="field-note">{project.directory}</p>}
    </details>
    {snapshot && <>
      <nav className="project-toolbar overview-nav" aria-label="Раздел проекта">
        {project.kind === 'personal' && <button type="button" disabled={!ready || pending} onClick={() => void createPersonalChat()}>Новый разговор</button>}
        {project.kind === 'personal' && <button aria-pressed={page === 'history'} onClick={() => setPage('history')}>Разговоры</button>}
        {project.kind==='repository' && <button aria-pressed={page==='overview'} onClick={backToOverview}>Обзор</button>}
        <button aria-pressed={page==='graph'} onClick={()=>returnAgent?returnToGraph():setPage('graph')}>Граф</button>
        {project.kind==='repository' && <button aria-pressed={page==='board'} onClick={()=>{setReturnAgent('');setPage('board');}}>Доска</button>}
        <details className="workspace-tools"><summary>Инструменты</summary><div>{([
          ...(project.kind === 'repository' ? [['history','Разговоры и запуски']] : []),['budgets','Бюджет'],['mcp','Серверы MCP'],...(project.kind==='repository' ? [['documents','Навыки и инструкции'],['presets','Пресеты'],['comparisons','Сравнение'],['commands','Команды']] : []),
        ] as [ProjectPage,string][]).map(([id,label])=><button key={id} onClick={event=>{event.currentTarget.closest('details')!.open=false;setOverviewTask(undefined);setWorkOrigin('');setPage(id);}}>{label}</button>)}</div></details>
      </nav>
      {project.kind==='repository' && <div hidden={page!=='overview'}><WorkOverview activePage={page==='overview'} project={api} snapshot={snapshot} tasks={tasks} boardLoaded={boardLoaded} boardError={boardError} activity={activity} syncError={readError} ready={ready}
        onRun={run=>{openSession(run.entrySessionId); setSelectedRun(run.id); leaveOverview(run.id);}}
        onRetryBoard={()=>refreshBoard(value=>value+1)} onNew={()=>{leaveOverview('new');setPage('new');}}
        onConversation={(id,task)=>{leaveOverview(task.id);openSession(id,task);}}
        onDecision={value=>{leaveOverview(value.type==='command'?value.ticket.id:value.patch.roundId);setDecision(value);setPage('decision');}} /></div>}
      {page==='new' && <NewWork api={api} snapshot={snapshot} ready={ready} onCancel={backToOverview} onGraph={()=>setPage('graph')} onPresets={()=>setPage('presets')}
        onStarted={(run, developerSession)=>{
          setSnapshot(current => current && !current.runs.some(item => item.id === run.id)
            ? { ...current, runs: [...current.runs, run] } : current);
          openSession(developerSession ?? run.entrySessionId);
          setSelectedRun(run.id);
          leaveOverview(run.id);
          refreshBoard(value => value + 1);
        }}
        onPublished={task=>{
          setTasks(current => [...current.filter(item => item.id !== task.id), task]);
          refreshBoard(value => value + 1);
          setPage('overview');
          requestAnimationFrame(() => projectBody.current?.querySelector<HTMLElement>(`[data-work-id="${CSS.escape(task.id)}"]`)?.focus());
        }} />}
      {page==='decision' && decision && <section className="work-section"><button className="link-button" onClick={backToOverview}>← К обзору</button>
        {decision.type==='command' ? <ProjectCommandReview key={decision.ticket.id} ticketId={decision.ticket.id} project={api} ready={ready} active agentName={agentName} /> :
          <ProjectAcceptance key={decision.patch.roundId} requestedRoundId={decision.patch.roundId} project={api} runId={decision.patch.runId} ready={ready} eventCursor={events.at(-1)?.cursor ?? ''} agentName={agentName} />}
      </section>}
      <div className="project-options" hidden={page!=='graph' && page!=='history' && page!=='overview'}>
        {project.kind === 'repository' && snapshot.graph.entryAgentId && <details className="run-entry"><summary>Начать разговор · {snapshot.graph.agents.find(agent => agent.id === snapshot.graph.entryAgentId)?.name}</summary>
          <form className="run-form" onSubmit={(event) => void startRun(event)}>
            <label htmlFor={`run-goal-${project.id}`}>Над чем будет работать команда?</label>
            <input id={`run-goal-${project.id}`} value={goal} onChange={(event) => setGoal(event.target.value)} required maxLength={1000} />
            <button type="submit" disabled={!ready || pending || !snapshot.graph.entryAgentId}>Открыть разговор</button>
          </form>
        </details>}
        {project.kind === 'repository' && page === 'graph' && <details className="project-presets">
          <summary>Пресет проекта</summary>
          <ProjectPresets compact service={service} projectId={project.id} project={api} ready={ready}
            onApplied={(graph) => setSnapshot((current) => current && { ...current, graph })} />
        </details>}
      </div>
      {runError && <p className="notice error" role="alert">{runError}</p>}
      <div hidden={page !== 'graph'}>
        {snapshot.graph.agents.length > 0 && <p className="field-note">
          Выберите агента, чтобы открыть его разговор.
        </p>}
        <ProjectGraph snapshot={snapshot} project={api} llm={service.llm} tasks={tasks} viewportKey={viewportKey} ready={ready}
          visible={page === 'graph'} activity={activity} boardError={boardError} onTask={showTask}
          onGraph={(graph) => setSnapshot((current) => current && { ...current, graph })} onSession={openSession} />
      </div>
      {project.kind === 'repository' && <div hidden={page !== 'board'}>
        {boardError
          ? <p className="notice error" role="alert">{boardError}</p>
          : <ProjectBoard snapshot={snapshot} tasks={tasks} project={api} ready={ready && page === 'board'}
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
      {page === 'documents' && project.kind === 'repository' && <ProjectDocuments key={project.id} project={api} ready={ready} />}
      {page === 'mcp' && <ProjectMcp key={project.id} project={api} ready={ready} />}
      <div hidden={page !== 'history'} className="project-history">
        {workOrigin && <button className="link-button" onClick={backToOverview}>← К обзору</button>}
        {project.kind === 'personal' && <label className="session-select">Личные разговоры
          <select value={personalChoice?.id ?? ''} disabled={!ready || pending} onChange={event => openSession(event.target.value)}>
            {!personalChoice && <option value="" disabled>Выберите личный разговор</option>}
            {personalChoices.map(choice => <option key={choice.id} value={choice.id}>{choice.label}</option>)}
          </select>
        </label>}
        <div className="conversation-heading"><div className="conversation-title"><h2 tabIndex={-1}>{overviewTask?.title ?? personalChoice?.label ?? snapshot.runs.find(run => run.id === (session?.runId ?? selectedRun))?.goal ?? 'Разговор'}</h2>
          {personalChoice && <details className="workspace-tools chat-menu" key={personalChoice.id}>
            <summary aria-label="Действия с разговором" title="Действия с разговором">⋯</summary>
            <div><button type="button" disabled={!ready || pending || turnPending} onClick={event => {
              event.currentTarget.closest('details')!.open = false;
              setDeletingSession(personalChoice.id);
            }}>Удалить разговор…</button></div>
          </details>}</div>
          {personalChoice && deletingSession === personalChoice.id && page === 'history' && ready &&
            <DeleteConversation key={personalChoice.id} project={api} sessionId={personalChoice.id} ready={ready}
              title={personalChoice.label} onCancel={() => {
                setDeletingSession('');
                projectBody.current?.querySelector<HTMLElement>('.chat-menu summary')?.focus();
              }} onDeleted={onConversationDeleted} />}
          {selectedAgent && <p>{selectedAgent.name}{overviewTask && !overviewTask.sessionId && ' · Автор поручения'}</p>}</div>
        {(project.kind === 'repository' || snapshot.runs.length > 0) && <details className="session-runs"><summary>Разговоры по целям проекта</summary>
        <ul>{snapshot.runs.map((run) => <li key={run.id}>
          <button type="button" aria-pressed={selectedRun === run.id} onClick={() => {
            setSelectedRun(run.id);
            openSession(run.entrySessionId);
          }}>{run.goal}</button>
          <p className="field-note">Ответственный {agentName(run.responsibleAgentId)}</p>
        </li>)}</ul>
        </details>}
        {project.kind === 'repository' && page === 'history' && selectedRun &&
          <ProjectDelegation key={selectedRun} project={api} runId={selectedRun} ready={ready} agentName={agentName} onSession={openSession}
            expected={snapshot.runs.find(run => run.id === selectedRun)?.criteria?.[0]} />}
        <h3>Сообщения</h3>

        {shownHistory?.error && <p className="notice error" role="alert">{shownHistory.error}</p>}
        {sessionId && <ConversationMessages key={`messages:${sessionId}`} project={api} sessionId={sessionId} ready={ready && page === 'history'}
          reportRunId={selectedRun === session?.runId ? selectedRun : undefined}
          reportCursor={events.filter(e => e.type.startsWith('acceptance.') || e.type === 'graph.saved' || e.type === 'run.stopped').at(-1)?.cursor}
          cursor={snapshot.cursor} turnRefresh={turnRefresh} messages={shownHistory?.messages ?? []} agentName={selectedAgent?.name ?? 'Агент'} />}
        {sessionId && (!selectedAgent?.route?.connectionId || !selectedAgent.route.model) && <p className="notice">Выберите подключение и модель, чтобы написать этому агенту. <button onClick={()=>{
            setPage('graph');
            requestAnimationFrame(()=>{
              if (!selectedAgent) return;
              const node=projectBody.current?.querySelector<HTMLElement>(`.react-flow__node[data-id="${CSS.escape(selectedAgent.id)}"]`);
              node?.click(); node?.focus();
              const settings=projectBody.current?.querySelector<HTMLDetailsElement>('.node-settings');
              if(settings) settings.open=true;
            });
          }}>Настроить агента</button></p>}
        {sessionId && selectedAgent?.route?.connectionId && selectedAgent.route.model && <form className="graph-form" onSubmit={(event) => void sendPrompt(event)}>
          <label>Сообщение для {selectedAgent.name} <textarea name="prompt" value={prompt} onChange={(event) => {
            const text = event.target.value;
            setDrafts(current => ({ ...current, [sessionId]: text }));
          }}
            required maxLength={32000} /></label>
          <button type="submit" disabled={!ready || turnPending || pending}>Отправить</button>
        </form>}
        {personalChoice && ready && page === 'history' &&
          <PersonalCalendarProposals key={personalChoice.id} sessionId={personalChoice.id} service={service} cursor={snapshot.cursor} turnRefresh={turnRefresh} />}
        {turnState && <p className="notice" role="status">{turnState}</p>}
        <details className="session-runs"><summary>Результат, расходы и события</summary>
        {selectedRun && <RunObservability key={`observability:${selectedRun}`} project={api} runId={selectedRun}
          ready={ready && page === 'history'} cursor={events.at(-1)?.cursor ?? ''} />}
        {project.kind==='repository' && selectedRun && <ProjectAcceptance key={`acceptance:${selectedRun}`} project={api} runId={selectedRun}
          ready={ready && page === 'history'} eventCursor={events.at(-1)?.cursor ?? ''} agentName={agentName} />}
        <h3>События с момента подключения</h3>
        <ul>{events.map((event) => <li key={event.cursor}>{event.type} · {event.cursor}</li>)}</ul></details>
      </div>
    </>}
    {readError && <p className="notice error" role="alert">{readError}</p>}
  </section>;
}
