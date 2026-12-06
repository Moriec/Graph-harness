import { useEffect, useId, useRef, useState } from 'react';
import type { FormEvent } from 'react';
import { errorMessage } from './llm';
import type { KernelMessage, ProjectResource } from './project-api';
import type { MemoryFilter, MemoryHit, MemoryProposal, MemorySource } from './project-owner-api';

type Mode = 'query' | 'id' | 'taskId';

const names: Record<string, string> = { finding: 'Находка', artifact: 'Артефакт', decision: 'Решение' };

type MemoryProps = {
  project: ProjectResource;
  sessionId: string;
  ready: boolean;
};

const searchModes = {
  query: { title: 'Найти по смыслу', label: 'Вопрос или описание', hint: 'Опишите своими словами, что хотите вспомнить.', placeholder: 'Как мы решили хранить настройки?' },
  id: { title: 'Открыть конкретную запись', label: 'ID записи памяти', hint: 'Скопируйте ID из подтверждённой записи, чтобы открыть её снова.', placeholder: 'Вставьте полный ID записи' },
  taskId: { title: 'Найти записи по задаче', label: 'ID задачи', hint: 'Укажите ID задачи с доски проекта, чтобы увидеть связанные с ней записи.', placeholder: 'Вставьте полный ID задачи' },
};

function memoryError(failure: unknown, fallback: string) {
  const message = errorMessage(failure, fallback);
  if (message.includes('Memory embedding gateway is not configured')) return 'Шлюз эмбеддингов не настроен. Проверьте конфигурацию службы.';
  if (/embedding gateway/i.test(message)) return 'Шлюз эмбеддингов недоступен. Повторите попытку позже.';
  return message;
}

function MemoryProposals({ project, sessionId, ready }: MemoryProps) {
  const [revision, setRevision] = useState(0);
  const [reading, setReading] = useState(true);
  const [proposals, setProposals] = useState<MemoryProposal[]>();
  const [sources, setSources] = useState(new Map<string, KernelMessage>());
  const [readError, setReadError] = useState('');
  const [decisionError, setDecisionError] = useState('');
  const [saving, setSaving] = useState('');
  const inFlight = useRef(false);
  const [saved, setSaved] = useState<MemoryHit['finding']>();

  useEffect(() => {
    if (!ready) return;
    let active = true;
    async function read() {
      setReading(true);
      setReadError('');
      try {
        const pending = await project.memoryProposals(sessionId);
        if (!active) return;
        setProposals(pending);
        setSources(new Map());
        if (pending.length) {
          const messages = await project.messages(sessionId);
          if (active) setSources(new Map(messages.map(message => [message.id, message])));
        }
      } catch (failure) {
        if (active) setReadError(errorMessage(failure, 'Не удалось прочитать предложения или их источники.'));
      } finally {
        if (active) setReading(false);
      }
    }
    void read();
    return () => { active = false; };
  }, [project, sessionId, ready, revision]);

  async function confirm(proposal: MemoryProposal) {
    if (!ready || reading || readError || inFlight.current || !sources.get(proposal.messageId)?.text) return;
    inFlight.current = true;
    setSaving(proposal.id);
    setSaved(undefined);
    setDecisionError('');
    try {
      const finding = await project.confirmMemoryProposal(sessionId, proposal.id);
      setSaved(finding);
      setProposals(current => current?.filter(entry => entry.id !== finding.id));
      setRevision(value => value + 1);
    } catch (failure) {
      setDecisionError(memoryError(failure, 'Не удалось подтвердить запись.'));
    } finally {
      inFlight.current = false;
      setSaving('');
    }
  }

  return <section className="memory-workspace" aria-label="Предложения памяти">
    <div className="project-toolbar"><h3>Ожидают подтверждения</h3>
      <button type="button" disabled={!ready || reading || Boolean(saving)}
        onClick={() => { setDecisionError(''); setRevision(value => value + 1); }}>Обновить список</button>
    </div>
    {ready && reading && <p role="status">Загружаю предложения и исходные сообщения…</p>}
    {readError && <p className="notice error" role="alert">{readError}</p>}
    {!reading && !readError && proposals?.length === 0 && <p>В этом разговоре нет предложений на подтверждение.</p>}
    {proposals?.map(proposal => {
      const source = sources.get(proposal.messageId);
      return <article className="surface" key={proposal.id}>
        <h4>{names[proposal.kind] ?? proposal.kind}</h4>
        <p className="reply-text">{proposal.text}</p>
        {proposal.taskId && <p className="field-note">Задача {proposal.taskId}</p>}
        <strong>Исходное сообщение</strong>
        <p className="field-note">Сообщение {proposal.messageId}</p>
        {source?.text ? <p className="reply-text">{source.text}</p> : !reading && <p>Текст источника недоступен.</p>}
        <button type="button" disabled={!ready || !source?.text || reading || Boolean(readError) || Boolean(saving)}
          onClick={() => void confirm(proposal)}>
          {saving === proposal.id ? 'Сохраняю…' : 'Подтвердить запись'}
        </button>
      </article>;
    })}
    {decisionError && <p className="notice error" role="alert">{decisionError}</p>}
    {saved && <p role="status">Сохранено в памяти. {saved.text} · ID записи {saved.id}</p>}
  </section>;
}

export function ProjectMemory({ project, sessionId, ready }: MemoryProps) {
  const searchHint = useId();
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
      setError(memoryError(failure, 'Не удалось прочитать память.'));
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

  return <section className="memory-workspace" aria-label="Память проекта">
    <p className="field-note">Текущий разговор · {sessionId}</p>
    <MemoryProposals project={project} sessionId={sessionId} ready={ready} />
    <h3>Подтверждённая память</h3>
    <form className="graph-form" onSubmit={(event) => void search(event)}>
      <label>Как искать <select value={mode} disabled={pending} onChange={(event) => {
        const value = event.target.value;
        setMode(value === 'id' || value === 'taskId' ? value : 'query');
        setText('');
        setHits(null);
        setSource(undefined);
        setError('');
        setSourceError('');
      }}>
        {Object.entries(searchModes).map(([key, mode]) => <option value={key} key={key}>{mode.title}</option>)}
      </select></label>
      <label>{searchModes[mode].label}
        <input value={text} name="memory-query" required maxLength={mode === 'query' ? 1000 : 200}
          placeholder={searchModes[mode].placeholder} aria-describedby={searchHint}
          onChange={(event) => setText(event.target.value)} />
      </label>
      <p className="field-note" id={searchHint}>{searchModes[mode].hint}</p>
      <button type="submit" disabled={!ready || pending || !text.trim()}>{pending ? 'Поиск…' : 'Найти'}</button>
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
