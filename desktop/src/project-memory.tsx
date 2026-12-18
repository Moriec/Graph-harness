import { AgentIcon } from './agent-icon';
import { Copy } from 'lucide-react';
import { useEffect, useId, useRef, useState } from 'react';
import { ReportApplication } from './report-application';
import { errorMessage } from './llm';
import type { KernelMessage, ProjectResource } from './project-api';
import type { MemoryHit, MemoryProposal } from './project-owner-api';

function CopyText({ text, label }: { text: string; label: string }) {
  const [status, setStatus] = useState('');
  return <button className="copy-text" type="button" aria-label={label} onClick={async () => {
    try { await navigator.clipboard.writeText(text); setStatus('Скопировано'); }
    catch { setStatus('Не удалось скопировать'); }
  }}><Copy size={15}/><span role="status">{status}</span></button>;
}

// Only fenced code is interpreted. HTML and URLs remain inert text.
function MessageBody({ text }: { text: string }) {
  const blocks = text.split(/(^```[^\n]*\n[\s\S]*?^```[ \t]*$)/gm);
  return <>{blocks.map((part, index) => {
    if (index % 2 === 0) return part && <p key={index}>{part}</p>;
    const language = part.slice(3, part.indexOf('\n')).trim();
    const source = part.slice(part.indexOf('\n') + 1, part.lastIndexOf('```'));
    return <div key={index} className="code-snippet"><header>{language || 'Код'}<CopyText text={source} label="Скопировать код"/></header><pre tabIndex={0} aria-label={language || 'Код'}><code>
      {source}
    </code></pre></div>;
  })}</>;
}

interface ConversationProps {
  project: ProjectResource;
  sessionId: string;
  ready: boolean;
}

export function ConversationMessages({ project, sessionId, ready, cursor, turnRefresh, messages, agentName, reportRunId, reportCursor }: ConversationProps & {
  cursor: string;
  turnRefresh: number;
  messages: KernelMessage[];
  agentName: string;
  reportRunId?: string;
  reportCursor?: string;
}) {
  const [proposals, setProposals] = useState<MemoryProposal[]>([]);
  const [revision, refresh] = useState(0);
  const [busy, setBusy] = useState(false);
  const [loadError, setLoadError] = useState('');
  const [result, setResult] = useState('');
  const [error, setError] = useState('');
  useEffect(() => {
    if (!ready) return;
    let active = true;
    void project.memoryProposals(sessionId).then(
      pending => { if (active) { setProposals(pending); setLoadError(''); } },
      failure => { if (active) setLoadError(errorMessage(failure, 'Не удалось прочитать предложения памяти.')); },
    );
    return () => { active = false; };
  }, [project, sessionId, ready, cursor, turnRefresh, revision]);

  async function decide(proposal: MemoryProposal, accept: boolean) {
    if (!ready || busy) return;
    setBusy(true);
    setError('');
    setResult('');
    try {
      if (!accept) {
        await project.skipMemoryProposal(sessionId, proposal.id);
        setResult('Предложение пропущено.');
      } else if (proposal.targetFindingId) {
        await project.forgetMemoryProposal(sessionId, proposal.id);
        setResult('Запись удалена из памяти.');
      } else {
        await project.confirmMemoryProposal(sessionId, proposal.id);
        setResult('Запись сохранена в памяти.');
      }
      setProposals(current => current.filter(item => item.id !== proposal.id));
      refresh(value => value + 1);
    } catch (failure) {
      const message = errorMessage(failure, 'Не удалось применить решение.');
      if (message.includes('Memory embedding gateway is not configured')) {
        setError('Шлюз эмбеддингов не настроен. Проверьте конфигурацию службы.');
      } else {
        setError(/embedding gateway/i.test(message) ? 'Шлюз эмбеддингов недоступен. Повторите попытку позже.' : message);
      }
    } finally {
      setBusy(false);
    }
  }

  return <>
    <ul className="conversation-messages">{messages.map(message => <li key={message.id} data-role={message.role} data-message={message.id}>
      <strong>{(message.role === 'assistant' || message.role === 'delegation_report') && <AgentIcon name={agentName}/> }{{user:'Вы',assistant:agentName,delegation_report:agentName,tool:'Инструмент',system:'Система'}[message.role] ?? message.role}</strong>
      <MessageBody text={message.text} />
      {message.role === 'assistant' && <CopyText text={message.text} label="Скопировать ответ"/>}
      {message.role === 'delegation_report' && reportRunId && <>
        <a href={`#delegation-${reportRunId}`}>Открыть ход поручения</a>
        <ReportApplication key={reportRunId} project={project} runId={reportRunId} ready={ready} cursor={reportCursor} />
      </>}
      {proposals.filter(item => item.messageId === message.id).map(proposal => <section key={proposal.id} className="inline-memory" aria-label="Предложение памяти">
        <h4>{proposal.targetFindingId ? 'Забыть эту запись?' : 'Сохранить в памяти?'}</h4>
        <p>{proposal.text}</p>
        <div className="actions">
          <button type="button" className={proposal.targetFindingId ? 'danger' : undefined} disabled={!ready || busy}
            onClick={() => void decide(proposal, true)}>{proposal.targetFindingId ? 'Забыть запись' : 'Сохранить в памяти'}</button>
          <button type="button" disabled={!ready || busy} onClick={() => void decide(proposal, false)}>Пропустить</button>
        </div>
      </section>)}
    </li>)}</ul>
    {loadError && <p className="notice error" role="alert">{loadError} <button type="button" disabled={!ready} onClick={() => refresh(value => value + 1)}>Повторить</button></p>}
    {error && <p className="notice error" role="alert">{error}</p>}
    {result && <p role="status">{result}</p>}
  </>;
}

export function DeleteConversation({ project, sessionId, ready, title, onCancel, onDeleted }: ConversationProps & {
  title: string;
  onCancel: () => void;
  onDeleted: (deleted: string, personalSessionId: string) => void;
}) {
  const dialog = useRef<HTMLDialogElement>(null);
  const heading = useId();
  const [saved, setSaved] = useState<MemoryHit['finding'][]>();
  const [forget, setForget] = useState<string[]>([]);
  const [busy, setBusy] = useState(false);
  const [loadError, setLoadError] = useState('');
  const [error, setError] = useState('');
  const [revision, refresh] = useState(0);
  const command = useRef<string | null>(null);

  useEffect(() => {
    const element = dialog.current!;
    element.showModal();
    return () => element.close();
  }, []);
  useEffect(() => {
    let active = true;
    setLoadError('');
    void project.savedConversationMemory(sessionId).then(
      items => { if (active) setSaved(items); },
      failure => { if (active) setLoadError(errorMessage(failure, 'Не удалось загрузить сохранённые записи.')); },
    );
    return () => { active = false; };
  }, [project, sessionId, revision]);

  async function remove() {
    if (!ready || !saved || busy) return;
    setBusy(true);
    setError('');
    command.current ??= crypto.randomUUID();
    try {
      const result = await project.deletePersonalSession(sessionId, command.current, forget);
      onDeleted(result.deletedSessionId, result.personalSessionId);
    } catch (failure) {
      setError(errorMessage(failure, 'Не удалось удалить разговор.'));
      setBusy(false);
    }
  }

  return <dialog ref={dialog} className="delete-conversation" aria-labelledby={heading} onCancel={event => {
    event.preventDefault();
    if (!busy) onCancel();
  }}>
    <h3 id={heading}>Удалить разговор «{title}»?</h3>
    <p>История сообщений будет удалена. Восстановить её нельзя.</p>
    {saved === undefined && !loadError && <p role="status">Загружаю записи памяти…</p>}
    {loadError && <p className="notice error" role="alert">{loadError} <button type="button" onClick={() => refresh(value => value + 1)}>Повторить</button></p>}
    {saved?.length === 0 && <p>В этом разговоре нет сохранённых записей.</p>}
    {saved && saved.length > 0 && <fieldset disabled={busy}>
      <legend>Какие записи забыть вместе с разговором?</legend>
      <p className="field-note">Остальные записи останутся доступны для поиска в разговорах.</p>
      {saved.map(item => <label key={item.id}><input type="checkbox" checked={forget.includes(item.id)} onChange={event => {
        command.current = null;
        setForget(event.target.checked ? [...forget, item.id] : forget.filter(id => id !== item.id));
      }} />{item.text}</label>)}
    </fieldset>}
    {error && <p className="notice error" role="alert">{error}</p>}
    <div className="actions">
      <button type="button" autoFocus disabled={busy} onClick={onCancel}>Отмена</button>
      <button type="button" className="danger" disabled={!ready || !saved || busy} onClick={() => void remove()}>
        {busy ? 'Удаляю…' : 'Удалить разговор'}
      </button>
    </div>
  </dialog>;
}
