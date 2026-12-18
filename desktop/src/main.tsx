import { Workflow, Settings2, PanelLeft, Bot, Plug, Send, CalendarDays, Server, ChevronDown } from 'lucide-react';
import { lazy, Suspense, useCallback, useEffect, useMemo, useRef, useState } from 'react';
import type { FormEvent } from 'react';
import { createRoot } from 'react-dom/client';
import { ConnectionsPage } from './connections';
import { errorMessage } from './llm';
import type { Harness, LlmOperations, Role, ServiceInput, ServiceTarget, Settings } from './llm';
import { RolesPage } from './roles';
import { AgentTemplatesPage } from './agent-templates';
import { agentTemplatesApi } from './agent-template-api';
import { TelegramSettings } from './telegram-settings';
import { CalendarSettings } from './calendar-settings';
import { UsageDashboard } from './usage-dashboard';

const Projects = lazy(() => import('./projects').then((module) => ({ default: module.Projects })));

type Page = 'interface' | 'roles' | 'connections' | 'projects' | 'service' | 'telegram' | 'calendar';
type Health = 'checking' | 'ready' | 'unavailable';

const healthText: Record<Health, string> = {
  checking: 'Проверка соединения…',
  ready: 'Служба доступна',
  unavailable: 'Связь со службой потеряна',
};

// Electron exposes the overlay only for windows using the integrated title bar.
const overlay = (navigator as Navigator & { windowControlsOverlay?: EventTarget & { visible: boolean } }).windowControlsOverlay;
function syncWindowChrome() {
  document.documentElement.classList.toggle('integrated-title', !!overlay?.visible);
}
syncWindowChrome();
overlay?.addEventListener('geometrychange', syncWindowChrome);

function App() {
  const [large, setLarge] = useState(false);
  const [compact, setCompact] = useState(false);
  const api = window.harness;
  const [page, setPage] = useState<Page>('projects');
  const [resourceNav, setResourceNav] = useState<HTMLDivElement | null>(null);
  const [projectNav,setProjectNav] = useState<HTMLDivElement | null>(null);
  const [target, setTarget] = useState<ServiceTarget>();
  const [health, setHealth] = useState<Health>('checking');
  const [targetError, setTargetError] = useState('');
  const [switching, setSwitching] = useState(false);
  const llm = useMemo(() => api && target ? api.forTarget(target.id) : null, [api, target?.id]);

  useEffect(() => {
    void api?.getServiceTarget().then((restored) => {
      setTarget(restored);
      if (restored.needsToken) setPage('service');
    }, () => setTargetError('Не удалось определить службу.'));
  }, [api]);

  useEffect(() => {
    if (!api || !target) return;
    let active = true;
    let timer: number | undefined;
    async function poll() {
      const connected = await api?.getBackendHealth().catch(() => false);
      if (!active) return;
      setHealth(connected ? 'ready' : 'unavailable');
      timer = window.setTimeout(poll, 2000);
    }
    void poll();
    return () => { active = false; window.clearTimeout(timer); };
  }, [api, target]);

  function openProjects() {
    if (window.innerWidth < 981) setCollapsed(true);
    setPage('projects');
  }

  async function select(input: ServiceInput) {
    if (!api) return;
    setSwitching(true);
    try {
      const updated = await api.selectService(input);
      setHealth('checking');
      setTarget(updated);
      openProjects();
    } catch (failure) {
      setTarget(await api.getServiceTarget());
      throw failure;
    } finally {
      setSwitching(false);
    }
  }

  const [workspaceMode, setWorkspaceMode] = useState<'graph' | 'resource' | 'default'>('default');
  const inSettings = page !== 'projects' || workspaceMode === 'resource';
  const [mapCollapsed, setMapCollapsed] = useState(true);
  const [navCollapsed, setNavCollapsed] = useState(() => window.innerWidth < 1180);
  const onMap = page === 'projects' && workspaceMode === 'graph';
  const collapsed = onMap ? mapCollapsed : navCollapsed;
  const setCollapsed = onMap ? setMapCollapsed : setNavCollapsed;
  useEffect(() => {
    function focusSearch(event: KeyboardEvent) {
      if (!(event.metaKey || event.ctrlKey) || event.code !== 'KeyK' || document.querySelector('dialog[open]')) return;
      if (page === 'projects' && Array.from(document.querySelectorAll('.graph-workspace')).some(graph => graph.checkVisibility())) return;
      event.preventDefault();
      setCollapsed(false);
      setPage('projects');
      requestAnimationFrame(() => projectNav?.querySelector('input')?.focus());
    }
    document.addEventListener('keydown', focusSearch);
    return () => document.removeEventListener('keydown', focusSearch);
  }, [page, projectNav]);
  useEffect(() => {
    const compact = matchMedia('(max-width: 1179px)');
    const resize = () => { setNavCollapsed(compact.matches); if (compact.matches) setMapCollapsed(true); };
    compact.addEventListener('change', resize);
    return () => compact.removeEventListener('change', resize);
  }, []);

  return <div className="workspace" data-collapsed={collapsed} data-large={large} data-compact={compact}>
    <button className="nav-toggle" aria-label={collapsed ? 'Открыть навигацию' : 'Свернуть навигацию'}
      aria-expanded={!collapsed} onClick={() => setCollapsed(!collapsed)}><PanelLeft/></button>
    <aside className="workspace-nav" hidden={collapsed}>
      <button title="Вернуться к проектам" className="workspace-brand" onClick={() => {setWorkspaceMode("default"); openProjects();}}><Workflow/>Graph Harness</button>
      <div ref={setProjectNav} hidden={inSettings} className="sidebar-projects" />
      <details className="shell-settings" key={inSettings ? 'settings' : 'workspace'} open={inSettings}><summary><Settings2/>Настройки<ChevronDown/></summary><nav aria-label="Настройки">
        <button type="button" disabled={switching} aria-current={page === 'roles' ? 'page' : undefined} onClick={() => setPage('roles')}><Bot />Шаблоны агентов</button>
        <button type="button" disabled={switching} aria-current={page === 'connections' ? 'page' : undefined} onClick={() => setPage('connections')}><Plug />Модели</button>
        <button type="button" disabled={switching} aria-current={page === 'interface' ? 'page' : undefined} onClick={() => setPage('interface')}><PanelLeft/>Интерфейс</button>
        <button type="button" aria-current={page === 'service' ? 'page' : undefined} onClick={() => setPage('service')}><Server />Служба</button>
        <h3>Интеграции</h3>
        <button type="button" disabled={switching} aria-current={page === 'telegram' ? 'page' : undefined} onClick={() => setPage('telegram')}><Send />Telegram</button>
        <button type="button" disabled={switching} aria-current={page === 'calendar' ? 'page' : undefined} onClick={() => setPage('calendar')}><CalendarDays />Google Calendar</button>
        <div ref={setResourceNav}/>
      </nav></details>
      <div className="service-status">
        {target && <p className="service-host">{target.label}{target.address && <span>{target.address}</span>}</p>}
        <p className={`health ${health}`} role="status"><span className="dot" aria-hidden="true" />{healthText[health]}</p>
      </div>
    </aside>
    <main data-screen={page}>
      {page !== 'projects' && <header className="settings-breadcrumb">Настройки <ChevronDown/><strong>{{
        connections:'Модели', roles:'Шаблоны агентов', interface:'Интерфейс', service:'Служба', telegram:'Telegram', calendar:'Google Calendar'
      }[page]}</strong></header>}
      {collapsed && health !== 'ready' && <p className="compact-health" role="status">{healthText[health]}</p>}
      {page === 'interface' && <>
        <header className="page-heading"><h1>Интерфейс</h1><p>Настройки действуют до закрытия окна.</p></header>
        <section className="surface service-form">
          <label className="checkbox"><input type="checkbox" checked={compact} onChange={event => setCompact(event.target.checked)} />Компактные списки</label>
          <label className="checkbox"><input type="checkbox" checked={large} onChange={event => setLarge(event.target.checked)} />Увеличенный текст</label>
          <p>Порядок списков, действия и выбранная беседа сохраняются.</p>
        </section>
      </>}
      {page !== 'projects' && health === 'unavailable' && !collapsed && <p className="notice warning" role="status">Нет связи со службой. Проверяем подключение…</p>}
      {targetError && <p className="notice error" role="alert">{targetError}</p>}
      {api && target && <div hidden={page !== 'projects'}>
        <Suspense fallback={<p role="status">Загрузка проектов…</p>}>
          <Projects key={target.id} api={api} target={target} navigation={projectNav} resources={resourceNav} onMode={setWorkspaceMode} onShow={openProjects} ready={health === 'ready' && !switching && page === 'projects'} />
        </Suspense>
      </div>}
      {api && target && page === 'telegram' && <TelegramSettings key={target.id} api={api} target={target} />}
      {api && target && page === 'calendar' && <CalendarSettings key={target.id} api={api} target={target} />}
      {api && target && page === 'service' && <ServiceSettings target={target} onSelect={select} />}
      {api && target && llm && (page === 'roles' || page === 'connections') &&
        <ModelWorkspace key={target.id} api={llm} root={api} target={target} page={page} health={health} onOpenConnections={() => setPage('connections')} />}
    </main>
  </div>;
}

function ServiceSettings({ target, onSelect }: {
  target: ServiceTarget;
  onSelect: (input: ServiceInput) => Promise<void>;
}) {
  const [label, setLabel] = useState(target.mode === 'remote' ? target.label : '');
  const [address, setAddress] = useState(target.address);
  const [token, setToken] = useState('');
  const [mode, setMode] = useState(target.mode);
  const remote = useRef<HTMLDialogElement>(null);
  function closeRemote() {
    if (pending) return;
    remote.current?.close();
    setToken('');
    setError('');
    setMode(target.mode);
  }
  const [error, setError] = useState('');
  const [pending, setPending] = useState(false);

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (pending) return;
    setPending(true);
    setError('');
    try {
      await onSelect(mode === 'local' ? { mode } : { mode, label, address: address.trim(), token });
      setToken('');
    } catch (failure) {
      setError(token ? 'Не удалось подключиться. Проверьте адрес туннеля и токен службы.' : errorMessage(failure, 'Не удалось выбрать службу.'));
    } finally {
      setPending(false);
    }
  }

  return <>
    <header className="page-heading"><h1>Служба</h1><p>У каждой службы свои проекты, подключения и шаблоны.</p></header>
    <form className="surface service-form" onSubmit={(event) => void submit(event)}>
      <label htmlFor="service-mode">Место запуска</label>
      <select id="service-mode" value={mode} onChange={(event) => {
        setError('');
        setMode(event.target.value === 'remote' ? 'remote' : 'local');
        if (event.target.value === 'remote') remote.current?.showModal();
      }}>
        <option value="local">Этот компьютер</option>
        <option value="remote">Другой хост через SSH</option>
      </select>
      {mode === 'remote' ? <button type="button" onClick={() => remote.current?.showModal()}>Настроить подключение</button> :
        <button className="primary" type="submit" disabled={pending}>{pending ? 'Подключение…' : 'Подключиться'}</button>}
      {error && mode === 'local' && <p className="notice error" role="alert">{error}</p>}
      <dialog ref={remote} className="run-dialog remote-service" aria-label="Другой хост через SSH" onCancel={event => {
        event.preventDefault();
        closeRemote();
      }}>
        <header><h2>Другой хост через SSH</h2>
          <button type="button" aria-label="Закрыть" disabled={pending} onClick={closeRemote}>×</button>
        </header>
        <fieldset disabled={mode !== 'remote' || pending}>
        <label htmlFor="service-label">Имя хоста</label>
        <input id="service-label" required maxLength={100} value={label} onChange={(event) => setLabel(event.target.value)} />
        <label htmlFor="service-address">Локальный адрес открытого SSH-туннеля</label>
        <input id="service-address" required placeholder="127.0.0.1:17342" value={address} onChange={(event) => setAddress(event.target.value)} />
        <label htmlFor="service-token">Токен API службы</label>
        <input id="service-token" required type="password" autoComplete="off" value={token} onChange={(event) => setToken(event.target.value)} />
        </fieldset>
        <p className="field-note">Для каждого хоста используется отдельный профиль со своими подключениями.</p>
        {error && <p className="notice error" role="alert">{error}</p>}
        <div className="actions">
          <button type="button" disabled={pending} onClick={closeRemote}>Отмена</button>
          <button className="primary" type="submit" disabled={pending}>{pending ? 'Подключение…' : 'Подключиться'}</button>
        </div>
      </dialog>
    </form>
  </>;
}

function ModelWorkspace({ api, root, target, page, health, onOpenConnections }: {
  api: LlmOperations; root: Harness; target: ServiceTarget; page: 'roles' | 'connections'; health: Health; onOpenConnections: () => void;
}) {
  const [settings, setSettings] = useState<Settings | null>(null);
  const [settingsError, setSettingsError] = useState('');
  const latestRead = useRef(0);
  const templates = useMemo(() => agentTemplatesApi(root, target.id), [root, target.id]);

  const refreshSettings = useCallback(async () => {
    const read = ++latestRead.current;
    try {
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
    if (health === 'ready') void refreshSettings();
  }, [health, page, refreshSettings]);

  const signInPending = settings?.oauth.status === 'PENDING';
  useEffect(() => {
    if (!signInPending || health !== 'ready') return;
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
  }, [health, refreshSettings, signInPending]);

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

  const heading = page === 'roles' ? 'Агенты' : 'Подключения к моделям';
  const storageNotice = settings?.storageMessage || (
    settings?.storagePersistent === false ? 'Защищённое хранилище недоступно. Подключения действуют до остановки службы.' : ''
  );

  return <>
    <header className="page-heading">
      <h1>{heading}</h1>
      <p>{page === 'roles'
        ? 'Сохраняйте настройки агента, чтобы добавлять независимые копии в графы проектов.'
        : 'Подключите ChatGPT Plus или добавьте ключ поддерживаемого API.'}</p>
    </header>
    {settingsError ? (
      <div className="notice error">
        <p role="alert">{settingsError}</p>
        <button type="button" onClick={() => { void refreshSettings(); }}>Повторить</button>
      </div>
    ) : null}
    {storageNotice ? <p className="notice warning">{storageNotice}</p> : null}
    {health !== 'unavailable' && !settings && !settingsError ? <p className="notice" role="status">Загрузка настроек…</p> : null}
    {health === 'ready' && settings
      ? page === 'roles'
        ? <><AgentTemplatesPage templates={templates} llm={api}
              roles={settings.roles} connections={settings.connections} onOpenConnections={onOpenConnections} />
          <details className="surface node-settings">
            <summary>Профили для пробных запросов</summary>
            <RolesPage api={api} settings={settings} onSave={updateRole} onDelete={removeRole} onOpenConnections={onOpenConnections} />
          </details></>
        : <><ConnectionsPage api={api} settings={settings} onChange={refreshSettings} />
          <UsageDashboard root={root} target={target} connections={settings.connections} /></>
      : null}
  </>;
}

createRoot(document.getElementById('root')!).render(<App />);
