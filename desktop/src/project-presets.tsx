import { presetDisplayName } from './preset-name';
import { PresetGraphPreview } from './preset-graph-preview';
import { useEffect, useRef, useState } from 'react';
import type { FormEvent } from 'react';
import { connectionName, errorMessage } from './llm';
import type { Connection, LlmOperations } from './llm';
import { useCatalog } from './model-catalog';
import type { CreatePreset, KernelGraph, KernelPreset, PresetConfiguration, PresetPreview, ProjectApi, ProjectResource } from './project-api';

interface Props {
  service: ProjectApi;
  project: ProjectResource;
  projectId: string;
  ready: boolean;
  onApplied: (graph: KernelGraph) => void;
  compact?: boolean;
}

type Source = 'empty' | 'copy' | 'project';

function readConfiguration(draft: string): PresetConfiguration {
  const value: unknown = JSON.parse(draft);
  if (!value || typeof value !== 'object'
    || !('agents' in value) || !Array.isArray(value.agents)
    || !('links' in value) || !Array.isArray(value.links)
    || !('entryAgentId' in value) || (value.entryAgentId !== null && typeof value.entryAgentId !== 'string')) {
    throw new Error('В конфигурации нужны массивы agents и links и поле entryAgentId.');
  }
  return value as PresetConfiguration;
}

function ConnectionReplacement({ index, label, connections, llm }: {
  index: number; label: string; connections: Connection[]; llm: LlmOperations;
}) {
  const [id, setId] = useState('');
  const { catalog, reload } = useCatalog(llm, id || null);
  return <>
    <label>{label} <select name={`replacement-${index}`} value={id} onChange={event => setId(event.target.value)}>
      <option value="">Убрать подключение из копии</option>
      {connections.map(connection => <option key={connection.id} value={connection.id}>{connectionName(connection)}</option>)}
    </select></label>
    {id && <label>Модель для замены <select key={id} name={`model-${index}`} defaultValue="" required>
      <option value="">{catalog?.state === 'ready' ? 'Выберите модель' : catalog?.state === 'error' ? 'Список моделей недоступен' : 'Загружаем модели…'}</option>
      {catalog?.state === 'ready' && catalog.models.map(model => <option key={model.id} value={model.id}>{model.label}</option>)}
    </select></label>}
    {catalog?.state === 'error' && <p className="notice error" role="alert">{catalog.message}{' '}
      <button type="button" onClick={reload}>Повторить загрузку моделей</button></p>}
    {catalog?.state === 'ready' && !catalog.models.length && <p>У подключения нет доступных моделей.</p>}
  </>;
}

export function ProjectPresets({ service, project, projectId, ready, onApplied, compact = false }: Props) {
  const [presets, setPresets] = useState<KernelPreset[]>([]);
  const [loaded, setLoaded] = useState<KernelPreset>();
  const [versionInput, setVersionInput] = useState('');
  const [name, setName] = useState('');
  const [draft, setDraft] = useState('');
  const [newName, setNewName] = useState('');
  const [source, setSource] = useState<Source>('empty');
  const [preview, setPreview] = useState<PresetPreview>();
  const [refresh, setRefresh] = useState(0);
  const [previewError, setPreviewError] = useState('');
  const [accounts, setAccounts] = useState<Connection[]>();
  const [accountError, setAccountError] = useState('');
  const [pending, setPending] = useState(false);
  const [error, setError] = useState('');
  const [status, setStatus] = useState('');
  const createRequest = useRef<{ key: string; id: string } | null>(null);
  const applyRequest = useRef<{ revision: number; id: string } | null>(null);
  const copyCommand = useRef<{ content: string; id: string } | null>(null);
  const selected = presets.find((preset) => preset.id === loaded?.id);

  useEffect(() => {
    if (!ready) return;
    let active = true;
    void service.presets().then(
      (items) => { if (active) setPresets(items); },
      (failure: unknown) => { if (active) setError(errorMessage(failure, 'Не удалось прочитать библиотеку.')); },
    );
    return () => { active = false; };
  }, [ready, service]);

  useEffect(() => {
    setPreview(undefined);
    setPreviewError('');
    setAccounts(undefined);
    setAccountError('');
    if (!loaded || !ready) return;
    let active = true;
    void project.previewPreset({ presetId: loaded.id, version: loaded.version }).then(
      result => {
        if (!active) return;
        setPreview(result);
        if (result.unresolved.some(issue => issue.type === 'connection')) {
          void service.llm.getLlmSettings().then(
            settings => { if (active) setAccounts(settings.connections); },
            cause => { if (active) setAccountError(errorMessage(cause, 'Не удалось прочитать список подключений службы.')); },
          );
        }
      },
      (failure: unknown) => { if (active) setPreviewError(errorMessage(failure, 'Не удалось проверить команду.')); },
    );
    return () => { active = false; };
  }, [loaded, ready, project, refresh, service.llm]);

  function load(preset?: KernelPreset) {
    setLoaded(preset);
    setPreview(undefined);
    setPreviewError('');
    setStatus('');
    setError('');
    applyRequest.current = null;
    copyCommand.current = null;
    if (preset) {
      setVersionInput(String(preset.version));
      setName(preset.name);
      setDraft(JSON.stringify(preset.configuration, null, 2));
      setRefresh(count => count + 1);
    }
  }

  function store(preset: KernelPreset) {
    setPresets((items) => items.some(({ id }) => id === preset.id)
      ? items.map((item) => item.id === preset.id ? preset : item)
      : [...items, preset]);
  }

  async function action(run: () => Promise<void>, fallback: string) {
    if (pending || !ready) return;
    setError('');
    setStatus('');
    setPending(true);
    try {
      await run();
    } catch (failure) {
      setError(errorMessage(failure, fallback));
    } finally {
      setPending(false);
    }
  }

  function readVersion(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!selected) return;
    void action(async () => load(await service.preset(selected.id, Number(versionInput))), 'Не удалось открыть версию.');
  }

  function rename(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!selected || !name.trim()) return;
    void action(async () => {
      const updated = await service.renamePreset(selected.id, name.trim());
      store(updated);
      setName(updated.name);
      setStatus('Имя сохранено.');
    }, 'Не удалось переименовать пресет.');
  }

  function saveVersion(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!selected) return;
    void action(async () => {
      const saved = await service.savePresetVersion(selected.id, {
        expectedVersion: selected.version,
        configuration: readConfiguration(draft),
      });
      store(saved);
      load(saved);
      setStatus(saved.version === selected.version ? `Конфигурация соответствует версии ${saved.version}.` : `Сохранена версия ${saved.version}.`);
    }, 'Не удалось сохранить конфигурацию.');
  }

  function create(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!newName.trim() || (source === 'copy' && !selected)) return;
    void action(async () => {
      const payload: Omit<CreatePreset, 'commandId'> = { name: newName.trim() };
      if (source === 'copy' && loaded) payload.sourcePreset = { presetId: loaded.id, version: loaded.version };
      if (source === 'project') payload.sourceProjectId = projectId;
      const key = JSON.stringify(payload);
      if (createRequest.current?.key !== key) createRequest.current = { key, id: crypto.randomUUID() };
      const entry = await service.createPreset({ ...payload, commandId: createRequest.current.id });
      createRequest.current = null;
      store(entry);
      load(entry);
      setNewName('');
      setStatus('Пресет создан.');
    }, 'Не удалось создать пресет.');
  }

  function recheck() {
    setError('');
    setPreview(undefined);
    setPreviewError('');
    setRefresh(count => count + 1);
  }

  function apply() {
    if (!loaded || !preview || preview.unresolved.length) return;
    void action(async () => {
      const revision = preview.before.revision;
      if (applyRequest.current?.revision !== revision) {
        applyRequest.current = { revision, id: crypto.randomUUID() };
      }
      try {
        const updated = await project.applyPreset({
          commandId: applyRequest.current.id, selection: { presetId: loaded.id, version: loaded.version },
          expectedRevision: revision, confirmed: true,
        });
        load();
        setStatus('Команда применена к графу проекта.');
        onApplied(updated);
      } catch (failure) {
        if (errorMessage(failure, '') !== 'Graph revision has changed (HTTP 409)') throw failure;
        applyRequest.current = null;
        setStatus('Граф изменился. Проверьте обновлённые данные перед применением команды.');
        recheck();
      }
    }, 'Не удалось применить команду.');
  }

  function grantConnection(connectionId: string) {
    void action(async () => {
      await project.allowPresetConnection(connectionId);
      recheck();
    }, 'Не удалось разрешить подключение проекту.');
  }

  function copyWithReplacements(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!loaded || !preview) return;
    const form = new FormData(event.currentTarget);
    const name = String(form.get('name') ?? '').trim();
    if (!name) return;
    const replacements = preview.unresolved.map((issue, index) => ({
      ...issue, value: String(form.get(`replacement-${index}`) ?? '').trim(),
      model: String(form.get(`model-${index}`) ?? ''),
    }));
    const configuration = {
      ...loaded.configuration,
      agents: loaded.configuration.agents.map((agent) => {
        const refer = replacements.filter((issue) => issue.agentId === agent.id);
        const connection = refer.find((ref) => ref.type === 'connection');
        function replace(refs: string[] | undefined, type: 'skill' | 'mcp') {
          return refs?.map((key) => refer.find((ref) => ref.type === type && ref.key === key)?.value ?? key)
            .filter(Boolean);
        }
        return {
          ...agent,
          route: connection && agent.route
            ? connection.value ? { connectionId: connection.value, model: connection.model } : undefined
            : agent.route,
          skillRefs: replace(agent.skillRefs, 'skill'),
          mcpRefs: replace(agent.mcpRefs, 'mcp'),
        };
      }),
    };
    const content = JSON.stringify({ name, configuration });
    if (copyCommand.current?.content !== content) copyCommand.current = { id: crypto.randomUUID(), content };
    const commandId = copyCommand.current.id;
    void action(async () => {
      const copy = await service.createPreset({ commandId, name, configuration });
      store(copy);
      load(copy);
    }, 'Не удалось сохранить копию пресета.');
  }

  const graph = preview?.after ?? loaded?.configuration;
  const unresolved = preview?.unresolved ?? [];
  const connected = accounts?.filter(account => account.connected) ?? [];
  const needsAccess = connected.filter(account => unresolved.some(issue => issue.type === 'connection' && issue.key === account.id));
  function resourceLabel(issue: PresetPreview['unresolved'][number]) {
    const agent = graph?.agents.find(agent => agent.id === issue.agentId)?.name ?? 'Агент недоступен';
    if (issue.type !== 'connection') {
      const type = issue.type === 'skill' ? 'Навык' : issue.type === 'mcp' ? 'MCP' : issue.type;
      return `${agent} · ${type} · ${issue.key}`;
    }
    const account = accounts?.find(account => account.id === issue.key);
    if (!accounts) return `${agent} · Подключение`;
    if (!account) return `${agent} · Подключение отсутствует в настройках службы. Выберите замену в копии.`;
    const detail = account.connected ? 'нужен допуск проекта' : 'отключено. Подключите его в настройках или выберите замену в копии.';
    return `${agent} · ${connectionName(account)} · ${detail}`;
  }
  return <section className="graph-form" aria-label={compact ? 'Пресет проекта' : 'Библиотека пресетов'}>
    {!compact && <h3>Библиотека пресетов</h3>}
    <label>Команда <select value={loaded?.id ?? ''} disabled={pending} onChange={(event) => {
      load(presets.find(preset => preset.id === event.target.value));
    }}>
      <option value="">Выберите команду</option>
      {presets.map((preset) => <option key={preset.id} value={preset.id}>
        {presetDisplayName(preset.name, preset.id, presets)} · версия {preset.id === loaded?.id ? loaded.version : preset.version}
      </option>)}
    </select></label>
    {selected && loaded && graph && <>
      <PresetGraphPreview key={JSON.stringify([loaded.id, loaded.version])} graph={graph} />
      {loaded.builtIn && graph.agents.some(agent => !agent.route?.model) && <p className="notice warning">
        Для части команды нужна модель. Выберите модель в настройках подключений и снова откройте список пресетов.
      </p>}
      {ready && !preview && !previewError && <p role="status">Проверяем ресурсы команды и текущий граф…</p>}
      {preview && preview.before.agents.length > 0 && <p className="field-note">
        Команда заменит граф проекта. Текущий состав — {preview.before.agents.slice(0, 3).map(agent => agent.name).join(', ')}
        {preview.before.agents.length > 3 && ` и ещё ${preview.before.agents.length - 3}`}.
      </p>}
      {previewError && <p className="notice error" role="alert">{previewError}</p>}
      {unresolved.length > 0 && <section className="graph-form" aria-label="Недоступные ресурсы">
        <p className="notice warning">Чтобы применить команду, предоставьте ей доступ к ресурсам или укажите замены в копии пресета.</p>
        <ul>{unresolved.map(issue => <li key={JSON.stringify(issue)}>{resourceLabel(issue)}</li>)}</ul>
        {accountError && <p className="notice error" role="alert">{accountError}</p>}
        {!accounts && !accountError && unresolved.some(issue => issue.type === 'connection') && <p role="status">Загружаем подключения…</p>}
        {needsAccess.map(account => <div key={account.id}><button type="button" disabled={!ready || pending}
          onClick={() => grantConnection(account.id)}>Разрешить подключение «{connectionName(account)}» проекту</button></div>)}
        <details><summary>Заменить ресурсы в копии</summary>
          <form className="graph-form" onSubmit={copyWithReplacements}>
            <label>Имя копии <input name="name" required maxLength={200} defaultValue={loaded.name + ' · копия'} /></label>
            <p className="field-note">Пустое поле убирает ресурс из копии.</p>
            {unresolved.map((issue, index) => issue.type === 'connection'
              ? <ConnectionReplacement key={JSON.stringify(issue)} index={index} label={graph.agents.find(agent => agent.id === issue.agentId)?.name ?? 'Агент недоступен'}
                  connections={connected} llm={service.llm} />
              : <label key={JSON.stringify(issue)}>{resourceLabel(issue)}
                  <input name={`replacement-${index}`} aria-label={`Замена ${issue.key}`} />
                </label>)}
            <button type="submit" disabled={!ready || pending}>Подготовить копию с заменами</button>
          </form>
        </details>
      </section>}
      {(previewError || unresolved.length > 0) && <div><button type="button" disabled={!ready || pending}
        onClick={recheck}>Проверить ещё раз</button></div>}
      <div><button type="button" className="primary" disabled={!ready || pending || !preview || unresolved.length > 0}
        onClick={apply}>Применить команду</button></div>
      {!compact && <details><summary>Настроить версию пресета</summary>
        <form className="graph-form" onSubmit={rename}>
          <label>Имя пресета <input value={name} onChange={(event) => setName(event.target.value)} required maxLength={200} /></label>
          <div><button type="submit" disabled={!ready || pending || name.trim() === selected.name}>Сохранить имя</button></div>
        </form>
        <form className="graph-form" onSubmit={readVersion}>
          <label>Номер версии <input type="number" min={1} max={selected.version} required value={versionInput}
            onChange={(event) => setVersionInput(event.target.value)} /></label>
          <div><button type="submit" disabled={!ready || pending}>Открыть версию</button></div>
        </form>
        <form className="graph-form" onSubmit={saveVersion}>
          <label>Конфигурация графа JSON · версия {loaded.version}
            <textarea className="preset-config-editor" rows={12} value={draft} required spellCheck={false}
              onChange={(event) => setDraft(event.target.value)} />
          </label>
          <div><button type="submit" disabled={!ready || pending}>Сохранить новой версией</button></div>
        </form>
      </details>}
    </>}
    {!compact && <details><summary>Создать пресет</summary>
      <form className="surface graph-form" onSubmit={create}>
        <label>Имя нового пресета <input required maxLength={200} value={newName} onChange={(event) => setNewName(event.target.value)} /></label>
        <label>Основа <select value={source} onChange={(event) => setSource(event.target.value as Source)}>
          <option value="empty">Пустой граф</option>
          <option value="copy" disabled={!selected}>Открытая версия пресета</option>
          <option value="project">Текущий граф проекта</option>
        </select></label>
        <div><button type="submit" disabled={!ready || pending || (source === 'copy' && !selected)}>Создать пресет</button></div>
      </form>
    </details>}
    {error && <p className="notice error" role="alert">{error}</p>}
    {status && <p className="notice" role="status">{status}</p>}
  </section>;
}
