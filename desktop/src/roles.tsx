import { useEffect, useState } from 'react';
import type { FormEvent } from 'react';
import { connectionName, errorMessage } from './llm';
import type { Connection, LlmOperations, Model, Reply, Role, Settings } from './llm';

interface RolesPageProps {
  api: LlmOperations;
  settings: Settings;
  onSave: (role: Role) => void;
  onDelete: (id: string) => void;
  onOpenConnections: () => void;
}

export function RolesPage({ api, settings, onSave, onDelete, onOpenConnections }: RolesPageProps) {
  const [selectedId, setSelectedId] = useState<string | null>(null);
  const [draftRole, setDraftRole] = useState<Role | null>(null);
  const role = draftRole ?? settings.roles.find((item) => item.id === selectedId) ?? settings.roles[0];
  const hasConnectedProfile = settings.connections.some((connection) => connection.connected);

  function createRole() {
    if (draftRole) return;
    setDraftRole({ id: crypto.randomUUID(), name: '', connectionId: null, model: null });
  }

  return (
    <div className="roles-layout">
      <section className="surface role-list" aria-label="Список агентов">
        <button type="button" className="primary" onClick={createRole} disabled={draftRole !== null}>Создать агента</button>
        {settings.roles.length ? (
          <ul>
            {settings.roles.map((item) => (
              <li key={item.id}>
                <button type="button" className="role-button" aria-label={item.name} aria-pressed={item.id === role?.id}
                  onClick={() => { setDraftRole(null); setSelectedId(item.id); }}>
                  <strong>{item.name}</strong>
                  <small>{item.model || 'Без модели'}</small>
                </button>
              </li>
            ))}
          </ul>
        ) : <p className="surface-description">Агентов пока нет.</p>}
      </section>
      {role ? (
        <RoleCard key={role.id} api={api} role={role} isNew={draftRole !== null} connections={settings.connections}
          onSave={(saved) => { onSave(saved); setDraftRole(null); setSelectedId(saved.id); }}
          onDelete={() => { onDelete(role.id); setSelectedId(null); }}
          onCancel={() => setDraftRole(null)}
          onOpenConnections={onOpenConnections} />
      ) : (
        <section className="surface empty-role">
          <h2>Добавьте первого агента</h2>
          <p className="surface-description">{hasConnectedProfile
            ? 'В карточке агента можно выбрать модель и отправить пробный запрос.'
            : 'Для запросов агента подключите ChatGPT Plus или добавьте API-ключ OpenAI.'}</p>
          {!hasConnectedProfile ? <button type="button" onClick={onOpenConnections}>Открыть подключения</button> : null}
        </section>
      )}
    </div>
  );
}

interface CatalogKey {
  connectionId: string;
  attempt: number;
}

type Catalog = CatalogKey & (
  | { state: 'ready'; models: Model[] }
  | { state: 'error'; message: string }
);

function useCatalog(api: LlmOperations, connectionId: string | null) {
  const [attempt, setAttempt] = useState(0);
  const [catalog, setCatalog] = useState<Catalog | null>(null);

  useEffect(() => {
    if (!connectionId) return;
    const key = { connectionId, attempt };
    let canceled = false;
    void api.listLlmModels(connectionId).then(
      (models) => { if (!canceled) setCatalog({ ...key, state: 'ready', models }); },
      (cause: unknown) => {
        if (!canceled) setCatalog({ ...key, state: 'error', message: errorMessage(cause, 'Не удалось загрузить модели.') });
      },
    );
    return () => { canceled = true; };
  }, [api, connectionId, attempt]);

  return {
    catalog: catalog?.connectionId === connectionId && catalog.attempt === attempt ? catalog : null,
    reload: () => setAttempt((previous) => previous + 1),
  };
}

interface RoleCardProps {
  api: LlmOperations;
  role: Role;
  isNew: boolean;
  connections: Connection[];
  onSave: (role: Role) => void;
  onDelete: () => void;
  onCancel: () => void;
  onOpenConnections: () => void;
}

type Operation = 'save' | 'delete' | 'prompt' | 'function';

function RoleCard({ api, role, isNew, connections, onSave, onDelete, onCancel, onOpenConnections }: RoleCardProps) {
  const [draft, setDraft] = useState(role);
  const [operation, setOperation] = useState<Operation | null>(null);
  const [formError, setFormError] = useState('');
  const [saved, setSaved] = useState(false);
  const [prompt, setPrompt] = useState('');
  const [testError, setTestError] = useState('');
  const [result, setResult] = useState<{ reply: Reply; kind: 'prompt' | 'function' } | null>(null);
  const connected = connections.filter((connection) => connection.connected);
  const choice = connected.find((connection) => connection.id === draft.connectionId);
  const savedConnection = connected.find((connection) => connection.id === role.connectionId);
  const { catalog, reload } = useCatalog(api, choice?.id ?? null);
  const models = catalog?.state === 'ready' ? catalog.models : [];
  const modelAvailable = models.some((model) => model.id === draft.model);
  const catalogLoading = Boolean(choice) && catalog === null;
  const disconnectedChoice = Boolean(draft.connectionId) && !choice;
  const routeSelected = Boolean(choice) && modelAvailable;
  const canSave = Boolean(draft.name.trim()) && (draft.connectionId === null || routeSelected);
  const dirty = draft.name !== role.name || draft.connectionId !== role.connectionId || draft.model !== role.model;
  const route = savedConnection && role.model ? `${connectionName(savedConnection)} → ${role.model}` : null;
  const canTest = !isNew && !dirty && Boolean(route) && (catalog?.state !== 'ready' || modelAvailable);
  const busy = operation !== null;

  function changeDraft(changes: Partial<Role>) {
    setDraft((current) => ({ ...current, ...changes }));
    setFormError('');
    setSaved(false);
  }

  async function save(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!canSave || busy) return;
    setOperation('save');
    setFormError('');
    setSaved(false);
    try {
      const updated = await api.saveLlmRole(role.id, {
        name: draft.name.trim(),
        connectionId: draft.connectionId,
        model: draft.model,
      });
      setDraft(updated);
      setResult(null);
      setTestError('');
      setSaved(true);
      onSave(updated);
    } catch (cause) {
      setFormError(errorMessage(cause, 'Не удалось сохранить агента.'));
    } finally {
      setOperation(null);
    }
  }

  async function deleteRole() {
    if (busy || !window.confirm(`Удалить агента «${role.name}»?`)) return;
    setOperation('delete');
    setFormError('');
    try {
      await api.deleteLlmRole(role.id);
      onDelete();
    } catch (cause) {
      setFormError(errorMessage(cause, 'Не удалось удалить агента.'));
    } finally {
      setOperation(null);
    }
  }

  async function test(kind: 'prompt' | 'function') {
    const enteredPrompt = prompt.trim();
    if (busy || !canTest || (kind === 'prompt' && !enteredPrompt)) return;
    setOperation(kind);
    setTestError('');
    setResult(null);
    try {
      const reply = kind === 'prompt'
        ? await api.respondAsLlmRole(role.id, { prompt: enteredPrompt })
        : await api.testLlmRole(role.id);
      setResult({ kind, reply });
    } catch (cause) {
      setTestError(errorMessage(cause, 'Не удалось выполнить запрос.'));
    } finally {
      setOperation(null);
    }
  }

  return (
    <article className="surface role-card" aria-labelledby="role-name">
      <div className="surface-heading">
        <h2 id="role-name">{isNew ? 'Новый агент' : role.name}</h2>
      </div>
      <form onSubmit={save}>
        <fieldset disabled={busy}>
          <label htmlFor="role-label">Имя агента
            <input id="role-label" name="name" value={draft.name} onChange={(event) => changeDraft({ name: event.target.value })}
              placeholder="Например, аналитик" required autoFocus={isNew} />
          </label>
          <div className="field-grid">
            <label htmlFor="role-connection">Подключение
              <select id="role-connection" value={draft.connectionId ?? ''}
                onChange={(event) => changeDraft({ connectionId: event.target.value || null, model: null })}>
                <option value="">Без подключения</option>
                {disconnectedChoice ? <option value={draft.connectionId ?? ''} disabled>Недоступное подключение</option> : null}
                {connected.map((connection) => <option key={connection.id} value={connection.id}>{connectionName(connection)}</option>)}
              </select>
            </label>
            <label htmlFor="role-model">Модель
              <select id="role-model" value={draft.model ?? ''} disabled={catalog?.state !== 'ready' || models.length === 0}
                onChange={(event) => changeDraft({ model: event.target.value || null })}>
                <option value="">Выберите модель</option>
                {draft.model && !modelAvailable ? (
                  <option value={draft.model} disabled>{draft.model}{catalog?.state === 'ready' ? ' · недоступна' : ''}</option>
                ) : null}
                {models.map((model) => <option key={model.id} value={model.id}>{model.label || model.id}</option>)}
              </select>
            </label>
          </div>
          {disconnectedChoice ? <p className="field-note warning-text">Подключение недоступно. Выберите другое подключение или сохраните агента без модели.</p> : null}
          {!connected.length ? (
            <p className="field-note"><button className="link-button" type="button" onClick={onOpenConnections}>Открыть подключения</button></p>
          ) : null}
          {catalogLoading ? <p className="field-note" role="status">Загрузка моделей…</p> : null}
          {catalog?.state === 'error' ? (
            <div className="notice error">
              <p role="alert">{catalog.message}</p>
              <button type="button" onClick={reload}>Повторить загрузку</button>
            </div>
          ) : null}
          {catalog?.state === 'ready' && !models.length ? <p className="field-note">У этого подключения пока нет доступных моделей.</p> : null}
          {catalog?.state === 'ready' && draft.model && !modelAvailable ? (
            <p className="field-note warning-text">Выбранная модель недоступна. Выберите другую модель или подключение.</p>
          ) : null}
          {formError ? <p className="notice error" role="alert">{formError}</p> : null}
          <div className="actions">
            <button type="submit" className="primary" disabled={!canSave}>Сохранить агента</button>
            {isNew
              ? <button type="button" onClick={onCancel}>Отмена</button>
              : <button type="button" className="danger" onClick={() => void deleteRole()}>Удалить агента</button>}
            {operation === 'save' ? <span className="field-note" role="status">Сохранение…</span> : null}
            {saved ? <span className="success-text" role="status">Агент сохранён.</span> : null}
          </div>
        </fieldset>
      </form>
      {!isNew ? (
        <section className="test-area" aria-labelledby="test-heading">
          <h3 id="test-heading">Пробный запрос</h3>
          {route ? <p className="request-route">{route}</p> : null}
          {dirty ? <p className="field-note">Сохраните изменения перед проверкой.</p> : null}
          {!route && !dirty ? <p className="field-note">Выберите подключение и модель, затем сохраните агента.</p> : null}
          <form onSubmit={(event) => { event.preventDefault(); void test('prompt'); }}>
            <fieldset disabled={!canTest || busy}>
              <label htmlFor="test-prompt">Текст запроса
                <textarea id="test-prompt" value={prompt} onChange={(event) => setPrompt(event.target.value)} rows={2} required />
              </label>
              <div className="actions">
                <button type="submit" disabled={!prompt.trim()}>Отправить запрос</button>
                <button type="button" onClick={() => void test('function')}>Проверить вызов функции</button>
              </div>
            </fieldset>
          </form>
          {operation === 'prompt' || operation === 'function' ? <p className="field-note" role="status">Ожидание ответа…</p> : null}
          {testError ? <p className="notice error" role="alert">{testError}</p> : null}
          {result ? <TestResult reply={result.reply} kind={result.kind} /> : null}
        </section>
      ) : null}
    </article>
  );
}

function TestResult({ reply, kind }: { reply: Reply; kind: 'prompt' | 'function' }) {
  return (
    <section className="test-result" aria-live="polite">
      <div className="surface-heading">
        <h3>{kind === 'function' ? 'Результат проверки функции' : 'Ответ модели'}</h3>
        <code>{reply.model}</code>
      </div>
      <p className="reply-text">{reply.text}</p>
      <div className="token-counts">
        {reply.inputTokens != null ? <span>Входные токены · {reply.inputTokens}</span> : null}
        {reply.outputTokens != null ? <span>Выходные токены · {reply.outputTokens}</span> : null}
      </div>
    </section>
  );
}
