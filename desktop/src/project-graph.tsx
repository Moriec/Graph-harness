import { useEffect, useMemo, useRef, useState } from 'react';
import type { FormEvent } from 'react';
import {
  Background, Controls, MarkerType, Position, ReactFlow,
} from '@xyflow/react';
import type { Edge, Node, NodeChangeset, Viewport, XYPosition } from '@xyflow/react';
import '@xyflow/react/dist/style.css';
import { errorMessage } from './llm';
import type { LlmOperations } from './llm';
import { useVertexRoute, VertexRouteFields } from './vertex-route';
import type { RouteSelection } from './route-selection';
import { AddAgentTemplate } from './agent-templates';
import { templateConfiguration } from './agent-template-api';
import { withoutVertex } from './remove-vertex';
import { ProjectSkillFields } from './project-documents';
import { VertexMcp } from './vertex-mcp';
import { SessionInspector } from './session-inspector';
import type { GraphActivity } from './graph-activity';
import type {
  GraphAgent, GraphLink, KernelGraph, KernelSnapshot, KernelTask, ProjectResource,
} from './project-api';

interface ProjectGraphProps {
  snapshot: KernelSnapshot;
  project: ProjectResource;
  llm: LlmOperations;
  tasks: KernelTask[];
  viewportKey: string;
  ready: boolean;
  onGraph: (graph: KernelGraph) => void;
  onSession: (id: string) => void;
  visible: boolean;
  activity: GraphActivity;
  boardError: string;
  onTask: (id: string, agentId: string) => void;
}

const positionFallback = (index: number) => ({ x: (index % 3) * 230, y: Math.floor(index / 3) * 125 });

function visibleAgents(graph: KernelGraph, center: string | null) {
  if (!center) return graph.agents;
  const ids = new Set([center]);
  for (const link of graph.links) {
    if (link.fromAgentId === center) ids.add(link.toAgentId);
    if (link.toAgentId === center) ids.add(link.fromAgentId);
  }
  return graph.agents.filter(({ id }) => ids.has(id));
}

function viewportFromStorage(projectId: string): Viewport | undefined {
  try {
    const source = localStorage.getItem(`graph-harness:viewport:${projectId}`);
    const value = source && JSON.parse(source);
    if (value && [value.x, value.y, value.zoom].every(Number.isFinite) && value.zoom > 0) return value;
  } catch {
    // A previous or missing client preference does not affect the service graph.
  }
}

function persistViewport(projectId: string, value: Viewport) {
  try {
    localStorage.setItem(`graph-harness:viewport:${projectId}`, JSON.stringify(value));
  } catch {
    // A read-only renderer profile can still use the graph.
  }
}

const memoryPermissions = [
  { id: 'memory_search', label: 'Искать записи в памяти' },
  { id: 'memory_propose', label: 'Предлагать сохранение и удаление записей памяти' },
] as const;

const personalPermissions = [
  { id: 'personal_schedule', label: 'Читать внешнее расписание' },
  { id: 'personal_calendar_read', label: 'Читать личный календарь и передавать сведения модели' },
  { id: 'personal_calendar_propose', label: 'Предлагать события для подтверждения' },
  { id: 'personal_reminders', label: 'Ставить и отменять напоминания в Telegram' },
] as const;

export function ProjectGraph({ snapshot, project, llm, tasks, viewportKey, ready, visible, activity, boardError, onGraph, onSession, onTask }: ProjectGraphProps) {
  const { graph, layout } = snapshot;
  const [selected, setSelected] = useState<string | null>(graph.entryAgentId);
  const [highlighted, setHighlighted] = useState<string | null>(null);
  const [neighbors, setNeighbors] = useState(false);
  const [nodes, setNodes] = useState<Node[]>([]);
  const [error, setError] = useState('');
  const [positionError, setPositionError] = useState('');
  const [busy, setBusy] = useState(false);
  const [settingsOpen, setSettingsOpen] = useState(false);
  const [adding, setAdding] = useState<'agent' | 'link' | 'template' | null>(null);
  const [templateSaved, setTemplateSaved] = useState<string | null>(null);
  const [removal, setRemoval] = useState<{ id: string; revision: number } | null>(null);
  const persistedViewport = useMemo(() => viewportFromStorage(viewportKey), [viewportKey]);
  const localPositions = useRef(new Map<string, XYPosition>());
  const pendingWrites = useRef(new Map<string, Promise<unknown>>());
  const movementTimers = useRef(new Map<string, number>());

  useEffect(() => {
    const timers = movementTimers.current;
    return () => { timers.forEach(window.clearTimeout); timers.clear(); };
  }, []);

  const agent = graph.agents.find((entry) => entry.id === selected);
  const center = neighbors ? agent?.id ?? null : null;
  const scopedAgents = useMemo(() => visibleAgents(graph, center), [center, graph]);
  const scopedIds = useMemo(() => new Set(scopedAgents.map(({ id }) => id)), [scopedAgents]);

  useEffect(() => {
    const positions = new Map(layout.map(({ agentId, x, y }) => [agentId, { x, y }]));
    setNodes((current) => {
      const currentNodes = new Map(current.map((node) => [node.id, node]));
      return graph.agents.filter(({ id }) => scopedIds.has(id)).map(({ id, name }) => {
        const sessions = snapshot.sessions.filter(session => session.agentId === id);
        const states = sessions.map(session => activity.states.get(session.id));
        const active = states.filter(state => state === 'running').length;
        const waiting = states.filter(state => state === 'waiting').length;
        return {
          ...currentNodes.get(id), id, sourcePosition: Position.Right, targetPosition: Position.Left,
          position: localPositions.current.get(id) ?? positions.get(id) ??
            positionFallback(graph.agents.findIndex((entry) => entry.id === id)),
          data: { label: <div className="node-body">
            <span className="node-name"><span className="node-glyph" aria-hidden="true">◇</span>{name}</span>
            <span className="node-meta">{graph.entryAgentId === id && <span>Вход · </span>}
              {waiting > 0 && <span className="node-wait">Ожидание · {waiting}</span>}
              {waiting > 0 && active > 0 && ' · '}
              {active > 0 && <span>В работе · {active}</span>}
              {!waiting && !active && (sessions.length ? 'Сессии · ' + sessions.length : 'Без сессий')}
            </span>
          </div> },
          className: id === highlighted ? 'graph-agent highlighted' : 'graph-agent',
          selected: id === selected, draggable: ready,
        };
      });
    });
  }, [graph, layout, selected, highlighted, ready, scopedIds, snapshot.sessions, activity.states]);

  const edges = graph.links.flatMap((link, index): Edge[] => {
    if (!scopedIds.has(link.fromAgentId) || !scopedIds.has(link.toAgentId)) return [];
    const lit = (highlighted ?? selected) === link.fromAgentId || (highlighted ?? selected) === link.toAgentId;
    const stroke = lit ? 'var(--accent)' : 'var(--edge)';
    return [{
      id: `${link.fromAgentId}:${link.toAgentId}:${index}`,
      source: link.fromAgentId,
      target: link.toAgentId,
      markerEnd: { type: MarkerType.ArrowClosed, color: stroke },
      style: { stroke, strokeWidth: lit ? 2 : 1 },
    }];
  });

  function queuePosition(id: string, position: XYPosition) {
    window.clearTimeout(movementTimers.current.get(id));
    const timer = window.setTimeout(() => {
      movementTimers.current.delete(id);
      const older = pendingWrites.current.get(id);
      const commandId = crypto.randomUUID();
      const write = Promise.resolve(older).catch(() => undefined)
        .then(() => project.savePosition(id, commandId, position))
        .then(() => { setPositionError(''); }, (failure: unknown) => {
          if (localPositions.current.get(id) === position) {
            localPositions.current.delete(id);
            const saved = layout.find((entry) => entry.agentId === id);
            const reverted = saved ?? positionFallback(graph.agents.findIndex((entry) => entry.id === id));
            setNodes((current) => current.map((entry) => entry.id === id ? { ...entry, position: reverted } : entry));
            setPositionError(errorMessage(failure, 'Не удалось сохранить координаты вершины.'));
          }
        })
        .finally(() => {
          if (pendingWrites.current.get(id) === write) pendingWrites.current.delete(id);
        });
      pendingWrites.current.set(id, write);
    }, 140);
    movementTimers.current.set(id, timer);
  }

  function changeNodes(changes: NodeChangeset<Node>) {
    setNodes((current) => changes.applyTo(current));
    for (const change of changes) {
      if (change.type === 'select' && change.selected) setSelected(change.id);
      if (change.type !== 'position' || !change.position || !ready) continue;
      localPositions.current.set(change.id, change.position);
      if (!change.dragging) queuePosition(change.id, change.position);
    }
  }

  useEffect(() => {
    for (const { agentId, x, y } of layout) {
      const optimistic = localPositions.current.get(agentId);
      if (optimistic?.x === x && optimistic.y === y) localPositions.current.delete(agentId);
    }
  }, [layout]);

  async function save(next: Omit<KernelGraph, 'revision'>) {
    if (!ready || busy) return;
    setBusy(true);
    try {
      const saved = await project.saveGraph({
        ...next, commandId: crypto.randomUUID(), expectedRevision: graph.revision,
      });
      onGraph(saved);
      setAdding(null);
      setError('');
      return saved;
    } catch (failure) {
      setError(errorMessage(failure, 'Не удалось сохранить граф.'));
    } finally {
      setBusy(false);
    }
  }

  function saveAgent(event: FormEvent<HTMLFormElement>, value: RouteSelection, effort?: string, existing?: GraphAgent) {
    event.preventDefault();
    const form = new FormData(event.currentTarget);
    const name = String(form.get('name') ?? '').trim();
    if (!name) return;
    const changedRoute = value.connectionId !== (existing?.route?.connectionId ?? '') ||
      value.model !== (existing?.route?.model ?? (existing?.route?.connectionId ? existing?.model : '') ?? '') ||
      effort !== existing?.route?.effort;
    const instructions = String(form.get('instructions') ?? '');
    const selectedTools = form.getAll('permissions').map(String);
    if (selectedTools.includes('file_edit') && !selectedTools.includes('file_read')) {
      setError('Чтобы изменять файлы рабочей копии, разрешите агенту читать файлы проекта.');
      return;
    }
    const skills = form.getAll('skillRefs').map(String);
    if (skills.length > 32) {
      setError('Выберите до 32 навыков для одного агента.');
      return;
    }
    if (skills.some(skill => !existing?.skillRefs?.includes(skill)) && !selectedTools.includes('file_read')) {
      setError('Чтобы агент мог использовать выбранный навык, разрешите ему читать файлы проекта.');
      return;
    }
    const shownTools = ['read_goal', 'list_peers', ...memoryPermissions.map(({ id }) => id), ...form.getAll('managedPermission').map(String)];
    if (snapshot.project.kind === 'repository') shownTools.push('file_read', 'file_edit', 'file_tree');
    if (snapshot.project.kind === 'personal') shownTools.push(...personalPermissions.map(({ id }) => id));
    const permissions = [...new Set([...(existing?.permissions ?? []).filter((id) =>
      !shownTools.includes(id)), ...selectedTools])];
    const updated = { ...existing, id: existing?.id ?? crypto.randomUUID(), name, instructions, permissions,
      mcpRefs: form.getAll('mcpRef').map(String),
      ...(form.has('skillRefsLoaded') ? { skillRefs: skills } : {}),
      ...(changedRoute ? { model: undefined, route: value.connectionId ? { ...existing?.route, ...value, effort } : undefined } : {}),
    };
    const agents = existing ? graph.agents.map((entry) => entry.id === updated.id ? updated : entry) : [...graph.agents, updated];
    const entryAgentId = form.get('entry') || !graph.entryAgentId ? updated.id : graph.entryAgentId;
    void save({ entryAgentId, agents, links: graph.links });
  }

  function addLink(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const form = new FormData(event.currentTarget);
    const fromAgentId = String(form.get('from') ?? '');
    const toAgentId = String(form.get('to') ?? '');
    if (fromAgentId === toAgentId) {
      setError('Выберите две разные вершины.');
      return;
    }
    const permission = String(form.get('permission') ?? '');
    const existing = graph.links.find((link) => link.fromAgentId === fromAgentId && link.toAgentId === toAgentId);
    if (existing?.permissions?.includes(permission)) {
      setError('Это взаимодействие уже разрешено.');
      return;
    }
    const link: GraphLink = { ...existing, fromAgentId, toAgentId, permissions: [...(existing?.permissions ?? []), permission] };
    const links = existing ? graph.links.map((item) => item === existing ? link : item) : [...graph.links, link];
    void save({ entryAgentId: graph.entryAgentId, agents: graph.agents, links });
  }

  async function saveTemplate(agent: GraphAgent) {
    if (!ready || busy) return;
    setBusy(true);
    setError('');
    setTemplateSaved(null);
    try {
      await project.templates.create(templateConfiguration(agent));
      setTemplateSaved(agent.id);
    } catch (failure) {
      setError(errorMessage(failure, 'Не удалось сохранить вершину как шаблон.'));
    } finally {
      setBusy(false);
    }
  }

  const editable = ready && !busy;
  const linkSource = agent?.id ?? graph.agents[0]?.id;
  return <section className="graph-workspace" aria-label="Граф проекта">
    <div className="project-toolbar">
      <button type="button" disabled={!editable || snapshot.project.kind === 'personal'} onClick={() => setAdding('agent')}>Создать вершину</button>
      {snapshot.project.kind === 'repository' && <button type="button" disabled={!editable}
        onClick={() => { setError(''); setAdding('template'); }}>Добавить из шаблона</button>}
      <button type="button" disabled={!editable || graph.agents.length < 2} onClick={() => setAdding('link')}>Добавить связь</button>
      <button type="button" disabled={!agent} aria-pressed={neighbors} onClick={() => setNeighbors(!neighbors)}>
        {neighbors ? 'Весь граф' : 'Соседи'}
      </button>
      <span className="field-note">Ревизия {graph.revision}</span>
    </div>
    {adding === 'agent' && <AgentForm project={project} llm={llm} active={ready && visible} editable={editable} onSave={saveAgent} onClose={() => setAdding(null)} />}
    {adding === 'template' && <AddAgentTemplate project={project} projectId={snapshot.project.id} llm={llm}
      revision={graph.revision} editable={editable}
      onAdd={(updated) => {
        setSelected(updated.agents.at(-1)?.id ?? null);
        setNeighbors(false);
        setAdding(null);
        onGraph(updated);
      }} onClose={() => setAdding(null)} />}
    {adding === 'link' && <form className="surface graph-form" onSubmit={addLink}>
      <label>Отправитель <select name="from" defaultValue={linkSource}>
        {graph.agents.map(({ id, name }) => <option key={id} value={id}>{name}</option>)}
      </select></label>
      <label>Адресат <select name="to" defaultValue={graph.agents.find(({ id }) => id !== linkSource)?.id}>
        {graph.agents.map(({ id, name }) => <option key={id} value={id}>{name}</option>)}
      </select></label>
      <label>Разрешённое взаимодействие <select name="permission">
        <option value="question">Вопрос</option>
        <option value="handoff">Передача поручения</option>
        <option value="task">Задача</option>
      </select></label>
      <div className="project-toolbar">
        <button type="submit" className="primary" disabled={!editable}>Сохранить связь</button>
        <button type="button" onClick={() => setAdding(null)}>Отмена</button>
      </div>
    </form>}
    {error && <p className="notice error" role="alert">{error}</p>}
    {positionError && <p className="notice error" role="alert">{positionError}</p>}
    <div className="graph-split">
      <div className="graph-canvas-panel">
        <div className="canvas-heading"><h3>Карта агентов</h3><span>Вершины {scopedAgents.length} · Связи {edges.length}</span></div>
        <div className="graph-canvas" onFocusCapture={(event) => {
          const target = event.target as HTMLElement;
          setHighlighted(target.closest<HTMLElement>('.react-flow__node')?.dataset.id ?? null);
        }} onBlurCapture={() => setHighlighted(null)}>
          <ReactFlow nodes={nodes} edges={edges}
            fitView={!persistedViewport}
            defaultViewport={persistedViewport}
            onMoveEnd={(_event, value) => persistViewport(viewportKey, value)}
            onNodesChange={changeNodes}
            onNodeClick={(_event, item) => setSelected(item.id)}
            onNodeMouseEnter={(_event, item) => setHighlighted(item.id)}
            onNodeMouseLeave={() => setHighlighted(null)}
            onPaneClick={() => { setSelected(null); setNeighbors(false); }}
            nodesConnectable={false}
            deleteKeyCode={null}
            maxZoom={2.5}
            minZoom={0.2}
            className="dark"
            ariaLabelConfig={{
              'node.a11yDescription.default': 'Выберите вершину клавишей Enter и перемещайте её стрелками.',
              'controls.zoomIn.ariaLabel': 'Приблизить',
              'controls.zoomOut.ariaLabel': 'Отдалить',
              'controls.fitView.ariaLabel': 'Вписать граф',
            }}>
            <Background gap={20} />
            <Controls showInteractive={false} />
          </ReactFlow>
        </div>
        <p className="graph-legend"><span aria-hidden="true">⟶</span> Разрешённое взаимодействие</p>
      </div>
      <aside className="graph-agent-card" aria-label="Инспектор вершины">
      {agent ? <>
        <SessionInspector key={agent.id} agent={agent} snapshot={snapshot} tasks={tasks} activity={activity} project={project}
          boardError={boardError} ready={ready && visible} onSession={onSession} onTask={onTask} />
        <details className="node-settings" onToggle={event => setSettingsOpen(event.currentTarget.open)}><summary>Настройки вершины</summary>
        <AgentForm key={JSON.stringify([agent, graph.entryAgentId])}
          project={project} llm={llm} active={ready && visible && settingsOpen} agent={agent} isEntry={graph.entryAgentId === agent.id}
          personal={snapshot.project.kind === 'personal'} editable={editable} onSave={saveAgent} />
        <button type="button" disabled={!editable} onClick={() => { void saveTemplate(agent); }}>Сохранить как шаблон</button>
        {templateSaved === agent.id && <p role="status">Шаблон сохранён в разделе «Агенты».</p>}
        {graph.links.some((link) => link.fromAgentId === agent.id || link.toAgentId === agent.id) && <h4>Связи</h4>}
        <ul>{graph.links.map((link, index) => {
          if (link.fromAgentId !== agent.id && link.toAgentId !== agent.id) return null;
          const name = (id: string) => graph.agents.find((item) => item.id === id)?.name ?? id;
          return <li key={index} className="project-toolbar">
            {name(link.fromAgentId)} → {name(link.toAgentId)}
            <button type="button" disabled={!editable} onClick={() => {
              void save({ entryAgentId: graph.entryAgentId, agents: graph.agents,
                links: graph.links.filter((_item, current) => current !== index) });
            }}>Удалить связь</button>
          </li>;
        })}</ul>
        </details>
        {snapshot.project.kind === 'repository' && (removal?.id === agent.id && removal.revision === graph.revision
          ? <form className="surface graph-form" aria-label="Подтверждение удаления агента" onSubmit={async event => {
            event.preventDefault();
            const replacement = new FormData(event.currentTarget).get('replacement');
            const next = withoutVertex(graph, agent.id, replacement ? String(replacement) : null);
            if (await save(next)) {
              setRemoval(null);
              setSelected(next.entryAgentId);
              setNeighbors(false);
            }
          }}>
            <h4>Удалить «{agent.name}» из графа?</h4>
            <p>Вместе с агентом будут удалены его связи ({graph.links.filter(link =>
              link.fromAgentId === agent.id || link.toAgentId === agent.id).length}).</p>
            {agent.id === graph.entryAgentId && (graph.agents.length > 1
              ? <label>Кто будет принимать новые поручения?
                <select required name="replacement" defaultValue="" disabled={busy}>
                  <option value="" disabled>Выберите входного агента</option>
                  {graph.agents.filter(item => item.id !== agent.id).map(item =>
                    <option key={item.id} value={item.id}>{item.name}</option>)}
                </select>
              </label>
              : <p>Граф станет пустым. Для нового поручения потребуется добавить агента.</p>)}
            <div className="project-toolbar">
              <button type="submit" disabled={!editable}>Подтвердить удаление</button>
              <button type="button" disabled={busy} onClick={() => setRemoval(null)}>Отмена</button>
            </div>
          </form>
          : <button type="button" disabled={!editable} onClick={() =>
            setRemoval({ id: agent.id, revision: graph.revision })}>Удалить агента из графа</button>)}
      </> : <div className="inspector-empty"><h3>Инспектор вершины</h3><p>Выберите вершину на графе, чтобы открыть её сессии и поручения.</p></div>}
      </aside>
    </div>
    {!graph.agents.length && <p className="field-note">Добавьте входную вершину, чтобы запустить работу в проекте.</p>}
  </section>;
}

function AgentForm({ project, llm, active, agent, isEntry, personal, editable, onSave, onClose }: {
  project: ProjectResource; llm: LlmOperations; active: boolean;
  agent?: GraphAgent; isEntry?: boolean; personal?: boolean; editable: boolean;
  onSave: (event: FormEvent<HTMLFormElement>, value: RouteSelection, effort?: string, agent?: GraphAgent) => void;
  onClose?: () => void;
}) {
  const [effort, setEffort] = useState(agent?.route?.effort);
  const picker = useVertexRoute(llm, active, {
    connectionId: agent?.route?.connectionId ?? '',
    model: agent?.route?.model ?? (agent?.route?.connectionId ? agent?.model : '') ?? '',
  });
  return <form className={agent ? 'graph-form' : 'surface graph-form'} onSubmit={event => {
    event.preventDefault();
    if (editable && picker.valid) onSave(event, picker.value, effort, agent);
  }}>
    <label>Имя вершины <input name="name" required maxLength={100} defaultValue={agent?.name} /></label>
    <VertexRouteFields picker={picker} effort={effort} onEffortChange={setEffort} />
    {!agent?.route?.connectionId && agent?.model && <p className="field-note">Прежняя модель без подключения: {agent.model}</p>}
    <label>Инструкции <textarea name="instructions" defaultValue={agent?.instructions} /></label>
    {!personal && <>
      <label className="checkbox"><input type="checkbox" name="permissions" value="file_tree"
        defaultChecked={agent?.permissions?.includes('file_tree')} /> Просматривать каталоги рабочей копии</label>
      <label className="checkbox"><input type="checkbox" name="permissions" value="file_read"
        defaultChecked={agent?.permissions?.includes('file_read')} /> Читать файлы проекта с правилами AGENTS.md и выбранными навыками</label>
      <label className="checkbox"><input type="checkbox" name="permissions" value="file_edit"
        defaultChecked={agent?.permissions?.includes('file_edit')} /> Изменять файлы рабочей копии запуска</label>
      {active && <ProjectSkillFields project={project} selected={agent?.skillRefs ?? []} disabled={!editable} />}
    </>}
    <VertexMcp project={project} agent={agent} active={active} />
    <label className="checkbox"><input type="checkbox" name="permissions" value="read_goal"
      defaultChecked={agent?.permissions?.includes('read_goal')} /> Читать цель</label>
    <label className="checkbox"><input type="checkbox" name="permissions" value="list_peers"
      defaultChecked={agent?.permissions?.includes('list_peers')} /> Читать соседей</label>
    {memoryPermissions.map(({ id, label }) => <label key={id} className="checkbox">
      <input type="checkbox" name="permissions" value={id} defaultChecked={agent?.permissions?.includes(id)} /> {label}
    </label>)}
    {personal && personalPermissions.map(({ id, label }) => <label key={id} className="checkbox">
      <input type="checkbox" name="permissions" value={id} defaultChecked={agent?.permissions?.includes(id)} /> {label}
    </label>)}
    <label className="checkbox"><input type="checkbox" name="entry" defaultChecked={isEntry} disabled={isEntry} /> Входная вершина</label>
    <div className="project-toolbar">
      <button className="primary" type="submit" disabled={!editable || !picker.valid}>{agent ? 'Сохранить' : 'Добавить вершину'}</button>
      {onClose && <button type="button" onClick={onClose}>Отмена</button>}
    </div>
  </form>;
}
