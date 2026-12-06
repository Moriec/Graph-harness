import { presetDisplayName } from './preset-name';
import { PresetGraphPreview } from './preset-graph-preview';
import { useEffect, useRef, useState } from 'react';
import type { FormEvent } from 'react';
import { errorMessage } from './llm';
import type { CreatePreset, KernelGraph, KernelPreset, PresetPreview, ProjectResource } from './project-api';

interface PresetSelectorProps {
  loadPresets: () => Promise<KernelPreset[]>;
  createPreset: (body: CreatePreset) => Promise<KernelPreset>;
  project: ProjectResource;
  ready: boolean;
  onApplied: (graph: KernelGraph) => void;
}

export function ProjectPresetSelector({ loadPresets, createPreset, project, ready, onApplied }: PresetSelectorProps) {
  const [list, setList] = useState<KernelPreset[]>([]);
  const [selected, setSelected] = useState('');
  const [preview, setPreview] = useState<PresetPreview>();
  const [pending, setPending] = useState(false);
  const [error, setError] = useState('');
  const commandId = useRef<string | null>(null);
  const copyCommand = useRef<{ id: string; content: string } | null>(null);
  const preset = list.find((entry) => entry.id === selected);

  useEffect(() => {
    if (!ready) return;
    let active = true;
    void loadPresets().then(
      (presets) => { if (active) setList(presets); },
      (failure: unknown) => { if (active) setError(errorMessage(failure, 'Не удалось прочитать пресеты.')); },
    );
    return () => { active = false; };
  }, [loadPresets, ready]);

  async function loadPreview() {
    if (!preset || pending || !ready) return;
    setError('');
    setPending(true);
    try {
      setPreview(await project.previewPreset({ presetId: preset.id, version: preset.version }));
      commandId.current = null;
    } catch (failure) {
      setError(errorMessage(failure, 'Не удалось прочитать изменения.'));
    } finally {
      setPending(false);
    }
  }

  async function apply() {
    if (!preset || !preview || preview.unresolved.length || pending || !ready) return;
    setError('');
    setPending(true);
    commandId.current ??= crypto.randomUUID();
    try {
      const current = await project.applyPreset({
        commandId: commandId.current, selection: { presetId: preset.id, version: preset.version },
        expectedRevision: preview.before.revision, confirmed: true,
      });
      setPreview(undefined);
      setSelected('');
      commandId.current = null;
      onApplied(current);
    } catch (failure) {
      setError(errorMessage(failure, 'Не удалось применить пресет.'));
    } finally {
      setPending(false);
    }
  }

  async function copyWithReplacements(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!preset || !preview || pending || !ready) return;
    const form = new FormData(event.currentTarget);
    const name = String(form.get('name') ?? '').trim();
    if (!name) return;
    const replacements = preview.unresolved.map((issue, index) => ({
      ...issue, value: String(form.get(`replacement-${index}`) ?? '').trim(),
    }));
    const configuration = {
      ...preset.configuration,
      agents: preset.configuration.agents.map((agent) => {
        const refer = replacements.filter((issue) => issue.agentId === agent.id);
        const connection = refer.find((ref) => ref.type === 'connection');
        function replace(refs: string[] | undefined, type: 'skill' | 'mcp') {
          return refs?.map((key) => refer.find((ref) => ref.type === type && ref.key === key)?.value ?? key)
            .filter(Boolean);
        }
        return {
          ...agent,
          route: connection && agent.route
            ? connection.value ? { ...agent.route, connectionId: connection.value } : undefined
            : agent.route,
          skillRefs: replace(agent.skillRefs, 'skill'),
          mcpRefs: replace(agent.mcpRefs, 'mcp'),
        };
      }),
    };
    const content = JSON.stringify({ name, configuration });
    if (copyCommand.current?.content !== content) copyCommand.current = { id: crypto.randomUUID(), content };
    setError('');
    setPending(true);
    try {
      const copy = await createPreset({ commandId: copyCommand.current.id, name, configuration });
      setList((current) => current.some(({ id }) => id === copy.id) ? current : [...current, copy]);
      setSelected(copy.id);
      setPreview(undefined);
      const next = await project.previewPreset({ presetId: copy.id, version: copy.version });
      setPreview(next);
      commandId.current = null;
      copyCommand.current = null;
    } catch (failure) {
      setError(errorMessage(failure, 'Не удалось сохранить копию пресета.'));
    } finally {
      setPending(false);
    }
  }

  return <section className="surface graph-form" aria-label="Пресет проекта">
    <label>Пресет <select value={selected} disabled={pending} onChange={(event) => {
      setSelected(event.target.value);
      setPreview(undefined);
      setError('');
    }}>
      <option value="">Выберите пресет</option>
      {list.map((entry) => <option key={entry.id} value={entry.id}>{presetDisplayName(entry.name, entry.id, list)} · версия {entry.version}</option>)}
    </select></label>
    {preset && <PresetGraphPreview graph={preview?.after ?? preset.configuration} />}
    <div className="project-toolbar">
      <button type="button" disabled={!ready || !preset || pending} onClick={() => void loadPreview()}>Предпросмотр</button>
      {preview && <button className="primary" type="button" disabled={!ready || pending || Boolean(preview.unresolved.length)}
        onClick={() => void apply()}>Применить пресет</button>}
    </div>
    {preview && <>
      <p>Вершины {preview.before.agents.length} → {preview.after.agents.length}, связи {preview.before.links.length} → {preview.after.links.length}</p>
      {preview.unresolved.length > 0 && <form className="graph-form" key={preset?.id} onSubmit={(event) => void copyWithReplacements(event)}>
        <p className="notice warning">Эти ссылки недоступны на текущем хосте. Укажите замену в копии пресета. Пустое поле убирает ссылку из копии.</p>
        <label>Имя копии <input name="name" required maxLength={200} defaultValue={`${preset?.name ?? ''} · копия`} /></label>
        {preview.unresolved.map((issue, index) => <label key={`${issue.agentId}:${issue.type}:${issue.key}`}>
          {preview.after.agents.find(({ id }) => id === issue.agentId)?.name ?? issue.agentId} · {issue.type} · {issue.key}
          <input name={`replacement-${index}`} aria-label={`Замена ${issue.key}`} />
        </label>)}
        <button type="submit" disabled={!ready || pending}>Подготовить копию с заменами</button>
      </form>}
    </>}
    {error && <p className="notice error" role="alert">{error}</p>}
  </section>;
}
