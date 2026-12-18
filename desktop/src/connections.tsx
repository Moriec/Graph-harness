import { ChevronRight, KeyRound, Layers, Plus, X } from 'lucide-react';
import { useCatalog } from './model-catalog';
import { useRef, useState } from 'react';
import type { FormEvent } from 'react';
import { apiKeyProviders, connectionName, errorMessage } from './llm';
import type { ApiKeyProvider, LlmOperations, Settings } from './llm';

interface ConnectionsPageProps {
  api: LlmOperations;
  settings: Settings;
  onChange: () => Promise<void>;
}

export function ConnectionsPage({ api, settings, onChange }: ConnectionsPageProps) {
  const providerDialog = useRef<HTMLDialogElement>(null);
  const plusPanel = useRef<HTMLDetailsElement>(null);
  const [provider, setProvider] = useState<ApiKeyProvider>('OPENAI');
  const newKey = useRef<HTMLDialogElement>(null);
  const [source, setSource] = useState(() => settings.connections.find(item => item.connected)?.id ?? '');
  const [query, setQuery] = useState('');
  const connected = settings.connections.filter(item => item.connected);
  const selected = connected.find(item => item.id === source);
  const { catalog, reload } = useCatalog(api, selected?.id ?? null);
  const models = catalog?.state === 'ready' ? catalog.models.filter(model =>
    (model.label + ' ' + model.id).toLocaleLowerCase().includes(query.trim().toLocaleLowerCase())) : [];
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [copiedCode, setCopiedCode] = useState<string | null>(null);
  const plus = settings.connections.find((connection) => connection.kind === 'CHATGPT_PLUS');
  const keys = settings.connections.filter((connection) => connection.kind !== 'CHATGPT_PLUS');
  const signInPending = settings.oauth.status === 'PENDING';
  const deviceCode = signInPending && settings.oauth.verificationUrl ? settings.oauth.userCode : null;
  const signInError = settings.oauth.status === 'ERROR';
  const plusStatus = signInPending ? 'Ожидание входа' : plus?.connected ? 'Подключён' : 'Не подключён';

  async function run(action: () => Promise<unknown>, fallback: string, secret?: string) {
    if (busy) return;
    setBusy(true);
    setError('');
    try {
      await action();
      await onChange();
    } catch (cause) {
      const message = errorMessage(cause, fallback);
      setError(secret ? fallback : message);
    } finally {
      setBusy(false);
    }
  }

  function addKey(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const form = event.currentTarget;
    const data = new FormData(form);
    const label = String(data.get('label') ?? '').trim();
    const apiKey = String(data.get('apiKey') ?? '').trim();
    if (!label || !apiKey) {
      setError('Введите название и API-ключ.');
      return;
    }
    void run(async () => {
      await api.addApiKeyConnection({ provider, label, apiKey });
      form.reset();
      newKey.current?.close();
    }, 'Не удалось добавить API-ключ.', apiKey);
  }

  function removeConnection(id: string, prompt: string) {
    if (window.confirm(prompt)) {
      void run(() => api.removeLlmConnection(id), 'Не удалось удалить подключение.');
    }
  }

  return (
    <div className="stack connections" aria-busy={busy}>
      {error && !newKey.current?.open ? <p className="notice error" role="alert">{error}</p> : null}
      <header className="provider-title"><h2>Подключения <small>{connected.length}</small></h2>
        <button type="button" className="primary" disabled={busy} onClick={() => {
          setError('');
          providerDialog.current?.showModal();
        }}><Plus/>Подключить</button>
      </header>
      <dialog className="key-dialog provider-picker" ref={providerDialog} aria-labelledby="provider-title">
        <header><h2 id="provider-title">Подключить провайдера</h2>
          <button type="button" aria-label="Закрыть" onClick={() => providerDialog.current?.close()}><X/></button>
        </header>
        <div>
          <button type="button" onClick={() => {
            providerDialog.current?.close();
            if (plusPanel.current) {
              plusPanel.current.open = true;
              plusPanel.current.querySelector('summary')?.focus();
            }
          }}>
            <img src="./provider-openai.svg" alt=""/>
            <span>ChatGPT Plus<small>Вход по коду</small></span><ChevronRight/>
          </button>
          {(Object.keys(apiKeyProviders) as ApiKeyProvider[]).sort((a,b) => Number(b === 'ANTHROPIC') - Number(a === 'ANTHROPIC')).map(id =>
            <button type="button" key={id} onClick={() => {
              providerDialog.current?.close();
              setProvider(id);
              newKey.current?.showModal();
              newKey.current?.querySelector<HTMLInputElement>('#key-label')?.focus();
            }}>
              {id === 'OPENAI' || id === 'ANTHROPIC'
                ? <img src={id === 'ANTHROPIC' ? './provider-anthropic.svg' : './provider-openai.svg'} alt=""/>
                : <i aria-hidden="true">{apiKeyProviders[id][0]}</i>}
              <span>{apiKeyProviders[id]}<small>API-ключ</small></span><ChevronRight/>
            </button>
          )}
        </div>
      </dialog>
      <section className="surface provider-plus" aria-labelledby="chatgpt-heading">
        <details ref={plusPanel} open={signInPending || signInError || undefined}>
        <summary className="surface-heading">
          <img src="./provider-openai.svg" alt="" /><span id="chatgpt-heading"><strong>ChatGPT Plus</strong><small>Вход по коду</small></span>
          <span className={`connection-status ${plus?.connected && !signInPending ? 'ready' : ''}`} role="status">
            <span className="dot" aria-hidden="true" />{plusStatus}
          </span>
          <ChevronRight/>
        </summary>
        {signInPending && !deviceCode ? <p className="surface-description" role="status">Получаем код входа…</p> : null}
        {deviceCode ? (
          <>
            <p className="surface-description">Откройте страницу OpenAI и введите этот код после входа в свой аккаунт.</p>
            <div className="actions device-code">
              <code aria-label="Код входа">{deviceCode}</code>
              <button type="button" disabled={busy} onClick={() => {
                void run(async () => {
                  await navigator.clipboard.writeText(deviceCode);
                  setCopiedCode(deviceCode);
                }, 'Не удалось скопировать код.');
              }}>Скопировать код</button>
              <button type="button" className="primary" disabled={busy}
                onClick={() => void run(() => api.openChatGptDevicePage(), 'Не удалось открыть страницу OpenAI.')}>
                Открыть страницу OpenAI
              </button>
              {copiedCode === deviceCode ? <span className="success-text" role="status">Код скопирован.</span> : null}
            </div>
          </>
        ) : null}
        {!plus?.connected || signInPending || signInError ? (
          <p className="surface-description">Если вход по коду отключён, разрешите его в настройках безопасности ChatGPT и начните вход заново.</p>
        ) : null}
        {signInError ? (
          <p className="notice error" role="alert">{settings.oauth.message || 'Вход не завершён. Повторите попытку.'}</p>
        ) : null}
        <div className="actions">
          {signInPending ? (
            <button type="button" disabled={busy} onClick={() => void run(() => api.cancelChatGptSignIn(), 'Не удалось отменить вход.')}>Отменить вход</button>
          ) : (
            <button type="button" className={plus?.connected ? undefined : 'primary'} disabled={busy}
              onClick={() => {
                setCopiedCode(null);
                void run(() => api.startChatGptSignIn(), 'Не удалось начать вход.');
              }}>
              {plus?.connected ? 'Войти заново' : 'Войти в ChatGPT'}
            </button>
          )}
          {!signInPending ? (
            <button type="button" className="danger" disabled={busy}
              onClick={() => {
                if (plus?.connected) {
                  removeConnection(plus.id, 'Отключить ChatGPT Plus? Агенты смогут продолжить работу после повторного входа.');
                } else if (window.confirm('Забыть настройку ChatGPT? Агентам, использующим Plus, понадобится новое подключение.')) {
                  void run(() => api.forgetChatGptRegistration(), 'Не удалось сбросить подключение ChatGPT.');
                }
              }}>
              {plus?.connected ? 'Отключить' : 'Сбросить подключение'}
            </button>
          ) : null}
        </div>
        </details>
      </section>
      <section className="surface" aria-labelledby="keys-heading">
        <h2 className="sr-only" id="keys-heading">API-ключи</h2>
        {keys.length ? (
          <ul className="keys">
            {keys.map((key) => (
              <li key={key.id}>
                <details><summary className="key-details">
                  {key.kind === "ANTHROPIC_API_KEY" || key.kind === "OPENAI_API_KEY" ? <img src={key.kind === "ANTHROPIC_API_KEY" ? "./provider-anthropic.svg" : "./provider-openai.svg"} alt="" /> : <KeyRound/>}
                  <span><strong>{connectionName(key)}</strong><small>API-ключ</small></span>
                  <span className={`connection-status ${key.connected ? 'ready' : ''}`}>
                    <span className="dot" aria-hidden="true" />{key.connected ? 'Подключён' : 'Недоступен'}
                  </span>
                  <ChevronRight/>
                </summary>
                <button type="button" className="danger" disabled={busy}
                  onClick={() => removeConnection(key.id, `Удалить ключ «${key.label}»? Агентам, использующим этот ключ, понадобится новое подключение.`)}>
                  Удалить ключ
                </button></details>
              </li>
            ))}
          </ul>
        ) : <p className="surface-description">Ключей пока нет.</p>}
        <dialog ref={newKey} className="key-dialog" aria-labelledby="key-title"
          onCancel={event => { if (busy) event.preventDefault(); }}
          onClose={event => { event.currentTarget.querySelector('form')?.reset(); setError(''); }}>
        <header><h2 id="key-title">{apiKeyProviders[provider]} · API-ключ</h2>
          <button type="button" aria-label="Закрыть" disabled={busy} onClick={() => newKey.current?.close()}><X/></button>
        </header>
        <form className="key-form" onSubmit={addKey}>
          <fieldset disabled={busy}>
            <div className="field-grid">
              <label htmlFor="key-label">Название подключения
                <input id="key-label" name="label" placeholder="Например, рабочий проект" required />
              </label>
              <label htmlFor="api-key">API-ключ
                <input id="api-key" name="apiKey" type="password" autoComplete="off" spellCheck={false} required />
              </label>
            </div>
            <p className="field-note">Ключ будет передан выбранной службе Graph Harness.</p>
            {error && <p className="notice error" role="alert">{error}</p>}
            <div className="actions">
              <button type="button" onClick={() => newKey.current?.close()}>Отмена</button>
              <button type="submit" className="primary">Добавить ключ</button>
            </div>
          </fieldset>
        </form>
        </dialog>
      </section>
      <section className="model-browser" aria-label="Доступные модели">
        <h2>Доступные модели</h2>
        {!connected.length ? <p>Подключите провайдера, чтобы получить список моделей.</p> : <>
          <label><span className="sr-only">Подключение</span><select value={selected?.id ?? ''} onChange={event => {
            setSource(event.target.value);
            setQuery('');
          }}>
            <option value="">Выберите подключение</option>
            {connected.map(item => <option key={item.id} value={item.id}>{connectionName(item)}</option>)}
          </select></label>
          {selected && !catalog && <p role="status">Загрузка моделей…</p>}
          {catalog?.state === 'error' && <p role="alert">{catalog.message} <button onClick={reload}>Повторить</button></p>}
          {catalog?.state === 'ready' && <>
            <input type="search" aria-label="Поиск модели" placeholder="Поиск модели" value={query} onChange={event => setQuery(event.target.value)} />
            {!models.length && <p role="status">{query ? 'Модели не найдены' : 'Подключение не вернуло моделей'}</p>}
            <ul>{models.map(model => <li key={model.id}><Layers/>{model.label}<code>{model.id}</code></li>)}</ul>
          </>}
        </>}
      </section>
    </div>
  );
}
