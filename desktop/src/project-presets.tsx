import { presetDisplayName } from './preset-name';
import { PresetGraphPreview } from './preset-graph-preview';
import { useEffect, useRef, useState } from 'react';
import type { FormEvent } from 'react';
import { errorMessage } from './llm';
import type { CreatePreset, KernelGraph, KernelPreset, PresetConfiguration, PresetPreview, ProjectApi, ProjectResource } from './project-api';

interface Props {
  service: ProjectApi;
  project: ProjectResource;
  projectId: string;
  ready: boolean;
  onApplied: (graph: KernelGraph) => void;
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

function graphSettings(graph: KernelGraph) {
  return JSON.stringify({
    entryAgentId: graph.entryAgentId,
    agents: graph.agents.map((agent) => ({
      id: agent.id, name: agent.name, description: agent.description, instructions: agent.instructions,
      route: agent.route && {
        connectionId: agent.route.connectionId, model: agent.route.model, effort: agent.route.effort,
      },
      permissions: agent.permissions, skillRefs: agent.skillRefs, mcpRefs: agent.mcpRefs,
      fileRoots: agent.fileRoots, taskLimit: agent.taskLimit,
    })),
    links: graph.links.map(({ fromAgentId, toAgentId, permissions }) => ({ fromAgentId, toAgentId, permissions })),
    rules: graph.rules,
  }, null, 2);
}

export function ProjectPresets({ service, project, projectId, ready, onApplied }: Props) {
  const [presets, setPresets] = useState<KernelPreset[]>([]);
  const [selectedId, setSelectedId] = useState('');
  const [loadedGraph, setLoadedGraph] = useState<PresetConfiguration>();
  const [loadedVersion, setLoadedVersion] = useState(0);
  const [versionInput, setVersionInput] = useState('');
  const [name, setName] = useState('');
  const [draft, setDraft] = useState('');
  const [newName, setNewName] = useState('');
  const [source, setSource] = useState<Source>('empty');
  const [preview, setPreview] = useState<PresetPreview>();
  const [pending, setPending] = useState(false);
  const [error, setError] = useState('');
  const [status, setStatus] = useState('');
  const createRequest = useRef<{ key: string; id: string } | null>(null);
  const applyRequest = useRef<string | null>(null);
  const selected = presets.find((preset) => preset.id === selectedId);

  useEffect(() => {
    if (!ready) return;
    let active = true;
    void service.presets().then(
      (items) => { if (active) setPresets(items); },
      (failure: unknown) => { if (active) setError(errorMessage(failure, 'Не удалось прочитать библиотеку.')); },
    );
    return () => { active = false; };
  }, [ready, service]);

  function load(preset: KernelPreset) {
    setSelectedId(preset.id);
    setLoadedGraph(preset.configuration);
    setLoadedVersion(preset.version);
    setVersionInput(String(preset.version));
    setName(preset.name);
    setDraft(JSON.stringify(preset.configuration, null, 2));
    setPreview(undefined);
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
      if (source === 'copy' && selected) payload.sourcePreset = { presetId: selected.id, version: loadedVersion };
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

  function loadPreview() {
    if (!selected) return;
    void action(async () => {
      setPreview(await project.previewPreset({ presetId: selected.id, version: loadedVersion }));
      applyRequest.current = null;
    }, 'Не удалось прочитать изменения графа.');
  }

  function apply() {
    if (!selected || !preview || preview.unresolved.length) return;
    void action(async () => {
      applyRequest.current ??= crypto.randomUUID();
      const updated = await project.applyPreset({
        commandId: applyRequest.current,
        selection: { presetId: selected.id, version: loadedVersion },
        expectedRevision: preview.before.revision,
        confirmed: true,
      });
      setPreview(undefined);
      applyRequest.current = null;
      setStatus('Версия применена к графу проекта.');
      onApplied(updated);
    }, 'Не удалось применить версию.');
  }

  return <section className="graph-form" aria-label="Библиотека пресетов">
    <h3>Библиотека пресетов</h3>
    <label>Пресет из библиотеки <select value={selectedId} disabled={pending} onChange={(event) => {
      const choice = presets.find((preset) => preset.id === event.target.value);
      if (choice) load(choice);
      else {
        setSelectedId('');
        setPreview(undefined);
      }
    }}>
      <option value="">Выберите пресет</option>
      {presets.map((preset) => <option key={preset.id} value={preset.id}>
        {presetDisplayName(preset.name, preset.id, presets)} · версия {preset.version}
      </option>)}
    </select></label>
    {selected && <>
      {loadedGraph && <PresetGraphPreview graph={preview?.after ?? loadedGraph} />}
      <div>
        <button type="button" disabled={!ready || pending} onClick={loadPreview}>Предпросмотр применения версии {loadedVersion}</button>
      </div>
      {preview && <section className="surface graph-form" aria-label="Изменения графа">
        <p>Вершины {preview.before.agents.length} → {preview.after.agents.length}, связи {preview.before.links.length} → {preview.after.links.length}</p>
        <details>
          <summary>Настройки графа до и после</summary>
          <div className="comparison-columns">
            <pre className="preset-config-diff" aria-label="Настройки до применения">{graphSettings(preview.before)}</pre>
            <pre className="preset-config-diff" aria-label="Настройки после применения">{graphSettings(preview.after)}</pre>
          </div>
        </details>
        {!!preview.unresolved.length && <ul className="notice warning">
          {preview.unresolved.map((issue) => <li key={JSON.stringify(issue)}>Недоступно · {issue.type} · {issue.key}</li>)}
        </ul>}
        <div><button type="button" className="primary" disabled={!ready || pending || !!preview.unresolved.length}
          onClick={apply}>Применить к проекту</button></div>
      </section>}
      <details><summary>Настроить версию пресета</summary>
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
          <label>Конфигурация графа JSON · версия {loadedVersion}
            <textarea className="preset-config-editor" rows={12} value={draft} required spellCheck={false}
              onChange={(event) => setDraft(event.target.value)} />
          </label>
          <div><button type="submit" disabled={!ready || pending}>Сохранить новой версией</button></div>
        </form>
      </details>
    </>}
    <details><summary>Создать пресет</summary>
      <form className="surface graph-form" onSubmit={create}>
        <label>Имя нового пресета <input required maxLength={200} value={newName} onChange={(event) => setNewName(event.target.value)} /></label>
        <label>Основа <select value={source} onChange={(event) => setSource(event.target.value as Source)}>
          <option value="empty">Пустой граф</option>
          <option value="copy" disabled={!selected}>Открытая версия пресета</option>
          <option value="project">Текущий граф проекта</option>
        </select></label>
        <div><button type="submit" disabled={!ready || pending || (source === 'copy' && !selected)}>Создать пресет</button></div>
      </form>
    </details>
    {error && <p className="notice error" role="alert">{error}</p>}
    {status && <p className="notice" role="status">{status}</p>}
  </section>;
}
