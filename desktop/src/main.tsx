import { useCallback, useEffect, useRef, useState } from 'react';
import { createRoot } from 'react-dom/client';
import { ConnectionsPage } from './connections';
import { errorMessage } from './llm';
import type { Role, Settings } from './llm';
import { RolesPage } from './roles';

type Page = 'roles' | 'connections';
type Health = 'checking' | 'ready' | 'unavailable';

const healthText: Record<Health, string> = {
  checking: 'Запуск Java…',
  ready: 'Java-бэкенд готов',
  unavailable: 'Java-бэкенд недоступен',
};

function App() {
  const api = window.harness;
  const [page, setPage] = useState<Page>('roles');
  const [health, setHealth] = useState<Health>('checking');
  const [settings, setSettings] = useState<Settings | null>(null);
  const [settingsError, setSettingsError] = useState('');
  const latestRead = useRef(0);

  const checkHealth = useCallback(async () => {
    const ready = await api?.getBackendHealth().catch(() => false);
    setHealth(ready ? 'ready' : 'unavailable');
  }, [api]);

  const refreshSettings = useCallback(async () => {
    const read = ++latestRead.current;
    try {
      if (!api) throw new Error('Откройте Graph Harness в настольном приложении.');
      const next = await api.getLlmSettings();
      if (read !== latestRead.current) return;
      setSettings(next);
      setSettingsError('');
    } catch (error) {
      if (read !== latestRead.current) return;
      setSettingsError(errorMessage(error, 'Не удалось загрузить настройки.'));
    }
  }, [api]);

  useEffect(() => {
    void checkHealth();
    void refreshSettings();
  }, [checkHealth, refreshSettings]);

  const signInPending = settings?.oauth.status === 'PENDING';
  useEffect(() => {
    if (!signInPending) return;
    let stopped = false;
    let timer = window.setTimeout(poll, 1500);

    async function poll() {
      await refreshSettings();
      if (!stopped) timer = window.setTimeout(poll, 1500);
    }

    return () => {
      stopped = true;
      window.clearTimeout(timer);
    };
  }, [refreshSettings, signInPending]);

  function openPage(next: Page) {
    setPage(next);
    if (next !== page) void refreshSettings();
  }

  function updateRole(role: Role) {
    setSettings((current) => {
      if (!current) return current;
      const exists = current.roles.some(({ id }) => id === role.id);
      const roles = exists
        ? current.roles.map((entry) => entry.id === role.id ? role : entry)
        : [...current.roles, role];
      return { ...current, roles };
    });
    void refreshSettings();
  }

  function removeRole(id: string) {
    setSettings((current) => current && {
      ...current,
      roles: current.roles.filter((role) => role.id !== id),
    });
    void refreshSettings();
  }

  const heading = page === 'roles' ? 'Агенты' : 'Подключения';
  const storageNotice = settings?.storageMessage || (
    settings?.storagePersistent === false ? 'Защищённое хранилище недоступно. Подключения действуют до остановки службы.' : ''
  );

  return (
    <div className="shell">
      <aside className="sidebar">
        <div className="brand"><span className="brand-mark" aria-hidden="true">GH</span>Graph Harness</div>
        <nav aria-label="Рабочая область">
          <button type="button" aria-current={page === 'roles' ? 'page' : undefined} onClick={() => openPage('roles')}>Агенты</button>
          <button type="button" aria-current={page === 'connections' ? 'page' : undefined} onClick={() => openPage('connections')}>Подключения</button>
        </nav>
        <p className={`health ${health}`} role="status"><span className="dot" aria-hidden="true" />{healthText[health]}</p>
      </aside>
      <main>
        <header className="page-heading">
          <h1>{heading}</h1>
          <p>{page === 'roles'
            ? 'Выберите подключение и модель для каждого агента.'
            : 'Подключите ChatGPT Plus или добавьте API-ключ провайдера.'}</p>
        </header>
        {settingsError ? (
          <div className="notice error">
            <p role="alert">{settingsError}</p>
            <button type="button" onClick={() => { void checkHealth(); void refreshSettings(); }}>Повторить</button>
          </div>
        ) : null}
        {storageNotice ? <p className="notice warning">{storageNotice}</p> : null}
        {!settings && !settingsError ? <p className="notice" role="status">Загрузка настроек…</p> : null}
        {api && settings
          ? page === 'roles'
            ? <RolesPage api={api} settings={settings} onSave={updateRole} onDelete={removeRole} onOpenConnections={() => openPage('connections')} />
            : <ConnectionsPage api={api} settings={settings} onChange={refreshSettings} />
          : null}
      </main>
    </div>
  );
}

createRoot(document.getElementById('root')!).render(<App />);
