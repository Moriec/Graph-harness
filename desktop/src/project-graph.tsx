import {
  AgentForm,
  ExistingAgentForm,
  memoryPermissions,
  researchPermissions,
  personalPermissions,
} from './agent-profile';
import { initialPositions } from './graph-layout';
import { parseDirectories } from './file-roots';
import { AgentSearch } from './agent-search';
import { AgentIcon } from './agent-icon';
import { X, Check, PanelRight, Plus, Blocks, Link2, ListTree, MousePointer2, Network } from 'lucide-react';
import { useEffect, useMemo, useRef, useState } from 'react';
import type { FormEvent } from 'react';
import { Background, Controls, ReactFlow, useViewport } from '@xyflow/react';
import type { ReactFlowInstance, Node, NodeChangeset, Viewport, XYPosition } from '@xyflow/react';
import { errorMessage } from './llm';
import type { LlmOperations } from './llm';
import type { RouteSelection } from './route-selection';
import { AddAgentTemplate } from './agent-templates';
import { templateConfiguration } from './agent-template-api';
import { agentConnections, connectAgents } from './graph-connections';
import { connectionEdge, connectionEdgeTypes, initialCardGeometry } from './connection-edges';
import { withoutVertex } from './remove-vertex';
import { SessionInspector } from './session-inspector';
import type { GraphActivity } from './graph-activity';
import type { GraphAgent, KernelGraph, KernelSnapshot, KernelTask, ProjectResource } from './project-api';

interface ProjectGraphProps {
  modelTarget: string;
  onReturnToChat: () => void;
  snapshot: KernelSnapshot;
  project: ProjectResource;
  llm: LlmOperations;
  tasks: KernelTask[];
  viewportKey: string;
  ready: boolean;
  onLayout: (layout: KernelSnapshot['layout']) => void;
  onGraph: (graph: KernelGraph) => void;
  reply?: import('./composer').ReplyField;
  onSession: (id: string) => void;
  visible: boolean;
  activity: GraphActivity;
  boardError: string;
  onTask: (id: string, agentId: string) => void;
}

function ZoomLevel() {
  const { zoom } = useViewport();
  return <span className="zoom-level">{Math.round(zoom * 100)}%</span>;
}

const fitOptions = { maxZoom: 1.2, padding: {x:'3%', top:'5%', bottom:'72px'} } as const;
function gridColumns(count: number) {
  return Math.min(count >= 40 ? 7 : 5, Math.ceil(Math.sqrt(count * 1.6)));
}
function gridPosition(index: number, count: number) {
  const columns = gridColumns(count);
  return { x: (index % columns) * 288, y: Math.floor(index / columns) * (count <= 15 ? 186 : 137) };
}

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

export function ProjectGraph({
  snapshot,
  project,
  llm,
  tasks,
  viewportKey,
  ready,
  visible,
  activity,
  boardError,
  modelTarget,
  onReturnToChat,
  onLayout,
  onGraph,
  onSession,
  reply,
  onTask,
}: ProjectGraphProps) {
  const { graph, layout } = snapshot;
  const initial = useMemo(() => initialPositions(graph), [graph]);
  const flow = useRef<ReactFlowInstance<Node> | null>(null);
  const [inspector, setInspector] = useState(snapshot.project.kind === 'personal');
  const [filter, setFilter] = useState<'all' | 'running' | 'waiting'>('all');
  const [preview, setPreview] = useState<Map<string, XYPosition>>();
  const previewRevision = useRef(0);
  const baseline = useRef(new Map<string, XYPosition>());
  const previousCamera = useRef<Viewport | undefined>(undefined);
  const mapMenu = useRef<HTMLDialogElement>(null);
  const [context, setContext] = useState<{ point: XYPosition; node?: string }>();
  const [creation, setCreation] = useState<{ point: XYPosition; node?: string }>();
  const restoreDialog = useRef<HTMLDialogElement>(null);
  const [deleted, setDeleted] = useState<{ revision: number; before: KernelGraph; name: string }>();
  const dragOrigins = useRef(new Map<string, XYPosition>());
  const [undo, setUndo] = useState<{
    revision: number;
    positions: Map<string, XYPosition>;
    applied: Map<string, XYPosition>;
  }>();
  const [selected, setSelected] = useState<string | null>(graph.entryAgentId);
  const [highlighted, setHighlighted] = useState<string | null>(null);
  const [neighbors, setNeighbors] = useState(false);
  const [nodes, setNodes] = useState<Node[]>([]);
  const [error, setError] = useState('');
  const [positionError, setPositionError] = useState('');
  const [busy, setBusy] = useState(false);
  const [visitedProfiles, setVisitedProfiles] = useState<string[]>([]);
  const [profileSearch, setProfileSearch] = useState('');
  const settings = useRef<HTMLDetailsElement>(null);
  const [pairId, setPairId] = useState('');
  const [settingsOpen, setSettingsOpen] = useState(false);
  const [adding, setAdding] = useState<'agent' | 'link' | 'template' | null>(null);
  const [extraPermission, setExtraPermission] = useState<'task' | 'handoff'>();
  const [linkNotice, setLinkNotice] = useState('');
  const [templateSaved, setTemplateSaved] = useState<string | null>(null);
  const [removal, setRemoval] = useState<{ id: string; revision: number } | null>(null);
  // Measure the initial viewport only after the graph tab has a real size.
  const [hasOpened, setHasOpened] = useState(visible);
  useEffect(() => {
    if (visible) setHasOpened(true);
  }, [visible]);
  const persistedViewport = useMemo(() => viewportFromStorage(viewportKey), [viewportKey]);
  const canvas = useRef<HTMLDivElement>(null);
  const lastSize = useRef<{width:number; height:number} | undefined>(undefined);
  const autoFit = useRef(!persistedViewport);
  const fit = useRef<(() => void) | null>(null);
  useEffect(() => {
    if (!canvas.current || !visible) return;
    const observer = new ResizeObserver(([entry]) => {
      if (!entry.contentRect.width) return;
      const {width, height} = entry.contentRect;
      const previous = lastSize.current;
      lastSize.current = {width, height};
      if (autoFit.current) fit.current?.();
      else if (previous && flow.current && (previous.width !== width || previous.height !== height)) {
        const {x, y, zoom} = flow.current.getViewport();
        void flow.current.setViewport({x:x + (width - previous.width)/2, y:y + (height - previous.height)/2, zoom});
      }
    });
    observer.observe(canvas.current);
    return () => observer.disconnect();
  }, [visible]);
  function resetCamera() {
    autoFit.current = true;
    if (!preview) {
      try { localStorage.removeItem('graph-harness:viewport:' + viewportKey); }
      catch { /* The current view still fits in a read-only profile. */ }
    }
    fit.current?.();
  }
  const localPositions = useRef(new Map<string, XYPosition>());
  const pendingWrites = useRef(new Map<string, Promise<unknown>>());
  const mounted = useRef(true);
  const movementTimers = useRef(new Map<string, number>());

  useEffect(() => {
    mounted.current = true;
    const timers = movementTimers.current;
    return () => {
      mounted.current = false;
      timers.forEach(window.clearTimeout);
      timers.clear();
    };
  }, []);

  const agent = graph.agents.find((entry) => entry.id === selected);
  const connecting = adding === 'link' && Boolean(agent);
  const center = neighbors ? (agent?.id ?? null) : null;
  const scopedAgents = useMemo(() => {
    if (preview) return graph.agents;
    const visible = visibleAgents(graph, center);
    if (filter === 'all') return visible;
    const matches = new Set(
      snapshot.sessions.filter((s) => activity.states.get(s.id) === filter).map((s) => s.agentId),
    );
    return visible.filter((a) => matches.has(a.id));
  }, [graph, center, filter, activity.states, snapshot.sessions, preview]);

  useEffect(() => {
    if (!visible) return;
    function search(event: KeyboardEvent) {
      if (
        document.querySelector('dialog[open]') ||
        !(settingsOpen ? settings.current : canvas.current)?.checkVisibility() ||
        event.code !== 'KeyK' ||
        !(event.ctrlKey || event.metaKey)
      )
        return;
      event.preventDefault();
      if (settingsOpen) {
        const searchField = settings.current?.querySelector<HTMLInputElement>('.profile-list input');
        if (searchField?.checkVisibility()) searchField.focus();
        else settings.current?.querySelector<HTMLSelectElement>('.profile-picker')?.focus();
        return;
      }
      canvas.current?.closest('.graph-workspace')?.querySelector<HTMLButtonElement>('.find-agent')?.click();
    }
    document.addEventListener('keydown', search);
    return () => document.removeEventListener('keydown', search);
  }, [visible, settingsOpen]);

  function locate(id: string) {
    setFilter('all');
    setNeighbors(false);
    setPairId('');
    setSelected(id);
    setInspector(true);
    autoFit.current = false;
    requestAnimationFrame(() =>
      requestAnimationFrame(() => {
        const node = flow.current?.getNode(id);
        if (!node) return;
        void flow.current?.setCenter(node.position.x + 105, node.position.y + 40, { zoom: 1 });
        canvas.current
          ?.querySelector<HTMLElement>('[data-id="' + CSS.escape(id) + '"]')
          ?.focus({ preventScroll: true });
      }),
    );
  }
  const scopedIds = useMemo(() => new Set(scopedAgents.map(({ id }) => id)), [scopedAgents]);

  useEffect(() => {
    const positions = new Map(layout.map(({ agentId, x, y }) => [agentId, { x, y }]));
    setNodes((current) => {
      const currentNodes = new Map(current.map((node) => [node.id, node]));
      return graph.agents
        .filter(({ id }) => scopedIds.has(id))
        .map(({ id, name }) => {
          const sessions = snapshot.sessions.filter((session) => session.agentId === id);
          const states = sessions.map((session) => activity.states.get(session.id));
          const active = states.filter((state) => state === 'running').length;
          const waiting = states.filter((state) => state === 'waiting').length;
          return {
            ...initialCardGeometry,
            ...currentNodes.get(id),
            id,
            position: preview?.get(id) ?? localPositions.current.get(id) ?? positions.get(id) ?? initial.get(id)!,
            data: {
              label: (
                <div className="node-body">
                  <span className="node-name">
                    <span
                      className="node-glyph"
                      data-entry={id === graph.entryAgentId}
                      title={id === graph.entryAgentId ? 'Входная вершина' : undefined}
                    >
                      <AgentIcon name={name} entry={id === graph.entryAgentId} />
                    </span>
                    <span className="node-title" title={name}>{name}</span>
                  </span>
                  <span className="node-meta" data-state={waiting ? "waiting" : active ? "running" : states.at(-1)}>
                    {waiting > 0 && <span className="node-wait">Ждёт ответа{waiting > 1 && ' · ' + waiting}</span>}
                    {waiting > 0 && active > 0 && ' · '}
                    {active > 0 && <span>В работе{active > 1 && ' · ' + active}</span>}
                    {!waiting && !active && (states.at(-1) === 'ready' ? 'Готово' : states.at(-1) === 'completed' ? 'Завершено' : states.at(-1) === 'outcome_unknown' ? 'Исход неизвестен' : sessions.length ? 'Сессии · ' + sessions.length : 'Без сессий')}
                  </span>
                </div>
              ),
            },
            className: id === highlighted ? 'graph-agent highlighted' : 'graph-agent',
            selected: id === selected,
            draggable: ready && !connecting && !preview && !busy,
            selectable: !connecting && !preview,
          };
        });
    });
  }, [
    graph,
    layout,
    selected,
    highlighted,
    ready,
    scopedIds,
    snapshot.sessions,
    activity.states,
    connecting,
    preview,
    busy,
    initial,
  ]);

  const connections = useMemo(() => agentConnections(graph.links), [graph.links]);
  const focused = highlighted ?? selected;
  const edges = connections
    .filter((pair) => scopedIds.has(pair.source) && scopedIds.has(pair.target))
    .map((pair) => connectionEdge(pair, inspector && pairId ? pair.id === pairId : pair.source === focused || pair.target === focused));
  function switchProfile(id: string) {
    setPairId('');
    setVisitedProfiles(ids => ids.includes(id) ? ids : [...ids, id]);
    setSelected(id);
    setRemoval(null);
    setError('');
    setNeighbors(false);
    setFilter('all');
  }
  const openedModel = useRef('');
  useEffect(() => {
    if (!modelTarget) {
      openedModel.current = '';
      return;
    }
    if (!visible || preview || busy || openedModel.current === modelTarget) return;
    if (selected !== modelTarget) switchProfile(modelTarget);
    setPairId('');
    setInspector(true);
    setProfileSearch('');
    setVisitedProfiles(ids => ids.includes(modelTarget) ? ids : [...ids, modelTarget]);
    const frame = requestAnimationFrame(() => {
      if (!settings.current) return;
      openedModel.current = modelTarget;
      settings.current.open = true;
      settings.current.querySelector<HTMLElement>(':scope > div:not([hidden]) .profile-tabs button[aria-pressed=true]')?.focus();
    });
    return () => cancelAnimationFrame(frame);
  }, [modelTarget, visible, Boolean(preview), busy]);

  function inspectConnection(source: string, id: string) {
    if (busy || preview || connecting) return;
    setSelected(source);
    setPairId(id);
    setInspector(true);
    requestAnimationFrame(() => canvas.current?.closest('.graph-split')?.querySelector<HTMLElement>('.pair-inspector')?.focus());
  }
  function editConnection(source: string, id: string) {
    setPairId('');
    setInspector(true);
    setVisitedProfiles((ids) => (ids.includes(source) ? ids : [...ids, source]));
    requestAnimationFrame(() => {
      if (!settings.current) return;
      settings.current.open = true;
      requestAnimationFrame(() =>
        settings.current?.querySelector<HTMLElement>('[data-pair="' + CSS.escape(id) + '"]')?.focus(),
      );
    });
  }
  const selectedConnections = connections.filter((pair) => pair.source === selected || pair.target === selected);

  const inspected = selectedConnections.find(pair => pair.id === pairId);
  function closePair() {
    setPairId('');
    requestAnimationFrame(() => settings.current?.closest('aside')?.querySelector<HTMLElement>('.peer-list button[aria-expanded=true], .peer-list button')?.focus({preventScroll:true}));
  }

  function queuePosition(id: string, position: XYPosition) {
    window.clearTimeout(movementTimers.current.get(id));
    const timer = window.setTimeout(() => {
      movementTimers.current.delete(id);
      const older = pendingWrites.current.get(id);
      const commandId = crypto.randomUUID();
      const write = Promise.resolve(older)
        .catch(() => undefined)
        .then(() => project.savePosition(id, commandId, position))
        .then(
          () => {
            if (localPositions.current.get(id) !== position) return;
            const original = dragOrigins.current.get(id);
            dragOrigins.current.delete(id);
            if (original)
              setUndo({
                revision: graph.revision,
                positions: new Map([[id, original]]),
                applied: new Map([[id, position]]),
              });
            setPositionError('');
          },
          (failure: unknown) => {
            if (localPositions.current.get(id) === position) {
              dragOrigins.current.delete(id);
              localPositions.current.delete(id);
              const saved = layout.find((entry) => entry.agentId === id);
              const reverted = saved ?? initial.get(id) ?? position;
              setNodes((current) =>
                current.map((entry) => (entry.id === id ? { ...entry, position: reverted } : entry)),
              );
              setPositionError(errorMessage(failure, 'Не удалось сохранить координаты вершины.'));
            }
          },
        )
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
      if (!connecting && !preview && change.type === 'select' && change.selected) {
        setPairId('');
        setSelected(change.id);
        setInspector(true);
      }
      if (change.type !== 'position' || !change.position || !ready || preview || busy) continue;
      setUndo(undefined);
      if (!dragOrigins.current.has(change.id)) {
        const original = currentPositions().get(change.id);
        if (original) dragOrigins.current.set(change.id, original);
      }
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
    setLinkNotice('');
    try {
      const saved = await project.saveGraph({
        ...(graph.rules && { rules: graph.rules }),
        ...next,
        commandId: crypto.randomUUID(),
        expectedRevision: graph.revision,
      });
      setUndo(undefined);
      setDeleted(undefined);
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
    if (!name) {
      setError('Введите имя агента.');
      return;
    }
    const changedRoute =
      value.connectionId !== (existing?.route?.connectionId ?? '') ||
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
    if (skills.some((skill) => !existing?.skillRefs?.includes(skill)) && !selectedTools.includes('file_read')) {
      setError('Чтобы агент мог использовать выбранный навык, разрешите ему читать файлы проекта.');
      return;
    }
    const shownTools = [
      'read_goal',
      'list_peers',
      ...memoryPermissions.map(({ id }) => id),
      ...researchPermissions.map(({ id }) => id),
      ...form.getAll('managedPermission').map(String),
    ];
    if (snapshot.project.kind === 'repository') shownTools.push('file_read', 'file_edit', 'file_tree', 'review');
    if (snapshot.project.kind === 'personal') shownTools.push(...personalPermissions.map(({ id }) => id));
    const permissions = [
      ...new Set([...(existing?.permissions ?? []).filter((id) => !shownTools.includes(id)), ...selectedTools]),
    ];
    const description = String(form.get('description') ?? '');
    const taskLimit = Number(form.get('taskLimit'));
    const updated: GraphAgent = {
      ...existing,
      ...(description !== (existing?.description ?? '') ? { description } : {}),
      ...(form.has('taskLimit') && taskLimit !== (existing?.taskLimit ?? 1) ? { taskLimit } : {}),
      id: existing?.id ?? crypto.randomUUID(),
      name,
      instructions,
      permissions,
      mcpRefs: form.getAll('mcpRef').map(String),
      ...(form.has('skillRefsLoaded') ? { skillRefs: skills } : {}),
      ...(changedRoute
        ? { model: undefined, route: value.connectionId ? { ...existing?.route, ...value, effort } : undefined }
        : {}),
    };
    if (form.get('scope') === 'none') updated.fileRoots = [];
    if (form.get('scope') === 'all') updated.fileRoots = ['.'];
    if (form.get('scope') === 'folders') {
      const paths = parseDirectories(String(form.get('folders') ?? ''));
      if (!paths) {
        setError('Укажите относительные пути каталогов без ..');
        return;
      }
      updated.fileRoots = paths;
    }
    const agents = existing
      ? graph.agents.map((entry) => (entry.id === updated.id ? updated : entry))
      : [...graph.agents, updated];
    const entryAgentId = form.get('entry') || !graph.entryAgentId ? updated.id : graph.entryAgentId;
    if (!existing && creation?.node && !graph.agents.some((item) => item.id === creation.node)) {
      setError('Связанный агент удалён. Откройте создание заново.');
      return;
    }
    const links = !existing && creation?.node ? connectAgents(graph.links, creation.node, updated.id) : graph.links;
    return save({ entryAgentId, agents, links }).then((saved) => {
      if (saved && !existing) {
        setFilter('all');
        setNeighbors(false);
        if (creation) {
          localPositions.current.set(updated.id, creation.point);
          queuePosition(updated.id, creation.point);
          setCreation(undefined);
        }
        setSelected(updated.id);
        setInspector(true);
        requestAnimationFrame(() => fit.current?.());
      }
      return saved;
    });
  }

  async function linkTo(targetId: string) {
    if (!ready || busy || !agent || !graph.agents.some((item) => item.id === targetId)) return;
    if (agent.id === targetId) {
      setError('Выберите другую вершину.');
      return;
    }
    const links = connectAgents(graph.links, agent.id, targetId, extraPermission);
    if (links === graph.links) {
      setError('У этой пары уже есть выбранные разрешения.');
      return;
    }
    if (await save({ entryAgentId: graph.entryAgentId, agents: graph.agents, links })) {
      setLinkNotice('Связь сохранена. Оба агента могут писать друг другу.');
    }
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

  const editable = ready && !busy && !preview;

  function currentPositions() {
    return new Map(
      graph.agents.map(({ id }) => {
        const saved = layout.find((entry) => entry.agentId === id);
        return [id, localPositions.current.get(id) ?? (saved ? { x: saved.x, y: saved.y } : initial.get(id)!)];
      }),
    );
  }

  function arrange() {
    baseline.current = currentPositions();
    const ordered = [...baseline.current].sort(([, a], [, b]) => a.y - b.y || a.x - b.x);
    const width = gridColumns(ordered.length);
    for (let i = 0; i < ordered.length; i += width) {
      const row = ordered.slice(i, i + width).sort(([, a], [, b]) => a.x - b.x);
      ordered.splice(i, row.length, ...row);
    }
    previewRevision.current = graph.revision;
    previousCamera.current = flow.current?.getViewport();
    requestAnimationFrame(() =>
      canvas.current?.closest('.graph-workspace')?.querySelector<HTMLButtonElement>('.project-toolbar button')?.focus(),
    );
    setPreview(new Map(ordered.map(([id], index) => [id, gridPosition(index, ordered.length)])));
  }

  useEffect(() => {
    if (!preview) return;
    const frame = requestAnimationFrame(() => fit.current?.());
    return () => cancelAnimationFrame(frame);
  }, [preview]);

  function cancelPreview() {
    setPreview(undefined);
    const camera = previousCamera.current;
    if (camera)
      requestAnimationFrame(() => {
        void flow.current?.setViewport(camera);
      });
  }

  async function applyPositions(next: Map<string, XYPosition>) {
    if (!ready || busy) return;
    if (preview && previewRevision.current !== graph.revision) {
      cancelPreview();
      setPositionError('Состав графа изменился. Откройте предпросмотр заново.');
      return;
    }
    if (pendingWrites.current.size || movementTimers.current.size) {
      setPositionError('Дождитесь сохранения перемещений.');
      return;
    }
    const expected = preview ? baseline.current : undo?.applied;
    if (!expected) return;
    setBusy(true);
    setPositionError('');
    if (preview) setUndo(undefined);
    let writes = 0;
    async function readPositions() {
      const fresh = await project.snapshot();
      if (fresh.graph.revision !== graph.revision) throw new Error('Состав графа изменился.');
      localPositions.current.clear();
      onLayout(fresh.layout);
      const positions = new Map(initial);
      for (const { agentId, x, y } of fresh.layout) positions.set(agentId, { x, y });
      return positions;
    }
    try {
      const before = await readPositions();
      for (const [id, point] of expected) {
        const actual = before.get(id);
        if (actual?.x !== point.x || actual.y !== point.y) {
          setPositionError('Позиции изменены другим клиентом. Карта обновлена, запись отменена.');
          return;
        }
      }
      for (const [id, position] of next) {
        const old = before.get(id);
        if (!old || (old.x === position.x && old.y === position.y)) continue;
        if (!mounted.current) return;
        writes++;
        await project.savePosition(id, crypto.randomUUID(), position);
      }
      if (!mounted.current) return;
      const applied = await readPositions();
      for (const [id, point] of next) {
        const actual = applied.get(id);
        if (actual?.x !== point.x || actual.y !== point.y) {
          setPositionError('Координаты изменились во время сохранения. Показаны позиции службы.');
          return;
        }
      }
      if (preview && writes) {
        setUndo({ revision: graph.revision, positions: before, applied });
      }
    } catch (failure) {
      let detail = 'Запись не начата.';
      if (writes && mounted.current) {
        try {
          await readPositions();
          detail = 'Сохранение прервано. Карта обновлена по данным службы.';
        } catch {
          detail = 'Результат неизвестен. Проверьте карту после восстановления связи.';
        }
      }
      setPositionError(detail + ' ' + errorMessage(failure, 'Не удалось проверить координаты.'));
    } finally {
      if (!preview) setUndo(undefined);
      setPreview(undefined);
      setBusy(false);
    }
  }
  function requestRemoval(nodeId: string) {
    setSelected(nodeId);
    setInspector(true);
    setVisitedProfiles((ids) => (ids.includes(nodeId) ? ids : [...ids, nodeId]));
    setRemoval({ id: nodeId, revision: graph.revision });
    requestAnimationFrame(() => {
      if (settings.current) settings.current.open = true;
      settings.current?.querySelector<HTMLButtonElement>('.remove-confirm button[type=button]')?.focus();
    });
  }
  function undoDeletion() {
    if (!deleted || graph.revision !== deleted.revision || !editable) return;
    restoreDialog.current?.close();
    const { entryAgentId, agents, links } = deleted.before;
    void save({ entryAgentId, agents, links });
  }
  const name = (id: string) => graph.agents.find((item) => item.id === id)?.name ?? id;
  return (
    <section
      className="graph-workspace"
      aria-label="Граф проекта"
      onKeyDownCapture={(event) => {
        const target = event.target as HTMLElement;
        if (!settingsOpen && !target.closest('input, textarea, select, dialog, [contenteditable=true]')) {
          if (event.code === 'KeyF' && !event.ctrlKey && !event.metaKey && !event.altKey) {
            event.preventDefault();
            resetCamera();
            return;
          }
          if (
            !event.repeat &&
            editable &&
            !adding &&
            (event.ctrlKey || event.metaKey) &&
            event.code === 'KeyZ' &&
            !event.shiftKey
          ) {
            event.preventDefault();
            if (undo?.revision === graph.revision) void applyPositions(undo.positions);
            else if (deleted?.revision === graph.revision) restoreDialog.current?.showModal();
            return;
          }
          const nodeId = target.closest<HTMLElement>('.react-flow__node')?.dataset.id;
          if (nodeId && event.key === 'Delete' && editable && !adding && snapshot.project.kind === 'repository') {
            event.preventDefault();
            requestRemoval(nodeId);
            return;
          }
        }
        if (
          settingsOpen &&
          !busy &&
          event.key === 'Escape' &&
          !(event.target as HTMLElement).closest('input, textarea, select, dialog')
        ) {
          const details = event.currentTarget.querySelector<HTMLDetailsElement>('.node-settings');
          if (details) {
            details.open = false;
            details.querySelector('summary')?.focus();
          }
          return;
        }
        if (adding === 'agent' && !busy && event.key === 'Escape') {
          event.preventDefault();
          setAdding(null);
          setCreation(undefined);
          return;
        }
        if (preview && !busy && event.key === 'Escape') {
          event.preventDefault();
          cancelPreview();
          return;
        }
        if (connecting && !busy && event.key === 'Escape') {
          event.stopPropagation();
          setError('');
          setAdding(null);
        }
      }}
    >
      {preview ? (
        <div className="project-toolbar">
          <strong>Предпросмотр раскладки</strong>
          <button disabled={busy} onClick={cancelPreview}>
            Отмена
          </button>
          <button className="primary" disabled={!ready || busy} onClick={() => void applyPositions(preview)}>
            Применить позиции
          </button>
        </div>
      ) : (
        <div className="project-toolbar map-bar">
          <div className="map-filters" role="group" aria-label="Активность агентов">
            <button
              disabled={connecting}
              aria-pressed={!neighbors && filter === 'all'}
              onClick={() => {
                setNeighbors(false);
                setFilter('all');
              }}
            >
              Все
            </button>
            <button
              disabled={!agent || connecting}
              aria-pressed={neighbors}
              onClick={() => {
                setNeighbors(!neighbors);
                setFilter('all');
              }}
            >
              {neighbors ? 'Весь граф' : 'Соседи'}
            </button>
            {(['running', 'waiting'] as const).map((value) => (
              <button
                key={value}
                disabled={connecting}
                aria-pressed={filter === value}
                onClick={() => {
                  setNeighbors(false);
                  setFilter(value);
                }}
              >
                {value === 'running' ? 'В работе' : 'Нужен ответ'}
              </button>
            ))}
          </div>
          <AgentSearch agents={graph.agents} tasks={tasks} select={locate} />
          {undo?.revision === graph.revision && (
            <button disabled={!editable} onClick={() => void applyPositions(undo.positions)}>
              {undo.positions.size === 1 ? 'Отменить перемещение' : 'Отменить раскладку'}
            </button>
          )}
          {deleted?.revision === graph.revision && (
            <>
              <button disabled={!editable} onClick={() => restoreDialog.current?.showModal()}>
                Восстановить агента
              </button>
              <dialog ref={restoreDialog} className="run-dialog" aria-label="Восстановление агента">
                <h2>Восстановить агента «{deleted.name}»?</h2>
                <p>Будут восстановлены его права, связи и прежняя входная вершина.</p>
                <button autoFocus onClick={() => restoreDialog.current?.close()}>
                  Отмена
                </button>
                <button className="primary" disabled={!editable} onClick={undoDeletion}>
                  Подтвердить восстановление
                </button>
              </dialog>
            </>
          )}
          <button className="arrange-map" title="Упорядочить" disabled={!editable || !!adding || graph.agents.length < 2} onClick={arrange}>
            <ListTree />
            Упорядочить
          </button>
          <button
            title={inspector ? 'Скрыть инспектор' : 'Показать инспектор'}
            aria-label={inspector ? 'Скрыть инспектор' : 'Показать инспектор'}
            onClick={() => setInspector(!inspector)}
          >
            <PanelRight />
          </button>
          <button
            type="button"
            className="primary"
            title="Добавить агента"
            aria-label="Агент · создать вершину"
            disabled={!editable || snapshot.project.kind === 'personal'}
            onClick={() => {
              setCreation(undefined);
              setAdding('agent');
            }}
          >
            <Plus />
            Агент
          </button>
          {snapshot.project.kind === 'repository' && (
            <button
              type="button"
              title="Добавить из шаблона"
              aria-label="Добавить из шаблона"
              disabled={!editable}
              onClick={() => {
                setError('');
                setAdding('template');
              }}
            >
              <Blocks />
            </button>
          )}
          <button
            type="button"
            title="Связать с…"
            disabled={!editable || !agent || graph.agents.length < 2}
            aria-pressed={connecting}
            onClick={() => {
              setError('');
              setLinkNotice('');
              setExtraPermission(undefined);
              setNeighbors(false);
              setAdding(connecting ? null : 'link');
            }}
          >
            <Link2 />
            Связать с…
          </button>
        </div>
      )}
      <dialog
        ref={mapMenu}
        className="map-menu"
        aria-label="Действия на карте"
        onClick={(event) => {
          if (event.target === event.currentTarget || (event.target as HTMLElement).closest('button'))
            event.currentTarget.close();
        }}
      >
        {context?.node && (
          <>
            <button onClick={() => locate(context.node!)}>Центрировать</button>
            <button
              onClick={() => {
                setSelected(context.node!);
                setFilter('all');
                setNeighbors(true);
                setInspector(true);
              }}
            >
              Показать соседей
            </button>
            <button disabled={!editable} onClick={() => requestRemoval(context.node!)}>
              Удалить агента…
            </button>
          </>
        )}
        <button
          disabled={!editable}
          onClick={() => {
            setCreation(context);
            setAdding('agent');
          }}
        >
          {context?.node ? 'Связанный агент' : 'Создать агента здесь'}
        </button>
        <button
          onClick={() => {
            resetCamera();
          }}
        >
          Вписать в окно
        </button>
        <button disabled={!editable || graph.agents.length < 2} onClick={arrange}>
          Упорядочить карту
        </button>
      </dialog>
      {adding === 'agent' && creation?.node && (
        <p role="status">Новый агент и «{name(creation.node)}» смогут писать друг другу.</p>
      )}
      {adding === 'agent' && (
        <AgentForm
          project={project}
          llm={llm}
          active={ready && visible}
          editable={editable}
          onSave={saveAgent}
          onClose={() => setAdding(null)}
        />
      )}
      {adding === 'template' && (
        <AddAgentTemplate
          project={project}
          projectId={snapshot.project.id}
          llm={llm}
          revision={graph.revision}
          editable={editable}
          onAdd={(updated) => {
            setSelected(updated.agents.at(-1)?.id ?? null);
            setNeighbors(false);
            setAdding(null);
            onGraph(updated);
          }}
          onClose={() => setAdding(null)}
        />
      )}
      {connecting && agent && (
        <form
          className="surface graph-form"
          aria-label="Новая связь"
          onSubmit={(event) => {
            event.preventDefault();
            void linkTo(String(new FormData(event.currentTarget).get('target')));
          }}
        >
          <p>Выберите вершину на карте, чтобы связать её с «{agent.name}». Оба агента смогут писать друг другу.</p>
          <div className="project-toolbar">
            <label>
              Или выберите из списка{' '}
              <select required name="target" defaultValue="" disabled={!editable}>
                <option value="" disabled>
                  Выберите вершину
                </option>
                {graph.agents
                  .filter((item) => item.id !== agent.id)
                  .map((item) => (
                    <option key={item.id} value={item.id}>
                      {item.name}
                    </option>
                  ))}
              </select>
            </label>
            <button type="submit" className="primary" disabled={!editable}>
              Связать
            </button>
            <button
              type="button"
              disabled={busy}
              onClick={() => {
                setError('');
                setAdding(null);
              }}
            >
              Отмена
            </button>
          </div>
          <details>
            <summary>Дополнительные разрешения</summary>
            <label>
              Что ещё разрешить агенту «{agent.name}»{' '}
              <select
                value={extraPermission ?? ''}
                disabled={!editable}
                onChange={(event) =>
                  setExtraPermission(
                    event.target.value === 'task' ? 'task' : event.target.value === 'handoff' ? 'handoff' : undefined,
                  )
                }
              >
                <option value="">Только переписка</option>
                <option value="handoff">Передавать поручения выбранному агенту</option>
                <option value="task">Ставить задачи выбранному агенту</option>
              </select>
            </label>
          </details>
        </form>
      )}
      {linkNotice && (
        <p className="field-note" role="status">
          {linkNotice}
        </p>
      )}
      {error && (
        <p className="notice error" role="alert">
          {error}
        </p>
      )}
      {positionError && (
        <p className="notice error" role="alert">
          {positionError}{' '}
          <button type="button" onClick={() => setPositionError('')}>
            Закрыть уведомление
          </button>
        </p>
      )}
      <div className="graph-split" data-inspector={inspector && !preview}>
        <div className="graph-canvas-panel">
          <div className="canvas-heading">
            <span>
              Агенты {scopedAgents.length} / {graph.agents.length} · Связи {edges.length}
              <span> · Ревизия {graph.revision}</span>
            </span>
          </div>
          <div
            ref={canvas}
            onContextMenu={(event) => {
              if (
                preview ||
                adding ||
                busy ||
                snapshot.project.kind !== 'repository' ||
                !flow.current ||
                !mapMenu.current
              )
                return;
              event.preventDefault();
              const node = (event.target as HTMLElement).closest<HTMLElement>('.react-flow__node')?.dataset.id;
              const point = flow.current.screenToFlowPosition({ x: event.clientX, y: event.clientY });
              if (node) point.x += 270;
              setContext({ node, point });
              const menu = mapMenu.current;
              menu.style.left = Math.max(0, Math.min(innerWidth - 250, event.clientX)) + 'px';
              menu.style.top = Math.max(0, Math.min(innerHeight - 300, event.clientY)) + 'px';
              requestAnimationFrame(() => {
                if (menu.isConnected && !menu.open) menu.showModal();
              });
            }}
            className={connecting ? 'graph-canvas choosing-peer' : 'graph-canvas'}
            onKeyDownCapture={(event) => {
              if (!connecting || (event.key !== 'Enter' && event.key !== ' ')) return;
              const node = (event.target as HTMLElement).closest<HTMLElement>('.react-flow__node');
              if (node?.dataset.id) {
                event.preventDefault();
                event.stopPropagation();
                void linkTo(node.dataset.id);
              }
            }}
            onFocusCapture={(event) => {
              const target = event.target as HTMLElement;
              setHighlighted(target.closest<HTMLElement>('.react-flow__node')?.dataset.id ?? null);
            }}
            onBlurCapture={() => setHighlighted(null)}
          >
            {graph.agents.length > 0 && !scopedAgents.length && (
              <div className="map-empty" role="status">
                Нет агентов с выбранной активностью
              </div>
            )}
            {!graph.agents.length && (
              <div className="map-empty">
                <Network size={36} />
                <h3>На карте пока нет агентов</h3>
                <p>Создайте первую вершину или выберите агента из шаблона.</p>
              </div>
            )}
            {(visible || hasOpened) && (
              <ReactFlow
                nodes={nodes}
                edges={edges}
                edgeTypes={connectionEdgeTypes}
                fitView={!persistedViewport}
                fitViewOptions={fitOptions}
                defaultViewport={persistedViewport}
                onInit={(instance) => {
                  flow.current = instance;
                  fit.current = () => {
                    void instance.fitView(fitOptions);
                  };
                }}
                onMoveEnd={(event, value) => {
                  if (event) autoFit.current = false;
                  if (!preview && !autoFit.current) persistViewport(viewportKey, value);
                }}
                onNodesChange={changeNodes}
                onEdgeClick={(_, edge) => inspectConnection(edge.source, edge.id)}
                onNodeClick={(_event, item) => {
                  if (connecting) void linkTo(item.id);
                  else if (!preview) {
                    setPairId('');
                    setSelected(item.id);
                    setInspector(true);
                  }
                }}
                onNodeMouseEnter={(_event, item) => setHighlighted(item.id)}
                onNodeMouseLeave={() => setHighlighted(null)}
                onPaneClick={() => {
                  if (!connecting && !preview) {
                    setPairId('');
                    setInspector(false);
                    setNeighbors(false);
                  }
                }}
                nodesConnectable={false}
                deleteKeyCode={null}
                maxZoom={2.5}
                minZoom={0.08}
                className="dark"
                ariaLabelConfig={{
                  'node.a11yDescription.default': 'Выберите вершину клавишей Enter и перемещайте её стрелками.',
                  'controls.zoomIn.ariaLabel': 'Приблизить',
                  'controls.zoomOut.ariaLabel': 'Отдалить',
                  'controls.fitView.ariaLabel': 'Вписать граф',
                }}
              >
                <Background gap={22} size={1.35} color="var(--input-border)" />
                <Controls
                  onZoomIn={() => {
                    autoFit.current = false;
                  }}
                  onZoomOut={() => {
                    autoFit.current = false;
                  }}
                  onFitView={resetCamera}
                  fitViewOptions={fitOptions}
                  orientation="horizontal"
                  showInteractive={false}
                >
                  <ZoomLevel />
                </Controls>
              </ReactFlow>
            )}
          </div>
          <p className="graph-legend">
            <span aria-hidden="true">↔</span> Взаимная связь <span aria-hidden="true">→</span> В одну сторону
          </p>
        </div>
        <aside hidden={!inspector || Boolean(preview)} className="graph-agent-card" aria-label="Инспектор вершины">
          {agent ? (
            <>
              {inspected && !settingsOpen && (
                <section className="pair-inspector" data-pair={inspected.id} tabIndex={-1}
                  onKeyDown={event => { if (event.key === 'Escape') {event.stopPropagation(); closePair();} }}>
                  <header className="inspector-identity">
                    <Link2/><div><h3>Связь агентов</h3><small>{inspected.reciprocal ? 'Два направления' : 'Одно направление'}</small></div>
                    <button aria-label="Закрыть связь" onClick={closePair}><X/></button>
                  </header>
                  {inspected.directions.map((direction,index) => (
                    <section key={index}>
                      <strong>{name(direction.fromAgentId)} → {name(direction.toAgentId)}</strong>
                      {direction.permissions?.map(right => <p key={right}><Check/>{
                        ({question:'Переписка', task:'Постановка задач', handoff:'Передача поручений'})[right] ?? right
                      }</p>)}
                      {!direction.permissions?.length && <p>Нет разрешений</p>}
                      <button className="link-button" onClick={() => locate(direction.toAgentId)}>К агенту «{name(direction.toAgentId)}» ↗</button>
                    </section>
                  ))}
                  <p className="field-note">Стрелка показывает разрешённое направление работы.</p>
                  <button onClick={() => editConnection(agent.id, inspected.id)}>Изменить права</button>
                </section>
              )}
              <SessionInspector
                onClose={() => setInspector(false)}
                key={agent.id}
                agent={agent}
                snapshot={snapshot}
                tasks={tasks}
                activity={activity}
                project={project}
                boardError={boardError}
                ready={ready && visible}
                onSession={onSession}
                reply={reply}
                onTask={onTask}
              />
              {!settingsOpen && selectedConnections.length > 0 && (
                <nav className="peer-list" aria-label="Связи агента">
                  <h4>Связи · {selectedConnections.length}</h4>
                  {selectedConnections.map((pair) => (
                    <button type="button" key={pair.id} onClick={() => inspectConnection(agent.id, pair.id)}>
                      <AgentIcon name={name(pair.source === agent.id ? pair.target : pair.source)}
                        entry={(pair.source === agent.id ? pair.target : pair.source) === graph.entryAgentId} />
                      {name(pair.source === agent.id ? pair.target : pair.source)}
                      <small title={pair.reciprocal ? 'Взаимная' : pair.source === agent.id ? 'Исходящая' : 'Входящая'}>
                        {pair.reciprocal ? '↔' : pair.source === agent.id ? '→' : '←'}
                      </small>
                    </button>
                  ))}
                </nav>
              )}
              {!settingsOpen && agent.route?.model && <div className="inspector-model">
                <span>Модель</span><strong>{agent.route.model}</strong>
              </div>}
              <details
                ref={settings}
                className="node-settings"
                onToggle={(event) => {
                  setSettingsOpen(event.currentTarget.open);
                  if (!event.currentTarget.open && modelTarget && visible) onReturnToChat();
                  if (event.currentTarget.open) {
                    setVisitedProfiles((ids) => (ids.includes(agent.id) ? ids : [...ids, agent.id]));
                    setProfileSearch('');
                    window.scrollTo(0, 0);
                  }
                }}
              >
                <summary>{settingsOpen ? modelTarget ? '←  К разговору' : '←  Граф агентов' : 'Настройки вершины'}</summary>
                <nav className="profile-list" aria-label="Агенты проекта">
                  <h3>Агенты · {graph.agents.length}</h3>
                  <input
                    type="search"
                    aria-label="Найти агента"
                    placeholder="Найти агента"
                    value={profileSearch}
                    onChange={(event) => setProfileSearch(event.target.value)}
                  />
                  {graph.agents
                    .filter((a) => a.name.toLocaleLowerCase().includes(profileSearch.trim().toLocaleLowerCase()))
                    .map((a) => (
                      <button
                        type="button"
                        key={a.id}
                        aria-current={a.id === agent.id ? 'page' : undefined}
                        disabled={busy}
                        onClick={() => switchProfile(a.id)}
                      >
                        <AgentIcon name={a.name} entry={a.id === graph.entryAgentId} />
                        {a.name}
                      </button>
                    ))}
                  {!graph.agents.some((a) =>
                    a.name.toLocaleLowerCase().includes(profileSearch.trim().toLocaleLowerCase()),
                  ) && <p role="status">Агенты не найдены</p>}
                </nav>
                <header className="profile-identity">
                  <AgentIcon name={agent.name} entry={agent.id === graph.entryAgentId} />
                  <div>
                    <h2>{agent.name}</h2>
                    <select className="profile-picker" aria-label="Агент проекта" disabled={busy}
                      value={agent.id} onChange={event => switchProfile(event.target.value)}>
                      {graph.agents.map(item => <option key={item.id} value={item.id}>{item.name}</option>)}
                    </select>
                    <p>{agent.route?.model ?? 'Модель не выбрана'}{agent.route?.effort && ' · ' + agent.route.effort}</p>
                  </div>
                  <small>Ревизия {graph.revision}</small>
                </header>
                {graph.agents
                  .filter((item) => visitedProfiles.includes(item.id))
                  .map((item) => (
                    <div key={item.id} hidden={item.id !== agent.id}>
                      <ExistingAgentForm
                        project={project}
                        llm={llm}
                        active={ready && visible && settingsOpen && item.id === agent.id}
                        agent={item}
                        openModel={modelTarget === item.id}
                        isEntry={graph.entryAgentId === item.id}
                        personal={snapshot.project.kind === 'personal'}
                        editable={editable && item.id === agent.id}
                        onSave={saveAgent}
                      />
                    </div>
                  ))}
                <button
                  type="button"
                  disabled={!editable}
                  onClick={() => {
                    void saveTemplate(agent);
                  }}
                >
                  Сохранить как шаблон
                </button>
                {templateSaved === agent.id && <p role="status">Шаблон сохранён в разделе «Агенты».</p>}
                {selectedConnections.length > 0 && (
                  <>
                    <h4>Связи</h4>
                    <ul className="connection-list">
                      {selectedConnections.map((pair) => (
                        <li key={pair.id} tabIndex={-1} data-pair={pair.id}>
                          <strong>
                            {name(pair.source)} {pair.reciprocal ? '—' : '→'} {name(pair.target)}
                          </strong>
                          <ul>
                            {pair.directions.map((direction, index) => (
                              <li key={index}>
                                {name(direction.fromAgentId)} → {name(direction.toAgentId)} ·{' '}
                                {direction.permissions
                                  ?.map(
                                    (right) =>
                                      ({ question: 'переписка', task: 'задачи', handoff: 'передача поручений' })[
                                        right
                                      ] ?? right,
                                  )
                                  .join(', ') || 'нет разрешений'}
                                <form
                                  className="direction-rights"
                                  key={graph.revision}
                                  onSubmit={(event) => {
                                    event.preventDefault();
                                    if (!editable) return;
                                    const fields = new FormData(event.currentTarget);
                                    const permissions = [
                                      ...(direction.permissions ?? []).filter(
                                        (right) => !['question', 'task', 'handoff'].includes(right),
                                      ),
                                      ...fields.getAll('grant').map(String),
                                    ];
                                    if (!permissions.length) {
                                      setError('Чтобы снять все права, удалите направление или связь.');
                                      return;
                                    }
                                    void save({
                                      entryAgentId: graph.entryAgentId,
                                      agents: graph.agents,
                                      links: graph.links.map((link) =>
                                        link === direction ? { ...link, permissions } : link,
                                      ),
                                    });
                                  }}
                                >
                                  <fieldset disabled={!editable}>
                                    <legend>
                                      {name(direction.fromAgentId)} → {name(direction.toAgentId)}
                                    </legend>
                                    {Object.entries({
                                      question: 'Задавать вопросы',
                                      task: 'Ставить задачи',
                                      handoff: 'Передавать поручения',
                                    }).map(([right, label]) => (
                                      <label key={right} className="checkbox">
                                        <input
                                          type="checkbox"
                                          name="grant"
                                          value={right}
                                          defaultChecked={direction.permissions?.includes(right)}
                                        />
                                        {label}
                                      </label>
                                    ))}
                                    <button type="submit">Сохранить права направления</button>
                                  </fieldset>
                                </form>
                                {pair.reciprocal && (
                                  <button
                                    type="button"
                                    disabled={!editable}
                                    onClick={() =>
                                      void save({
                                        entryAgentId: graph.entryAgentId,
                                        agents: graph.agents,
                                        links: graph.links.filter((link) => link !== direction),
                                      })
                                    }
                                  >
                                    Удалить направление
                                  </button>
                                )}
                              </li>
                            ))}
                          </ul>
                          <button
                            type="button"
                            disabled={!editable}
                            onClick={() =>
                              void save({
                                entryAgentId: graph.entryAgentId,
                                agents: graph.agents,
                                links: graph.links.filter((link) => !pair.directions.includes(link)),
                              })
                            }
                          >
                            Удалить связь
                          </button>
                        </li>
                      ))}
                    </ul>
                  </>
                )}
                {snapshot.project.kind === 'repository' &&
                  (removal?.id === agent.id && removal.revision === graph.revision ? (
                    <form
                      className="surface graph-form remove-confirm"
                      aria-label="Подтверждение удаления агента"
                      onSubmit={async (event) => {
                        event.preventDefault();
                        const replacement = new FormData(event.currentTarget).get('replacement');
                        const next = withoutVertex(graph, agent.id, replacement ? String(replacement) : null);
                        const saved = await save(next);
                        if (saved) {
                          setDeleted({ revision: saved.revision, before: graph, name: agent.name });
                          setRemoval(null);
                          if (settings.current) settings.current.open = false;
                          setSettingsOpen(false);
                          setSelected(next.entryAgentId);
                          setNeighbors(false);
                        }
                      }}
                    >
                      <h4>Удалить «{agent.name}» из графа?</h4>
                      <p>Вместе с агентом будут удалены его связи ({selectedConnections.length}).</p>
                      {agent.id === graph.entryAgentId &&
                        (graph.agents.length > 1 ? (
                          <label>
                            Кто будет принимать новые поручения?
                            <select required name="replacement" defaultValue="" disabled={busy}>
                              <option value="" disabled>
                                Выберите входного агента
                              </option>
                              {graph.agents
                                .filter((item) => item.id !== agent.id)
                                .map((item) => (
                                  <option key={item.id} value={item.id}>
                                    {item.name}
                                  </option>
                                ))}
                            </select>
                          </label>
                        ) : (
                          <p>Граф станет пустым. Для нового поручения потребуется добавить агента.</p>
                        ))}
                      <div className="project-toolbar">
                        <button type="submit" disabled={!editable}>
                          Подтвердить удаление
                        </button>
                        <button type="button" disabled={busy} onClick={() => setRemoval(null)}>
                          Отмена
                        </button>
                      </div>
                    </form>
                  ) : (
                    <button
                      className="remove-agent"
                      type="button"
                      disabled={!editable}
                      onClick={() => setRemoval({ id: agent.id, revision: graph.revision })}
                    >
                      Удалить агента из графа
                    </button>
                  ))}
              </details>
            </>
          ) : (
            <div className="inspector-empty">
              <MousePointer2 />
              <h3>Инспектор вершины</h3>
              <p>Выберите вершину на графе, чтобы открыть её сессии и поручения.</p>
            </div>
          )}
        </aside>
      </div>
      {!graph.agents.length && (
        <p className="field-note">Добавьте входную вершину, чтобы запустить работу в проекте.</p>
      )}
    </section>
  );
}
