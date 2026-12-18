import { BookOpen, Brain, SquarePen, ChevronRight, Ellipsis, Folder, MessagesSquare, Plus, FolderOpen, Network, LayoutDashboard, Search, MessageSquare, FolderGit2 } from 'lucide-react';
import { Composer } from './composer';
import { useLayoutEffect, useEffect, useId, useMemo, useRef, useState } from 'react';
import { createPortal } from 'react-dom';
import { NewWork } from './new-work';
import { MemoryBrowser } from './memory-browser';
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
    case 'outcome_unknown': return 'Результат неизвестен. Сверьте историю беседы перед повтором.';
    case 'running': return 'Агент выполняет запрос.';
    case 'waiting': return 'Агент ожидает ответа.';
    case 'failed': return 'Ход завершился с ошибкой.';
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

type ModeChange = (mode: 'graph' | 'resource' | 'default') => void;
interface ProjectsProps { onMode?: ModeChange; resources?: HTMLDivElement | null; api: Harness; target: ServiceTarget; ready: boolean; navigation:HTMLElement | null; onShow:()=>void; }

export function Projects({ api, target, ready, navigation, resources, onMode, onShow }: ProjectsProps) {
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

  const [chats, setChats] = useState<HTMLDivElement | null>(null);

  const [query, setQuery] = useState('');
  const matching = projects.filter(item => projectName(item).toLocaleLowerCase().includes(query.trim().toLocaleLowerCase()));
  const [quickAction, setQuickAction] = useState<HTMLDivElement | null>(null);
  const projectList = <>
    <div ref={setQuickAction} />
    <label className="nav-search"><Search/><input type="search" aria-label="Поиск проектов"
      placeholder="Поиск" value={query} onChange={event => setQuery(event.target.value)} />{!query && <kbd>Ctrl K</kbd>}</label>
    <h3 className="projects-caption">Проекты<button ref={addButton} aria-label="Добавить проект" title="Добавить проект" onClick={() => { onShow(); setOpening(true); }}><Plus/><span className="sr-only">Добавить проект</span></button></h3>
    {loaded && !matching.length && query && <p role="status">Проекты не найдены</p>}
    <ul className="project-list" ref={list}>{matching.map(item =>
    <li key={item.id} className="project-list-row"
      onBlur={event => { if (!event.currentTarget.contains(event.relatedTarget)) setMenu(current => current === item.id ? '' : current); }}
      onKeyDown={event => {
        if (menu === item.id && event.key === 'Escape') {
          event.preventDefault();
          setMenu('');
          menuTrigger.current?.focus();
        }
      }}>
      <button type="button" aria-current={showing === item.id ? 'page' : undefined} aria-pressed={showing === item.id} title={item.directory ?? ''} onClick={() => select(item)}>{item.kind === 'personal' ? <MessagesSquare/> : <Folder/>}<span>{projectName(item)}</span></button>
      {item.kind === 'repository' && <button type="button" className="project-actions-toggle"
        aria-label={`Действия с проектом «${projectName(item)}»`} aria-expanded={menu === item.id}
        onClick={event => {
          menuTrigger.current = event.currentTarget;
          setMenu(menu === item.id ? '' : item.id);
        }}>⋯</button>}
      {menu === item.id && <button type="button" className="project-remove-action" disabled={pending}
        onClick={() => { setMenu(''); setConfirming(item); restoreFocus.current = true; onShow(); }}>Убрать из Graph Harness…</button>}
      {showing === item.id && <div className="project-children" ref={setChats}/>}
    </li>)}</ul>
    </>;
  return <>
    {navigation ? createPortal(projectList, navigation) : projectList}
    {confirming && <RemoveProjectDialog project={confirming} ready={ready} remove={service.remove}
      onCancel={() => setConfirming(null)} onRemoved={() => finishRemoval(confirming)} />}
    {(!showing || opening) && <section className="surface project-opening"><div className="opening-symbol"><FolderGit2 size={36}/></div><h1>{opening || !projects.length ? 'Добавить проект' : 'Выберите проект'}</h1>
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
          <label>Название нового проекта<input placeholder="Например, atlas-web" required maxLength={80} value={newName} onChange={event => setNewName(event.target.value)} /></label>
          <div><button className="primary" disabled={!ready || pending || !newName.trim()}><Plus />Создать проект</button></div>
          <small>Папка и Git-репозиторий будут созданы на хосте «{target.label}».</small>
        </form>
        {target.mode === 'local'
          ? <div><button disabled={!ready || pending} onClick={() => void open(service.chooseFolder)}><FolderOpen />Открыть папку проекта…</button></div>
          : <form className="graph-form" onSubmit={event => {event.preventDefault(); void open(() => service.open(directory.trim()));}}>
              <label>Путь к папке Git на сервере «{target.label}»<input value={directory} onChange={event => setDirectory(event.target.value)} required /></label>
              <div><button disabled={!ready || pending}>Открыть папку на сервере</button></div>
            </form>}
        <div className="actions"><button disabled={!ready || pending} onClick={() => void open(service.openPersonal)}><MessagesSquare />Личный разговор</button>
          {showing && <button disabled={pending} onClick={() => setOpening(false)}>Отмена</button>}</div>
      </div>}
    </section>}
    {error && <p className="notice error" role="alert">{error}</p>}
    {projects.filter(({ id }) => visited.includes(id)).map((item) => (
      <div key={item.id} hidden={opening || showing !== item.id}>
        <ProjectDetails quickAction={!opening && showing === item.id ? quickAction : null} onMode={showing === item.id && !opening ? onMode : undefined} resources={showing === item.id && !opening ? resources : null} showProjects={onShow} chats={!opening && showing === item.id ? chats : null} service={service} project={item} ready={ready && showing === item.id}
          viewportKey={JSON.stringify([target.mode, target.label, target.address, item.id])} />
      </div>
    ))}
  </>;
}

type ProjectPage = 'memory' | 'runs' | 'overview' | 'new' | 'decision' | 'graph' | 'board' | 'history' | 'presets' | 'comparisons' | 'commands' | 'budgets' | 'documents' | 'mcp';

function ProjectDetails({ quickAction, onMode, resources, showProjects, chats, service, project, ready, viewportKey }: {
  quickAction: HTMLDivElement | null; onMode?: ModeChange; resources?: HTMLDivElement | null; showProjects: () => void; chats: HTMLDivElement | null; service: ProjectApi; project: KernelProject; ready: boolean; viewportKey: string;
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
  const [modelTarget, setModelTarget] = useState('');
  function configureModel(id: string) {
    setModelTarget(id);
    setPage('graph');
  }
  const [returnAgent, setReturnAgent] = useState('');
  const projectBody = useRef<HTMLElement>(null);
  const [events, setEvents] = useState<KernelEvent[]>([]);
  const [selectedSession, setSelectedSession] = useState('');
  const [deletingSession, setDeletingSession] = useState('');
  const [selectedRun, setSelectedRun] = useState('');
  const [comparisonGraphs, setComparisonGraphs] = useState<Record<string, KernelGraph>>({});
  const [drafts, setDrafts] = useState<Record<string, string>>({});
  const [chatTitles, setChatTitles] = useState<Record<string, string>>({});
  const sendingIds = useRef(new Set<string>());
  const [turns, setTurns] = useState<Record<string, { pending: boolean; notice: string; needsReview?: boolean }>>({});
  const [checkingHistory, setCheckingHistory] = useState('');
  const [turnRefresh, setTurnRefresh] = useState(0);
  const [history, setHistory] = useState<{ sessionId: string; messages: KernelMessage[]; error: string }>();
  const [readError, setReadError] = useState('');
  const [boardError, setBoardError] = useState('');
  const [runError, setRunError] = useState('');
  const runDialog = useRef<HTMLDialogElement>(null);
  const [goal, setGoal] = useState('');
  const [pending, setPending] = useState(false);
  const [page, setPage] = useState<ProjectPage>(project.kind==='personal'?'history':'overview');
  useLayoutEffect(() => {
    onMode?.(page === 'graph' ? 'graph' : ['mcp','documents','memory'].includes(page) ? 'resource' : 'default');
    return () => onMode?.('default');
  }, [page, onMode]);
  const [overviewTask,setOverviewTask] = useState<KernelTask>();
  const [decision,setDecision] = useState<WorkDecision>();
  const [assignee, setAssignee] = useState('');
  const [workQuery,setWorkQuery] = useState('');
  const [workOrigin,setWorkOrigin] = useState('');
  const [boardLoaded,setBoardLoaded] = useState(false);
  const overviewScroll=useRef(0);
  const cursor = useRef('');
  const turnCommands = useRef(new Map<string, { id: string; text: string }>());

  const createPersonalCommand = useRef<string | null>(null);
  const creatingPersonal = useRef(false);
  const pendingCommand = useRef<{ id: string; goal: string } | null>(null);
  const canonicalSession = snapshot?.project.personalSessionId ?? project.personalSessionId;
  const selectionExists = project.kind === 'repository' || snapshot?.sessions.some(item => item.id === selectedSession);
  // A just-created run can arrive before its session in the event stream.
  const sessionId = selectedSession && selectionExists
    ? selectedSession : canonicalSession || snapshot?.sessions[0]?.id;
  const turnPending = Boolean(sessionId && turns[sessionId]?.pending);
  const turnState = sessionId && turns[sessionId]?.notice;
  const session = snapshot?.sessions.find((entry) => entry.id === sessionId);
  const personalChoices = project.kind === 'personal' && snapshot
    ? personalChatChoices(snapshot.sessions, canonicalSession, chatTitles) : [];
  const personalChoice = personalChoices.find(choice => choice.id === sessionId);

  const shownHistory = history?.sessionId === sessionId ? history : undefined;
  const reading = useRef(new Map<string, { message: string; offset: number }>());
  const timeline = useRef<HTMLDivElement>(null);
  const pinnedTop = useRef<number | null>(null);
  const [aboveEnd, setAboveEnd] = useState(false);
  function rememberReading() {
    const area = timeline.current;
    if (!area || !area.clientHeight || !sessionId || !shownHistory) return;
    // A report may expand between a programmatic scroll and its scroll event.
    if (pinnedTop.current === area.scrollTop) return;
    pinnedTop.current = null;
    const top = area.getBoundingClientRect().top;
    const away = area.scrollHeight - area.clientHeight - area.scrollTop > 38;
    setAboveEnd(away);
    const anchor = away && Array.from(area.querySelectorAll<HTMLElement>('[data-message]'))
      .find(row => row.getBoundingClientRect().bottom > top);
    if (anchor) reading.current.set(sessionId, {
      message: anchor.dataset.message!, offset: anchor.getBoundingClientRect().top - top,
    });
    else reading.current.delete(sessionId);
  }
  useLayoutEffect(() => {
    const area = timeline.current;
    if (!area || !ready || page !== 'history' || !shownHistory || !sessionId) return;
    const saved = reading.current.get(sessionId);
    const anchor = saved && area.querySelector<HTMLElement>('[data-message="' + CSS.escape(saved.message) + '"]');
    function pinToEnd() {
      if (!area || !area.clientHeight) return;
      area.scrollTop = area.scrollHeight;
      pinnedTop.current = area.scrollTop;
    }
    pinnedTop.current = null;
    if (anchor && saved) area.scrollTop += anchor.getBoundingClientRect().top - area.getBoundingClientRect().top - saved.offset;
    else {
      reading.current.delete(sessionId);
      pinToEnd();
    }
    setAboveEnd(Boolean(anchor));
    const observer = new ResizeObserver(() => {
      if (!reading.current.has(sessionId)) pinToEnd();
    });
    observer.observe(area);
    const messages = area.querySelector('.conversation-messages');
    if (messages) observer.observe(messages);
    return () => observer.disconnect();
  }, [ready, page, shownHistory, sessionId]);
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
        setCheckingHistory('');
        setHistory({ sessionId, messages, error: '' });
        if (project.kind === 'personal') {
          const title = personalChatTitle(messages);
          if (title) setChatTitles(current => current[sessionId] === title ? current : { ...current, [sessionId]: title });
        }
      },
      (failure: unknown) => {
        if (!active) return;
        setCheckingHistory('');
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
    setAssignee('');
    setWorkQuery('');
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
    setCheckingHistory('');
    setOverviewTask(contextTask);
    if (!contextTask) setWorkOrigin('');
    if (sessionId !== id) {
      setHistory(undefined);

    }
    setSelectedSession(id);
    const runId = snapshot?.sessions.find(entry => entry.id === id)?.runId;
    if (runId !== undefined) setSelectedRun(runId ?? '');
    setPage('history'); requestAnimationFrame(()=>projectBody.current?.querySelector<HTMLElement>('.page-title')?.focus({ preventScroll: true }));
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
    if (!text || pending || !ready) return;
    if (pendingCommand.current?.goal !== text) pendingCommand.current = { id: crypto.randomUUID(), goal: text };
    setPending(true);
    try {
      const run = await api.startRun(pendingCommand.current.id, text);
      setSelectedRun(run.id);
      openSession(run.entrySessionId);
      runDialog.current?.close();
      setGoal('');
      pendingCommand.current = null;
      setRunError('');
    } catch (failure) {
      setRunError(errorMessage(failure, 'Не удалось запустить работу. Повторите после восстановления связи.'));
    } finally {
      setPending(false);
    }
  }

  function composer(id: string, compact = false) {
    const recipient = snapshot?.sessions.find(item => item.id === id);
    const graph = recipient?.runId && comparisonGraphs[recipient.runId] || snapshot?.graph;
    const agent = graph?.agents.find(item => item.id === recipient?.agentId);
    if (!agent?.route?.connectionId || !agent.route.model) return null;
    return <Composer key={`composer:${id}`} agent={agent.name} model={agent.route.model} compact={compact}
      onConfigure={graph === snapshot?.graph ? () => configureModel(agent.id) : undefined}
      participants={project.kind === 'repository' ? graph?.agents.map(a => a.name) : undefined}
      skills={agent.skillRefs} permissions={agent.permissions} effort={agent.route.effort}
      value={drafts[id] ?? ''} online={ready} pending={pending || Boolean(turns[id]?.pending)}
      onChange={text => setDrafts(current => ({ ...current, [id]: text }))}
      onSend={() => void sendPrompt(id)} />;
  }

  async function sendPrompt(sessionId: string) {
    const original = drafts[sessionId];
    const text = original?.trim();
    if (!text || !ready || pending || sendingIds.current.has(sessionId) || creatingPersonal.current) return;
    sendingIds.current.add(sessionId);
    setTurns(current => ({ ...current, [sessionId]: { pending: true, notice: 'Отправка…' } }));
    let notice = '';
    let needsReview = false;
    let sending = turnCommands.current.get(sessionId);
    if (!sending || sending.text !== text) {
      sending = { id: crypto.randomUUID(), text };
      turnCommands.current.set(sessionId, sending);
    }

    try {
      const outcome = await api.executeTurn(sessionId, sending.id, text);
      needsReview = outcome.state === 'outcome_unknown';
      if (outcome.state !== 'running' && outcome.state !== 'outcome_unknown') {
        setDrafts(current => current[sessionId] === original ? { ...current, [sessionId]: '' } : current);
        turnCommands.current.delete(sessionId);
      }
      if (outcome.state !== 'completed') notice = turnStatus(outcome.state, project.kind);
      setTurnRefresh(value => value + 1);
    } catch (failure) {
      needsReview = true;
      notice = errorMessage(failure, 'Не удалось подтвердить отправку. Проверьте историю беседы.');
      setTurnRefresh(value => value + 1);
    } finally {
      sendingIds.current.delete(sessionId);
      setTurns(current => ({ ...current, [sessionId]: { pending: false, notice, needsReview } }));
    }
  }

  useEffect(() => {
    if (!workOrigin || (page !== 'history' && page !== 'decision')) return;
    function onKey(event: KeyboardEvent) {
      if (event.key === 'Escape' && !event.defaultPrevented && projectBody.current?.checkVisibility()) {
        event.preventDefault();
        backToOverview();
      }
    }
    document.addEventListener('keydown', onKey);
    return () => document.removeEventListener('keydown', onKey);
  }, [page, workOrigin]);

  const title = page === 'history' ? overviewTask?.title ?? (personalChoice && (chatTitles[personalChoice.id] || personalChoice.label)) ?? snapshot?.runs.find(run => run.id === (session?.runId ?? selectedRun))?.goal ?? 'Разговор'
    : { graph:'Граф агентов', overview:'Поручения', board:'Поручения', runs:'Поручения', new:'Поручения', decision:'Требуют решения', memory:'Память', documents:'Навыки и инструкции', mcp:'Серверы MCP', commands:'Команды', comparisons:'Сравнение', budgets:'Бюджет', presets:'Пресеты' }[page];
  const personal = project.kind === 'personal';
  const start = personal || snapshot?.graph.entryAgentId ? <button className="start-chat" title="Новый разговор" disabled={!ready || pending}
    onClick={() => personal ? void createPersonalChat() : runDialog.current?.showModal()}><SquarePen/>Новый разговор</button> : null;
  const sections = personal ? <button aria-pressed={page === 'history'} onClick={() => setPage('history')}><MessagesSquare/>Разговоры</button> : <>
    <button className="open-map" title="Граф агентов" aria-pressed={page === 'graph'} onClick={() => returnAgent ? returnToGraph() : setPage('graph')}><Network/>Граф агентов</button>
    <button title="Поручения" aria-pressed={['overview','board','runs','new'].includes(page)} onClick={backToOverview}><LayoutDashboard/>Поручения</button>
  </>;
  return <section ref={projectBody} className="project-details" data-page={page} aria-label="Состояние проекта">
    {quickAction && snapshot && createPortal(start, quickAction)}
    {chats && snapshot && createPortal(<nav className="section-links" aria-label="Страницы проекта">{sections}</nav>, chats)}
    {resources && createPortal(<>
      <h3>{project.kind === 'personal' ? 'Личное пространство' : 'Проект · ' + projectName(project)}</h3>
      {(['mcp','documents','memory'] as const).map(key => (key === 'mcp' || project.kind === 'repository') &&
        <button key={key} type="button" onClick={() => {
            onMode?.('resource');
            showProjects();
            setPage(key);
          }} aria-current={page === key && ready ? 'page' : undefined}>
          {key === 'mcp' ? <Network/> : key === 'documents' ? <BookOpen/> : <Brain/>}{{mcp:'Серверы MCP',documents:'Навыки и инструкции',memory:'Память'}[key]}
        </button>)}
    </>,resources)}
    <header className="project-header" onKeyDown={event => {
      if (event.key !== 'Escape' || event.defaultPrevented) return;
      const menu = (event.target as HTMLElement).closest('details[open]');
      if (menu instanceof HTMLDetailsElement) {
        menu.open = false;
        menu.querySelector('summary')?.focus();
        event.preventDefault();
      }
    }}>{['mcp','documents','memory'].includes(page) ? <span className="resource-path">Настройки <ChevronRight/></span> : <details className="project-id"><summary title={projectName(project)}>{project.kind === 'personal' ? <MessagesSquare/> : <FolderGit2/>}<h2>{projectName(project)}</h2><ChevronRight/></summary>
      <p className="field-note">ID проекта {project.id}</p>
      {project.directory && <p className="field-note">{project.directory}</p>}
    </details>}
    <h2 className="page-title" tabIndex={-1} title={title}><span>{title}</span>{page === "graph" && <span className="profile-caption">Настройки агента</span>}</h2>
    {snapshot && <nav className="project-toolbar overview-nav" aria-label="Раздел проекта">
        {page === 'history' && returnAgent && <button className="back-to-map" title="К карте" onClick={returnToGraph}><Network/>Граф</button>}
        <div className="compact-sections">{sections}{start}</div>
        <details className="workspace-tools"><summary title="Инструменты" aria-label="Инструменты"><Ellipsis/></summary><div>{([
          ...(project.kind === 'repository' ? [['history','Разговоры и запуски']] : [['graph','Настройки помощника']]),['budgets','Бюджет'],['mcp','Серверы MCP'],...(project.kind==='repository' ? [['memory','Память'],['documents','Навыки и инструкции'],['presets','Пресеты'],['comparisons','Сравнение'],['commands','Команды']] : []),
        ] as [ProjectPage,string][]).map(([id,label])=><button key={id} onClick={event=>{event.currentTarget.closest('details')!.open=false;setOverviewTask(undefined);setWorkOrigin('');setPage(id);}}>{label}</button>)}</div></details>
      </nav>}
    </header>
    {!snapshot && !readError && <p className="notice" role="status">{ready ? 'Загрузка проекта…' : 'Нет связи со службой'}</p>}
    {snapshot && <>
      {project.kind==='repository' && <div hidden={page!=='overview' && page!=='board' && page!=='runs' && page!=='new'}><WorkOverview activePage={page==='overview'}
        view={page === 'board' || page === 'runs' ? page : 'overview'} query={workQuery} onQuery={setWorkQuery}
        assignee={assignee} onAssignee={value => { setAssignee(value); setSelectedTask(''); }}
        navigate={view => { setWorkQuery(''); setReturnAgent(''); setPage(view); }} project={api} snapshot={snapshot} tasks={tasks} boardLoaded={boardLoaded} boardError={boardError} activity={activity} syncError={readError} ready={ready}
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
          setAssignee('');
          setWorkQuery('');
          setPage('overview');
          requestAnimationFrame(() => projectBody.current?.querySelector<HTMLElement>(`[data-work-id="${CSS.escape(task.id)}"]`)?.focus());
        }} />}
      {page==='decision' && decision && <section className="work-section"><button className="link-button" onClick={backToOverview}>← К обзору</button>
        {!ready && <aside className="service-feedback" role="status">
          <div><strong>Нет связи со службой</strong><p>Проверяем подключение. После восстановления связи подтвердите решение заново.</p></div>
        </aside>}
        {decision.type==='command' ? <ProjectCommandReview key={decision.ticket.id} ticketId={decision.ticket.id} project={api} ready={ready} active agentName={agentName} /> :
          <ProjectAcceptance key={decision.patch.roundId} requestedRoundId={decision.patch.roundId} project={api} runId={decision.patch.runId} ready={ready} eventCursor={events.at(-1)?.cursor ?? ''} agentName={agentName} />}
      </section>}
      {project.kind === 'personal' && runError && <p className="notice error" role="alert">{runError}</p>}
      {project.kind === 'repository' && <dialog ref={runDialog} className="run-dialog" aria-label="Начать разговор"
        onCancel={event => { if (pending) event.preventDefault(); }}>
        <h2>Начать разговор</h2>
        <p>{projectName(project)} · {snapshot.graph.agents.find(a => a.id === snapshot.graph.entryAgentId)?.name}</p>
          <form className="run-form" onSubmit={(event) => void startRun(event)}>
            <label htmlFor={`run-goal-${project.id}`}>Над чем будет работать команда?</label>
            <input id={`run-goal-${project.id}`} value={goal} onChange={(event) => setGoal(event.target.value)} required maxLength={1000} />
            <button type="submit" disabled={!ready || pending || !snapshot.graph.entryAgentId}>Открыть разговор</button>
          </form>
        {runError && <p className="notice error" role="alert">{runError}</p>}
        <button disabled={pending} onClick={() => runDialog.current?.close()}>Отмена</button>
      </dialog>}
      <div hidden={page !== 'graph'}>
        <ProjectGraph snapshot={snapshot} project={api} llm={service.llm} tasks={tasks} viewportKey={viewportKey} ready={ready}
          modelTarget={modelTarget} onReturnToChat={() => {
            setModelTarget('');
            setPage('history');
            requestAnimationFrame(() => projectBody.current?.querySelector<HTMLElement>('textarea[name=prompt], .configure-agent')?.focus());
          }}
          visible={page === 'graph'} activity={activity} boardError={boardError} onTask={showTask}
          onLayout={layout => setSnapshot(current => current && { ...current, layout })}
          onGraph={(graph) => setSnapshot((current) => current && { ...current, graph })} onSession={id => {
            setReturnAgent(snapshot.sessions.find(s => s.id === id)?.agentId ?? '');
            openSession(id);
          }}
          reply={id => page === 'graph' && <>
            {composer(id, true)}
            {turns[id]?.notice && <p role="status">{turns[id].notice}</p>}
          </>} />
      </div>
      {project.kind === 'repository' && <div hidden={page !== 'board'}>
        {boardError
          ? <p className="notice error" role="alert">{boardError} <button disabled={!ready} onClick={() => refreshBoard(n => n + 1)}>Повторить</button></p>
          : <ProjectBoard assignee={assignee} query={workQuery} snapshot={snapshot} tasks={tasks} project={api} ready={ready && page === 'board'}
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
      {page === 'memory' && project.kind === 'repository' && <MemoryBrowser project={api} ready={ready} snapshot={snapshot} initial={sessionId} open={openSession}/>}
      {page === 'mcp' && <ProjectMcp key={project.id} project={api} ready={ready} />}
      <div hidden={page !== 'history'} className="project-history">
        {workOrigin && <button className="link-button" onClick={backToOverview}>← К обзору</button>}
        {chats && project.kind === 'repository' && snapshot.runs.length > 0 && createPortal(
          <nav className="chat-list" aria-label="Беседы проекта">
            {[...snapshot.runs].reverse().map(run => <button key={run.id} title={run.goal}
              aria-current={page === 'history' && session?.runId === run.id ? 'page' : undefined}
              onClick={() => { showProjects(); openSession(run.entrySessionId); }}>
              <MessageSquare/><span>{run.goal}</span>
              {snapshot.sessions.some(item => item.runId === run.id && activity.states.get(item.id) === 'waiting') && <small className="warning-text">Ждёт ответа</small>}
            </button>)}
          </nav>, chats)}
        {chats && page === 'history' && project.kind === 'personal' && createPortal(
          <nav className="chat-list" aria-label="Личные разговоры">
            <h3>Личные разговоры</h3>
            {personalChoices.map(choice => <button key={choice.id} disabled={!ready || pending}
              aria-pressed={choice.id === personalChoice?.id} title={choice.label} onClick={() => { showProjects(); openSession(choice.id); }}>
              <MessageSquare/><span>{choice.label}</span>
            </button>)}
          </nav>, chats)}
        {project.kind === 'personal' && <label className="session-select">Личные разговоры
          <select value={personalChoice?.id ?? ''} disabled={!ready || pending} onChange={event => openSession(event.target.value)}>
            {!personalChoice && <option value="" disabled>Выберите личный разговор</option>}
            {personalChoices.map(choice => <option key={choice.id} value={choice.id}>{choice.label}</option>)}
          </select>
        </label>}
        {(project.kind === 'repository' || snapshot.runs.length > 0) && <details className="session-runs run-selector"><summary>Разговоры по целям проекта</summary>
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
        <div className="timeline" ref={timeline} onScroll={rememberReading} tabIndex={0} role="region" aria-label="Сообщения">
        {sessionId && !shownHistory && <p role="status">Загрузка сообщений…</p>}
        {sessionId && shownHistory?.messages?.length === 0 && !shownHistory.error && <div className="chat-empty">
          <MessagesSquare size={34}/><h3>Начните разговор</h3><p>Ваш собеседник — {selectedAgent?.name ?? 'агент'}.</p>
        </div>}

        {shownHistory?.error && <p className="notice error" role="alert">{shownHistory.error} <button disabled={!ready} onClick={() => setTurnRefresh(n => n + 1)}>Повторить</button></p>}
        {sessionId && activity.questions.has(sessionId) && <aside className="notice warning">
          <strong>Вопрос агента</strong><p>{activity.questions.get(sessionId)?.text}</p>
        </aside>}
        {sessionId && <ConversationMessages key={`messages:${sessionId}`} project={api} sessionId={sessionId} ready={ready && page === 'history'}
          reportRunId={selectedRun === session?.runId ? selectedRun : undefined}
          reportCursor={events.filter(e => e.type.startsWith('acceptance.') || e.type === 'graph.saved' || e.type === 'run.stopped').at(-1)?.cursor}
          cursor={snapshot.cursor} turnRefresh={turnRefresh} messages={shownHistory?.messages ?? []} agentName={selectedAgent?.name ?? 'Агент'} />}
        {sessionId && (!selectedAgent?.route?.connectionId || !selectedAgent.route.model) && <p className="notice">Выберите подключение и модель, чтобы написать этому агенту. {selectedAgent && snapshot.graph.agents.some(a => a.id === selectedAgent.id) &&
          <button className="configure-agent" onClick={() => configureModel(selectedAgent.id)}>Настроить агента</button>}</p>}
        </div>
        {aboveEnd && <button className="latest" onClick={() => {
          const area = timeline.current;
          if (area) area.scrollTop = area.scrollHeight;
        }}>К последним сообщениям ↓</button>}
        {sessionId && composer(sessionId)}
        {personalChoice && ready && page === 'history' &&
          <PersonalCalendarProposals key={personalChoice.id} sessionId={personalChoice.id} service={service} cursor={snapshot.cursor} turnRefresh={turnRefresh} />}
        {turnState && sessionId && (!turns[sessionId]?.needsReview
          ? <p className="notice" role="status">{turnState}</p>
          : <aside className="service-feedback" role="status">
            <div><strong>Ответ службы не получен</strong><p>{turnState}</p></div>
            <button disabled={!ready || checkingHistory === sessionId} onClick={() => {
              setCheckingHistory(sessionId);
              setTurnRefresh(n => n + 1);
              const area = timeline.current;
              if (area) area.scrollTop = area.scrollHeight;
            }}>{checkingHistory === sessionId ? 'Обновляем…' : 'Проверить историю'}</button>
          </aside>)}
        <div className="chat-context">
        <div className="conversation-heading">
          {personalChoice && <details className="workspace-tools chat-menu" key={personalChoice.id}>
            <summary aria-label="Действия с разговором" title="Действия с разговором">⋯</summary>
            <div><button type="button" disabled={!ready || pending || turnPending} onClick={event => {
              event.currentTarget.closest('details')!.open = false;
              setDeletingSession(personalChoice.id);
            }}>Удалить разговор…</button></div>
          </details>}
          {personalChoice && deletingSession === personalChoice.id && page === 'history' && ready &&
            <DeleteConversation key={personalChoice.id} project={api} sessionId={personalChoice.id} ready={ready}
              title={personalChoice.label} onCancel={() => {
                setDeletingSession('');
                projectBody.current?.querySelector<HTMLElement>('.chat-menu summary')?.focus();
              }} onDeleted={onConversationDeleted} />}
          {session?.runId && snapshot.sessions.filter(item => item.runId === session.runId).length > 1 ?
            <select className="chat-recipient" aria-label="Собеседник в запуске" value={session.id}
              onChange={event => openSession(event.target.value)}>
              {snapshot.sessions.filter(item => item.runId === session.runId).map(item =>
                <option key={item.id} value={item.id}>{agentName(item.agentId)} · {item.id.slice(0,8)}</option>)}
            </select> : selectedAgent && <p>{selectedAgent.name}{personalChoice && personalChoice.id === canonicalSession && chatTitles[personalChoice.id] && ' · Telegram'}{overviewTask && !overviewTask.sessionId && ' · Автор поручения'}</p>}</div>
        <details className="session-runs"><summary>Результат, расходы и события</summary>
        {selectedRun && <RunObservability key={`observability:${selectedRun}`} project={api} runId={selectedRun}
          ready={ready && page === 'history'} cursor={events.at(-1)?.cursor ?? ''} />}
        {project.kind==='repository' && selectedRun && <ProjectAcceptance key={`acceptance:${selectedRun}`} project={api} runId={selectedRun}
          ready={ready && page === 'history'} eventCursor={events.at(-1)?.cursor ?? ''} agentName={agentName} />}
        <h3>События с момента подключения</h3>
        <ul>{events.map((event) => <li key={event.cursor}>{event.type} · {event.cursor}</li>)}</ul></details>
        </div>
      </div>
    </>}
    {readError && <p className="notice error" role="alert">{readError}</p>}
  </section>;
}
