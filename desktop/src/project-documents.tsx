import { useEffect, useRef, useState } from 'react';
import { errorMessage } from './llm';
import type { ProjectResource } from './project-api';
import type { DocumentCatalog, DocumentVersion } from './project-document-api';

const limit = 24_000;
const validName = /^[a-z0-9][a-z0-9-]{0,63}$/;
const newSkill = '+';
const refreshEvent = 'graph-harness-project-documents';

function useCatalog(project: ProjectResource, ready: boolean) {
  const [catalog, setCatalog] = useState<DocumentCatalog>();
  const [error, setError] = useState('');
  const [reload, setReload] = useState(0);
  useEffect(() => {
    let current = true;
    setCatalog(undefined);
    setError('');
    if (!ready) return;
    void project.documents().then(value => {
      if (current) setCatalog(value);
    }).catch(failure => {
      if (current) setError(errorMessage(failure, 'Не удалось загрузить список навыков.'));
    });
    function refreshed(event: Event) {
      if ((event as CustomEvent).detail === project) setReload(count => count + 1);
    }
    window.addEventListener(refreshEvent, refreshed);
    return () => { current = false; window.removeEventListener(refreshEvent, refreshed); };
  }, [project, ready, reload]);
  return { catalog, error, reload: () => setReload(count => count + 1) };
}

export function ProjectSkillFields({ project, selected, disabled = false }: {
  project: ProjectResource; selected: string[]; disabled?: boolean;
}) {
  const { catalog, error, reload } = useCatalog(project, true);
  const names = [...new Set([...(catalog?.skills ?? []), ...selected])];
  return <fieldset disabled={disabled}>
    <legend>Навыки проекта</legend>
    {catalog && <input type="hidden" name="skillRefsLoaded" value="1" />}
    {error && <p className="notice error" role="alert">{error} <button type="button" onClick={reload}>Повторить</button></p>}
    {!catalog && !error && <p className="field-note">Загрузка навыков…</p>}
    {catalog && !names.length && <p className="field-note">Добавьте первый навык в разделе «Инструменты → Навыки и инструкции».</p>}
    {names.map(name => <label className="checkbox" key={name}>
      <input type="checkbox" name="skillRefs" value={name} defaultChecked={selected.includes(name)} />
      {name}{catalog && !catalog.skills.includes(name) ? ' · файл отсутствует' : ''}
    </label>)}
  </fieldset>;
}

export function ProjectDocuments({ project, ready }: { project: ProjectResource; ready: boolean }) {
  const { catalog, error: catalogError, reload } = useCatalog(project, ready);
  const [target, setTarget] = useState('');
  const [version, setVersion] = useState<DocumentVersion>();
  const [text, setText] = useState('');
  const [name, setName] = useState('');
  const [description, setDescription] = useState('');
  const [imported, setImported] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const editing = useRef(false);
  const creating = target === newSkill;
  useEffect(() => {
    let current = true;
    if (editing.current) return;
    setVersion(undefined);
    setError('');
    if (!catalog || !ready) return;
    if (target === newSkill) {
      setVersion({ revision: catalog.revision, branch: catalog.branch, content: null });
      return;
    }
    void project.document(target || null).then(value => {
      if (current && !editing.current) { setVersion(value); setText(value.content ?? ''); }
    }).catch(failure => {
      if (current) setError(errorMessage(failure, 'Не удалось открыть документ.'));
    });
    return () => { current = false; };
  }, [catalog, project, ready, target]);

  const dirty = Boolean(creating ? text || name || description : version && text !== (version.content ?? ''));
  function discardDraft() {
    return !dirty || window.confirm('Отбросить несохранённый черновик документа?');
  }

  function select(value: string) {
    if (!discardDraft()) return;
    clearDraft();
    setTarget(value);
  }

  function clearDraft() {
    editing.current = false;
    setVersion(undefined); setText(''); setName(''); setDescription('');
    setImported(false); setError(''); setNotice('');
  }

  async function importFile(file?: File) {
    if (!file) return;
    setError(''); setNotice(''); setBusy(true);
    try {
      if (file.size > limit) throw new Error('Файл превышает 24 000 байт.');
      const content = new TextDecoder('utf-8', { fatal: true }).decode(await file.arrayBuffer());
      editing.current = true;
      setText(content); setImported(true);
      if (creating) {
        const match = /^name:\s*["']?([a-z0-9][a-z0-9-]{0,63})["']?\s*$/m.exec(content);
        if (match) setName(match[1]);
      }
    } catch (failure) { setError(errorMessage(failure, 'Нужен файл Markdown в кодировке UTF-8.')); }
    finally { setBusy(false); }
  }

  const content = creating && !imported
    ? `---\nname: "${name}"\ndescription: ${JSON.stringify(description.trim())}\n---\n\n${text}`
    : text;
  const bytes = new TextEncoder().encode(content).length;
  const duplicate = creating && catalog?.skills.includes(name);
  const valid = version && text.trim() && bytes <= limit && (!creating || (
    validName.test(name) && !duplicate && (imported || description.trim())
  ));

  async function save() {
    if (!version || !valid || busy || !ready) return;
    setBusy(true); setError(''); setNotice('');
    const skill = creating ? name : target || null;
    try {
      const result = await project.saveDocument({ expectedRevision: version.revision, expectedBranch: version.branch, skill, content });
      editing.current = false;
      setTarget(skill ?? ''); setText(result.content ?? ''); setVersion(result);
      setNotice(`Сохранено в Git · ${result.revision.slice(0, 8)}`);
      window.dispatchEvent(new CustomEvent(refreshEvent, { detail: project }));
    } catch (failure) { setError(errorMessage(failure, 'Не удалось сохранить документ.')); }
    finally { setBusy(false); }
  }

  return <section className="surface" aria-label="Документы проекта">
    <h3>Документы проекта</h3>
    <p className="field-note">AGENTS.md и выбранные навыки приходят агенту при чтении файлов в разрешённой области. Сохранение создаёт отдельный Git-коммит для новых запусков.</p>
    <form className="graph-form" onSubmit={event => { event.preventDefault(); void save(); }}>
      <label>Документ <select value={target} disabled={!ready || !catalog || busy}
          onChange={event => select(event.target.value)}>
        <option value="">Инструкции проекта · AGENTS.md</option>
        {(catalog?.skills ?? []).map(skill => <option key={skill} value={skill}>{skill}</option>)}
        <option value={newSkill}>Новый навык…</option>
      </select></label>
      {creating && <label>Имя навыка <input value={name} required maxLength={64} pattern="[a-z0-9][a-z0-9\-]{0,63}"
        disabled={busy} onChange={event => { editing.current = true; setName(event.target.value); }} placeholder="review-code" /></label>}
      {duplicate && <p role="alert" className="notice">Этот навык уже есть. Выберите его в списке документов.</p>}
      {creating && !imported && <label>Описание навыка <input value={description} required disabled={busy}
        onChange={event => { editing.current = true; setDescription(event.target.value); }} /></label>}
      <label>Импорт Markdown <input key={target} type="file" accept=".md,text/markdown,text/plain"
        disabled={busy || !ready || !version} onChange={event => {
          const file = event.target.files?.[0]; event.target.value = ''; void importFile(file);
        }} /></label>
      <label>{creating && !imported ? 'Инструкция навыка' : 'Текст документа'}
        <textarea value={text} rows={10} required disabled={!version || busy || !ready}
          onChange={event => { editing.current = true; setText(event.target.value); setNotice(''); }} />
      </label>
      {bytes > limit && <p className="notice error">Документ превышает 24 000 байт.</p>}
      <div><button className="primary" disabled={!ready || busy || !valid}>{busy ? 'Обработка…' : 'Сохранить в Git'}</button></div>
    </form>
    {(error || catalogError) && <p role="alert" className="notice error">{error || catalogError}{' '}
      <button type="button" disabled={busy} onClick={() => {
        if (!discardDraft()) return;
        clearDraft();
        reload();
      }}>
        {dirty ? 'Отбросить черновик и открыть сохранённую версию' : 'Открыть сохранённую версию'}
      </button></p>}
    {notice && <p role="status">{notice}</p>}
  </section>;
}
