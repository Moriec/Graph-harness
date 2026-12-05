import { useState } from 'react';
import type { FormEvent } from 'react';
import { errorMessage } from './llm';
import type { ProjectResource } from './project-api';
import type { MemoryFilter, MemoryHit, MemorySource } from './project-owner-api';

type Mode = 'query' | 'id' | 'taskId';

const names: Record<string, string> = { finding: 'Находка', artifact: 'Артефакт', decision: 'Решение' };

export function ProjectMemory({ project, sessionId, ready }: {
  project: ProjectResource;
  sessionId: string;
  ready: boolean;
}) {
  const [mode, setMode] = useState<Mode>('query');
  const [text, setText] = useState('');
  const [hits, setHits] = useState<MemoryHit[] | null>(null);
  const [pending, setPending] = useState(false);
  const [error, setError] = useState('');
  const [sourceError, setSourceError] = useState('');
  const [source, setSource] = useState<MemorySource>();
  const [loadingSource, setLoadingSource] = useState(false);

  async function search(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const value = text.trim();
    if (!ready || pending || !value) return;
    const filter: MemoryFilter = mode === 'query' ? { query: value } : mode === 'id' ? { id: value } : { taskId: value };
    setPending(true);
    setError('');
    setSourceError('');
    setSource(undefined);
    try {
      setHits(await project.searchMemory(sessionId, filter));
    } catch (failure) {
      setHits(null);
      setError(errorMessage(failure, 'Не удалось прочитать память.'));
    } finally {
      setPending(false);
    }
  }

  async function showSource(findingId: string) {
    if (!ready || loadingSource) return;
    setLoadingSource(true);
    setSourceError('');
    setSource(undefined);
    try {
      setSource(await project.memorySource(sessionId, findingId));
    } catch (failure) {
      setSourceError(errorMessage(failure, 'Не удалось открыть источник.'));
    } finally {
      setLoadingSource(false);
    }
  }

  return <section className="memory-workspace" aria-label="Подтверждённая память">
    <h3>Подтверждённая память</h3>
    <p className="field-note">Сессия поиска {sessionId}</p>
    <form className="graph-form" onSubmit={(event) => void search(event)}>
      <label>Режим поиска <select value={mode} disabled={pending} onChange={(event) => {
        const value = event.target.value;
        setMode(value === 'id' || value === 'taskId' ? value : 'query');
        setHits(null);
        setSource(undefined);
        setError('');
        setSourceError('');
      }}>
        <option value="query">По смыслу</option>
        <option value="id">По ID находки</option>
        <option value="taskId">По ID задачи</option>
      </select></label>
      <label>{mode === 'query' ? 'Запрос' : mode === 'id' ? 'ID находки' : 'ID задачи'}
        <input value={text} name="memory-query" required maxLength={mode === 'query' ? 1000 : 200}
          onChange={(event) => setText(event.target.value)} />
      </label>
      <button type="submit" disabled={!ready || pending}>{pending ? 'Поиск…' : 'Найти'}</button>
    </form>
    {error && <p className="notice error" role="alert">{error}</p>}
    {hits?.length === 0 && <p>В этой области нет совпадений.</p>}
    {hits && <ul>
      {hits.map(({ finding }) => <li className="surface" key={finding.id}>
        <strong>{names[finding.kind] ?? finding.kind}</strong>
        <p>{finding.text}</p>
        <p className="field-note">ID {finding.id}{finding.taskId ? ` · задача ${finding.taskId}` : ''}</p>
        <button type="button" className="link-button" disabled={!ready || loadingSource}
          onClick={() => void showSource(finding.id)}>Источник {finding.sourceMessageId}</button>
      </li>)}
    </ul>}
    {sourceError && <p className="notice error" role="alert">{sourceError}</p>}
    {source && <article className="surface" aria-label="Исходное сообщение">
      <h4>Исходное сообщение</h4>
      <p className="field-note">Сессия {source.sessionId} · сообщение {source.message.id}</p>
      <p>{source.message.text}</p>
    </article>}
  </section>;
}
