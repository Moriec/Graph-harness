import { useEffect, useState } from 'react';
import { errorMessage } from './llm';
import type { CalendarConnection, Harness, ServiceTarget } from './llm';

export function CalendarSettings({ api, target }: { api: Harness; target: ServiceTarget }) {
  const [status, setStatus] = useState<CalendarConnection | null>(null);
  const [error, setError] = useState('');
  const [opening, setOpening] = useState(false);
  const [revision, setRevision] = useState(0);

  useEffect(() => {
    let active = true;
    let timer: number;
    async function read() {
      try {
        const next = await api.getCalendarConnection(target.id);
        if (!active) return;
        setStatus(next);
        setError(next.error || '');
        if (next.signingIn) timer = window.setTimeout(read, 1500);
      } catch (failure) {
        if (!active) return;
        setStatus(null);
        setError(errorMessage(failure, 'Не удалось проверить подключение календаря.'));
      }
    }
    void read();
    return () => { active = false; window.clearTimeout(timer); };
  }, [api, target.id, revision]);

  function refresh() {
    setError('');
    setStatus(null);
    setRevision(value => value + 1);
  }

  async function connect() {
    setOpening(true);
    setError('');
    try {
      await api.connectCalendar(target.id);
      refresh();
    } catch (failure) {
      setError(errorMessage(failure, 'Не удалось начать вход в Google.'));
    } finally {
      setOpening(false);
    }
  }

  const localSetup = target.mode === 'local' && status && !status.managedExternally;
  const canConnect = localSetup && !status.signingIn;
  return <>
    <header className="page-heading"><h1>Google Calendar</h1><p>Служба «{target.label}»</p></header>
    <section className="surface service-form">
      <h2>Подключение календаря</h2>
      {status && <p role="status">{status.connected ? 'Календарь подключён' : 'Календарь не подключён'}
        {status.signingIn && <>. Завершите вход в Google в браузере.</>}</p>}
      {!status && !error && <p role="status">Проверяем подключение…</p>}
      {status && target.mode === 'remote' && <p className="field-note">Доступ к календарю настраивается на хосте удалённой службы.</p>}
      {status?.managedExternally && target.mode === 'local' && <p className="field-note">Доступ к календарю задан в настройках запуска службы.</p>}
      {canConnect && !status.connected && !status.clientConfigured && <p className="field-note">
        При первом подключении выберите JSON-файл OAuth-клиента типа Desktop app из Google Cloud. Затем войдите в Google в браузере.
      </p>}
      {error && <p className="notice error" role="alert">{error}</p>}
      <div className="actions">
        {canConnect && <button type="button" className="primary" disabled={opening} onClick={() => void connect()}>
          {opening ? 'Открываем подключение…' : status.connected ? 'Подключить заново' : 'Подключить'}
        </button>}
        {(!canConnect || status.connected) && !status?.signingIn && (status || error) &&
          <button type="button" disabled={opening} onClick={refresh}>Обновить статус</button>}
      </div>
    </section>
  </>;
}
