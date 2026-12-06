import { useEffect, useRef, useState } from 'react';
import type { FormEvent } from 'react';
import type { AgentConfiguration, AgentTemplate, AgentTemplatesApi, AgentTemplateSelection } from './agent-template-api';
import { connectionName, errorMessage } from './llm';
import type { Connection, LlmOperations, Role } from './llm';
import { useVertexRoute, VertexRouteFields } from './vertex-route';
import type { KernelGraph, ProjectResource } from './project-api';

interface AgentTemplatesPageProps {
  templates: AgentTemplatesApi;
  llm: LlmOperations;
  roles: Role[];
  connections: Connection[];
  onOpenConnections: () => void;
}

export function AgentTemplatesPage({ templates, llm, roles, connections, onOpenConnections }: AgentTemplatesPageProps) {
  const [library, setLibrary] = useState<AgentTemplate[] | null>(null);
  const [selectedId, setSelectedId] = useState<string | null>(null);
  const [draft, setDraft] = useState<AgentConfiguration | null>(null);
  const [profile, setProfile] = useState('');
  const [loadError, setLoadError] = useState('');
  const [generation, setGeneration] = useState(0);
  const [saving, setSaving] = useState(false);
  const [saveMessage, setSaveMessage] = useState('');
  const dirty = useRef(false);
  const selected = library?.find((template) => template.id === selectedId) ?? library?.[0];
  const role = roles.find(({ id }) => id === profile);
  const route = role?.connectionId && role.model ? { connectionId: role.connectionId, model: role.model } : undefined;
  const connection = route && connections.find(({ id }) => id === route.connectionId);

  useEffect(() => {
    let current = true;
    void templates.list().then((items) => {
      if (!current) return;
      setLibrary(items);
      setLoadError('');
    }, (failure: unknown) => {
      if (current) setLoadError(errorMessage(failure, 'Не удалось загрузить шаблоны.'));
    });
    return () => { current = false; };
  }, [templates, generation]);

  function discardEdits() {
    if (dirty.current && !window.confirm('Отбросить несохранённые изменения шаблона?')) return false;
    dirty.current = false;
    return true;
  }

  function startDraft() {
    if (!discardEdits()) return;
    setSaveMessage('');
    setDraft({ name: role?.name ?? '', route });
  }

  return <div className="roles-layout">
    <section className="surface role-list" aria-label="Библиотека шаблонов">
      {roles.length > 0 && <label>{draft ? 'Профиль для следующего шаблона' : 'Профиль для нового шаблона'}
        <select value={role?.id ?? ''} onChange={(event) => setProfile(event.target.value)} disabled={!library || saving}>
          <option value="">Пустая карточка</option>
          {roles.map((role) => <option key={role.id} value={role.id}>{role.name}</option>)}
        </select>
      </label>}
      {role && <dl className="template-profile-preview" aria-live="polite">
        <dt>Имя агента</dt><dd>{role.name}</dd>
        <dt>Подключение</dt><dd>{connection ? connectionName(connection) : route ? 'Недоступное подключение' : 'Без подключения'}</dd>
        <dt>Модель</dt><dd>{route?.model ?? 'Без модели'}</dd>
      </dl>}
      <button type="button" className="primary" onClick={startDraft} disabled={!library || saving || draft !== null}>Создать шаблон</button>
      {loadError && <p className="notice error" role="alert">{loadError}
        <button type="button" onClick={() => setGeneration(generation + 1)}>Повторить</button>
      </p>}
      {saveMessage && <p role="status">{saveMessage}</p>}
      {!library && !loadError && <p role="status">Загрузка шаблонов…</p>}
      {library?.length === 0 && <p className="surface-description">Шаблонов пока нет.</p>}
      {!!library?.length && <ul>
        {library.map(({ id, version, configuration }) => <li key={id}>
          <button type="button" className="role-button" disabled={saving} aria-pressed={!draft && selected?.id === id} onClick={() => {
            if ((!draft && selected?.id === id) || !discardEdits()) return;
            setSaveMessage('');
            setDraft(null);
            setSelectedId(id);
          }}>
            <strong>{configuration.name}</strong>
            <small>{configuration.route?.model ?? 'Без модели'} · вер. {version}</small>
          </button>
        </li>)}
      </ul>}
    </section>
    {(draft || selected) ? <TemplateForm key={draft ? 'new' : `${selected?.id}:${selected?.version}`}
      configuration={draft ?? selected!.configuration} template={draft ? undefined : selected}
      templates={templates} llm={llm} onBusy={setSaving} onOpenConnections={onOpenConnections}
      onEdit={() => { dirty.current = true; }}
      onCancel={draft ? () => { if (discardEdits()) setDraft(null); } : undefined}
      onSave={(saved) => {
        dirty.current = false;
        setLibrary((items) => items?.some(({ id }) => id === saved.id)
          ? items.map((item) => item.id === saved.id ? saved : item) : [...(items ?? []), saved]);
        setSaveMessage('Шаблон сохранён.');
        setSelectedId(saved.id);
        setDraft(null);
      }}
      onRemove={(id) => {
        dirty.current = false;
        setLibrary((items) => items?.filter((item) => item.id !== id) ?? []);
        setSelectedId(null);
        setSaveMessage('Шаблон удалён.');
      }} /> : <section className="surface empty-role">
        <h2>Сохраните настройки агента</h2>
        <p>Откройте граф проекта и выберите «Добавить из шаблона», чтобы создать отдельную вершину.</p>
      </section>}
  </div>;
}

function TemplateForm({ configuration, template, templates, llm, onBusy, onOpenConnections, onEdit, onCancel, onSave, onRemove }: {
  configuration: AgentConfiguration;
  template?: AgentTemplate;
  templates: AgentTemplatesApi;
  llm: LlmOperations;
  onOpenConnections: () => void;
  onBusy: (busy: boolean) => void;
  onEdit: () => void;
  onCancel?: () => void;
  onSave: (item: AgentTemplate) => void;
  onRemove: (id: string) => void;
}) {
  const picker = useVertexRoute(llm, true, {
    connectionId: configuration.route?.connectionId ?? '', model: configuration.route?.model ?? '',
  });
  const [effort, setEffort] = useState(configuration.route?.effort ?? undefined);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);

  async function save(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (busy || !picker.valid) return;
    const values = new FormData(event.currentTarget);
    const text = (field: string) => String(values.get(field) ?? '').trim();
    const list = (field: string) => [...new Set(text(field).split(/[\n,]+/).map((value) => value.trim()).filter(Boolean))];
    const next: AgentConfiguration = {
      name: text('name'), description: text('description'), instructions: String(values.get('instructions') ?? ''),
      route: picker.value.connectionId ? { ...picker.value, effort } : null,
      permissions: list('permissions'), skillRefs: list('skillRefs'), mcpRefs: list('mcpRefs'),
      fileRoots: values.has('restrictFiles') ? list('fileRoots') : null, taskLimit: text('taskLimit') ? Number(text('taskLimit')) : null,
    };
    setBusy(true);
    onBusy(true);
    setError('');
    try {
      onSave(template
        ? await templates.edit(template.id, { expectedVersion: template.version, configuration: next })
        : await templates.create(next));
    } catch (failure) {
      setError(errorMessage(failure, 'Не удалось сохранить шаблон.'));
    } finally {
      setBusy(false);
      onBusy(false);
    }
  }

  async function remove() {
    if (!template || busy || !window.confirm(`Удалить шаблон «${template.configuration.name}»?`)) return;
    setBusy(true);
    onBusy(true);
    setError('');
    try {
      await templates.remove(template.id, template.version);
      onRemove(template.id);
    } catch (failure) {
      setError(errorMessage(failure, 'Не удалось удалить шаблон.'));
    } finally {
      setBusy(false);
      onBusy(false);
    }
  }

  return <section className="surface">
    <h2>{template ? 'Настройки шаблона' : 'Новый шаблон'}</h2>
    <form className="graph-form" onChange={onEdit} onSubmit={(event) => { void save(event); }}>
      <label>Имя агента <input required name="name" maxLength={200} defaultValue={configuration.name} /></label>
      <label>Описание <input name="description" defaultValue={configuration.description ?? ''} /></label>
      <label>Инструкции <textarea name="instructions" defaultValue={configuration.instructions ?? ''} /></label>
      <VertexRouteFields picker={picker} effort={effort} onEffortChange={setEffort} />
      {picker.connections && !picker.connections.some(({ connected }) => connected) &&
        <button type="button" onClick={onOpenConnections}>Открыть подключения</button>}
      <label>Права инструментов <textarea name="permissions" defaultValue={configuration.permissions?.join('\n')} />
        <small>Идентификаторы через запятую или с новой строки, например read_goal, list_peers, file_read.</small>
      </label>
      <label>ID навыков <textarea name="skillRefs" defaultValue={configuration.skillRefs?.join('\n')} /></label>
      <label>ID MCP-серверов <textarea name="mcpRefs" defaultValue={configuration.mcpRefs?.join('\n')} /></label>
      <label className="checkbox"><input type="checkbox" name="restrictFiles" defaultChecked={configuration.fileRoots != null} />
        Задать явный список каталогов для файловых инструментов</label>
      <label>Относительные каталоги <textarea name="fileRoots" defaultValue={configuration.fileRoots?.join('\n')} /></label>
      <label>Лимит поручений <input type="number" min={1} step={1} name="taskLimit" defaultValue={configuration.taskLimit ?? ''} /></label>
      {error && <p className="notice error" role="alert">{error}</p>}
      <div className="project-toolbar">
        <button type="submit" className="primary" disabled={busy || !picker.valid}>Сохранить шаблон</button>
        {onCancel && <button type="button" onClick={onCancel} disabled={busy}>Отмена</button>}
        {template && <button type="button" onClick={() => { void remove(); }} disabled={busy}>Удалить шаблон</button>}
      </div>
    </form>
  </section>;
}

const resourceLabels: Record<string, string> = {
  connection: 'Подключение', model: 'Модель', skill: 'Навык', mcp: 'MCP-сервер', permission: 'Право',
};

export function AddAgentTemplate({ project, projectId, llm, revision, editable, onAdd, onClose }: {
  project: ProjectResource;
  projectId: string;
  llm: LlmOperations;
  revision: number;
  editable: boolean;
  onAdd: (graph: KernelGraph) => void;
  onClose: () => void;
}) {
  const [items, setItems] = useState<AgentTemplate[] | null>(null);
  const [choice, setChoice] = useState<string>('');
  const [preview, setPreview] = useState<{ selection: AgentTemplateSelection; keys: { type: string; key: string }[] } | null>(null);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const [attempt, setAttempt] = useState(0);
  const [connection, setConnection] = useState<{ id: string; label: string; connected: boolean } | null>(null);
  const retry = useRef<{ key: string; commandId: string } | null>(null);
  const selected = items?.find((item) => item.id === choice);
  const previewMatches = preview && selected?.id === preview.selection.templateId &&
    selected.version === preview.selection.version;
  const blockedConnection = previewMatches ? preview.keys.find(({ type }) => type === 'connection')?.key : undefined;

  useEffect(() => {
    if (!blockedConnection) return;
    let current = true;
    void llm.getLlmSettings().then(({ connections }) => {
      const match = connections.find(({ id }) => id === blockedConnection);
      if (current && match) setConnection({ id: match.id, label: connectionName(match), connected: match.connected });
    }).catch(() => undefined);
    return () => { current = false; };
  }, [llm, blockedConnection]);

  useEffect(() => {
    let current = true;
    void project.templates.list().then((templates) => {
      if (current) setItems(templates);
    }, (failure: unknown) => {
      if (current) setError(errorMessage(failure, 'Не удалось прочитать шаблоны.'));
    });
    return () => { current = false; };
  }, [project, attempt]);

  useEffect(() => {
    if (!selected) return;
    let current = true;
    const selection = { templateId: selected.id, version: selected.version };
    void project.previewAgentTemplate(selection).then(({ unresolved }) => {
      if (current) setPreview({ selection, keys: unresolved });
    }, (failure: unknown) => {
      if (current) setError(errorMessage(failure, 'Не удалось проверить доступ проекта.'));
    });
    return () => { current = false; };
  }, [project, selected, attempt]);

  async function allowConnection() {
    if (!editable || busy || !blockedConnection) return;
    setBusy(true);
    setError('');
    try {
      await project.allowPresetConnection(blockedConnection);
      setPreview(null);
      setAttempt(current => current + 1);
    } catch (failure) {
      setError(errorMessage(failure, 'Не удалось разрешить подключение для этого проекта.'));
    } finally {
      setBusy(false);
    }
  }

  async function add(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!editable || busy || !previewMatches || preview.keys.length) return;
    const key = JSON.stringify([preview.selection, revision]);
    if (retry.current?.key !== key) retry.current = { key, commandId: crypto.randomUUID() };
    setBusy(true);
    setError('');
    try {
      onAdd(await project.addAgentTemplate({
        ...preview.selection, expectedRevision: revision, commandId: retry.current.commandId,
      }));
    } catch (failure) {
      setError(errorMessage(failure, 'Не удалось добавить шаблон в граф.'));
    } finally {
      setBusy(false);
    }
  }

  return <form className="surface graph-form" onSubmit={(event) => { void add(event); }}>
    <label>Шаблон из библиотеки <select value={choice} disabled={busy || !items?.length} onChange={(event) => {
      setPreview(null);
      setError('');
      setChoice(event.target.value);
    }}>
      <option value="">Выберите шаблон</option>
      {items?.map(({ id, configuration, version }) => <option key={id} value={id}>{configuration.name} · вер. {version}</option>)}
    </select></label>
    {items?.length === 0 && <p className="field-note">Создайте шаблон в разделе «Агенты».</p>}
    {selected && !previewMatches && !error && <p role="status">Проверяю доступ проекта…</p>}
    {previewMatches && Boolean(preview.keys.length) && <div>
      <p>Проекту недоступны:</p>
      <ul>{preview.keys.map(({ type, key }) => <li key={`${type}:${key}`}>
        {resourceLabels[type] ?? type} · {type === 'connection' && connection?.id === key ? connection.label : key}
      </li>)}</ul>
      {blockedConnection && connection?.id === blockedConnection && connection.connected
        ? <button type="button" disabled={!editable || busy} onClick={() => { void allowConnection(); }}>
          Разрешить подключение «{connection.label}» этому проекту
        </button>
        : blockedConnection && <p className="field-note">Проверьте подключение в настройках службы.</p>}
      {blockedConnection && error && <p className="field-note">
        Если служба использует <code>HARNESS_PRESET_CONNECTION_GRANTS_FILE</code>, доступ задаёт владелец службы.
        ID проекта <code>{projectId}</code>, ID подключения <code>{blockedConnection}</code>.
      </p>}
    </div>}
    {error && <p className="notice error" role="alert">{error}</p>}
    <div className="project-toolbar">
      <button className="primary" type="submit" disabled={!editable || busy || !previewMatches || Boolean(preview.keys.length)}>
        Добавить копию
      </button>
      {(error || previewMatches && Boolean(preview.keys.length)) && <button type="button" disabled={busy} onClick={() => {
        setPreview(null);
        setError('');
        setAttempt(attempt + 1);
      }}>Обновить проверку</button>}
      <button type="button" onClick={onClose} disabled={busy}>Отмена</button>
    </div>
  </form>;
}
