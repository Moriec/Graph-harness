import { useState } from 'react';
import type { FormEvent } from 'react';
import { apiKeyProviders, connectionName, errorMessage } from './llm';
import type { ApiKeyProvider, LlmOperations, Settings } from './llm';

interface ConnectionsPageProps {
  api: LlmOperations;
  settings: Settings;
  onChange: () => Promise<void>;
}

export function ConnectionsPage({ api, settings, onChange }: ConnectionsPageProps) {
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
      setError(secret ? message.replaceAll(secret, '••••') : message);
    } finally {
      setBusy(false);
    }
  }

  function addKey(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const form = event.currentTarget;
    const data = new FormData(form);
    const provider = String(data.get('provider')) as ApiKeyProvider;
    const label = String(data.get('label') ?? '').trim();
    const apiKey = String(data.get('apiKey') ?? '').trim();
    if (!label || !apiKey) {
      setError('Введите название и API-ключ.');
      return;
    }
    void run(async () => {
      await api.addApiKeyConnection({ provider, label, apiKey });
      form.reset();
    }, 'Не удалось добавить API-ключ.', apiKey);
  }

  function removeConnection(id: string, prompt: string) {
    if (window.confirm(prompt)) {
      void run(() => api.removeLlmConnection(id), 'Не удалось удалить подключение.');
    }
  }

  return (
    <div className="stack" aria-busy={busy}>
      {error ? <p className="notice error" role="alert">{error}</p> : null}
      <section className="surface" aria-labelledby="chatgpt-heading">
        <div className="surface-heading">
          <h2 id="chatgpt-heading">ChatGPT Plus</h2>
          <span className={`connection-status ${plus?.connected && !signInPending ? 'ready' : ''}`} role="status">
            <span className="dot" aria-hidden="true" />{plusStatus}
          </span>
        </div>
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
      </section>
      <section className="surface" aria-labelledby="keys-heading">
        <div className="surface-heading">
          <h2 id="keys-heading">API-ключи</h2>
        </div>
        {keys.length ? (
          <ul className="keys">
            {keys.map((key) => (
              <li key={key.id}>
                <div className="key-details">
                  <strong>{connectionName(key)}</strong>
                  <span className={`connection-status ${key.connected ? 'ready' : ''}`}>
                    <span className="dot" aria-hidden="true" />{key.connected ? 'Подключён' : 'Недоступен'}
                  </span>
                </div>
                <button type="button" className="danger" disabled={busy}
                  onClick={() => removeConnection(key.id, `Удалить ключ «${key.label}»? Агентам, использующим этот ключ, понадобится новое подключение.`)}>
                  Удалить ключ
                </button>
              </li>
            ))}
          </ul>
        ) : <p className="surface-description">Ключей пока нет.</p>}
        <form className="key-form" onSubmit={addKey}>
          <fieldset disabled={busy}>
            <label htmlFor="key-provider">Провайдер
              <select id="key-provider" name="provider" defaultValue="OPENAI">
                {Object.entries(apiKeyProviders).map(([id, label]) => <option key={id} value={id}>{label}</option>)}
              </select>
            </label>
            <div className="field-grid">
              <label htmlFor="key-label">Название подключения
                <input id="key-label" name="label" placeholder="Например, рабочий проект" required />
              </label>
              <label htmlFor="api-key">API-ключ
                <input id="api-key" name="apiKey" type="password" autoComplete="off" spellCheck={false} required />
              </label>
            </div>
            <div className="actions"><button type="submit">Добавить ключ</button></div>
          </fieldset>
        </form>
      </section>
    </div>
  );
}
