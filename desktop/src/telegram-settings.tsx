import { useEffect, useRef, useState } from 'react';
import { errorMessage } from './llm';
import type { Harness, ServiceTarget, TelegramBinding, TelegramReplacement, TelegramStatus } from './llm';

export function TelegramSettings({ api, target }: { api: Harness; target: ServiceTarget }) {
  const [status, setStatus] = useState<TelegramStatus | null>(null);
  const [binding, setBinding] = useState<TelegramBinding | null>(null);
  const [expired, setExpired] = useState(false);
  const [copied, setCopied] = useState(false);
  const [readError, setReadError] = useState('');
  const [actionError, setActionError] = useState('');
  const [replacing, setReplacing] = useState(false);
  const [replacement, setReplacement] = useState<TelegramReplacement | null>(null);
  const [busy, setBusy] = useState(false);
  const input = useRef<HTMLInputElement>(null);
  const mounted = useRef(false);
  const action = useRef(0);

  useEffect(() => {
    mounted.current = true;
    return () => { mounted.current = false; };
  }, []);

  useEffect(() => {
    if (busy) return;
    let active = true;
    let timer: number;
    const generation = action.current;
    async function refresh() {
      try {
        const next = await api.getTelegramStatus(target.id);
        if (!active || generation !== action.current) return;
        setStatus(next);
        setReadError('');
        if (next.bound || !next.configured) {
          setBinding(null);
          setExpired(false);
        }
      } catch (error) {
        if (active && generation === action.current) setReadError(errorMessage(error, 'Не удалось получить состояние Telegram.'));
      }
      if (active) timer = window.setTimeout(refresh, 2000);
    }
    void refresh();
    return () => { active = false; window.clearTimeout(timer); };
  }, [api, target.id, busy]);

  useEffect(() => {
    setCopied(false);
    if (!binding) return;
    const timer = window.setTimeout(() => {
      setBinding(null);
      setExpired(true);
    }, Math.max(0, Date.parse(binding.expiresAt) - Date.now()));
    return () => window.clearTimeout(timer);
  }, [binding]);

  async function submit(source: 'typed' | 'file' | 'bind' | 'confirm') {
    if (busy) return;
    action.current++;
    setBusy(true);
    setActionError('');
    try {
      if (source !== 'bind') {
        const credential = source === 'typed' ? input.current?.value ?? '' : '';
        if (source === 'typed' && input.current) input.current.value = '';
        if (replacing && source !== 'confirm') {
          const preview = source === 'file' ? await api.previewTelegramReplacementFile(target.id)
            : await api.previewTelegramReplacement(target.id, credential);
          if (mounted.current && preview) setReplacement(preview);
          return;
        }
        let next: TelegramStatus | null;
        if (source === 'confirm') {
          if (!replacement) return;
          next = await api.confirmTelegramReplacement(target.id, replacement.confirmationId);
        } else {
          next = source === 'file' ? await api.configureTelegramFile(target.id)
            : await api.configureTelegram(target.id, credential);
        }
        if (!mounted.current || !next) return;
        if (input.current) input.current.value = '';
        setReplacing(false);
        setReplacement(null);
        setStatus(next);
        setReadError('');
        setBinding(null);
        setExpired(false);
        if (next.bound) return;
      }
      const code = await api.createTelegramBinding(target.id);
      if (mounted.current) {
        setBinding(code);
        setExpired(false);
      }
    } catch (error) {
      if (mounted.current) setActionError(errorMessage(error, 'Не удалось настроить Telegram.'));
    } finally {
      if (mounted.current) setBusy(false);
    }
  }

  function cancelReplacement() {
    if (input.current) input.current.value = '';
    setReplacing(false);
    setReplacement(null);
    setActionError('');
  }

  const existingBot = status?.configured || status?.bound || !!status?.botUsername;
  return <>
    <header className="page-heading"><h1>Telegram</h1>
      <p>Токен получит служба «{target.label}»{target.address && <> через туннель <code>{target.address}</code></>}.</p>
    </header>
    <div className="stack">
      {readError && <p className="notice error" role="alert">{readError}</p>}
      {!status && !readError && <p role="status">Загрузка настроек Telegram…</p>}
      {status && <>
        <section className="surface service-form">
          <h2>{status.botUsername ? '@' + status.botUsername : 'Бот Telegram'}</h2>
          <p role="status">{status.bound ? 'Чат привязан' : status.configured ? 'Чат ещё не привязан' : 'Бот не подключён'}</p>
          {status.bound && !status.configured && <p className="field-note">Нет подключения к боту</p>}
          {status.configured && <p className="field-note">Ответы модели {status.modelReplies ? 'включены' : 'выключены'}.</p>}
          {status.managedExternally && <p className="field-note">Токен задан в настройках запуска службы.</p>}
          {status.configured && !status.bound && <>
            {binding && <div className="stack">
              <p>Отправьте команду в личном чате {status.botUsername ? 'с @' + status.botUsername : 'с ботом'}.</p>
              <p><code>{'/bind ' + binding.code}</code></p>
              <button type="button" disabled={busy} onClick={async () => {
                try {
                  await navigator.clipboard.writeText('/bind ' + binding.code);
                  setCopied(true);
                } catch {
                  setActionError('Буфер обмена недоступен. Выделите команду и скопируйте её вручную.');
                }
              }}>Скопировать команду</button>
              {copied && <span className="success-text" role="status">Команда скопирована</span>}
              <p className="field-note">Код действует до <time dateTime={binding.expiresAt}>{new Date(binding.expiresAt).toLocaleTimeString('ru-RU')}</time>.</p>
            </div>}
            {expired && <p role="status">Срок действия кода истёк.</p>}
            <button type="button" className={binding ? undefined : 'primary'} disabled={busy || !!readError} onClick={() => void submit('bind')}>
              {binding || expired ? 'Получить новый код' : 'Получить код привязки'}
            </button>
          </>}
        </section>
        {existingBot && !status.managedExternally && !replacing && <div>
          <button type="button" disabled={busy || !!readError} onClick={() => {
            if (input.current) input.current.value = '';
            setActionError('');
            setReplacing(true);
          }}>Сменить бота</button>
        </div>}
        {replacement && <section className="surface service-form">
          <h2>Подключить @{replacement.botUsername}?</h2>
          <p>Прежний чат потеряет доступ. Запланированные для него напоминания будут отменены. История останется в профиле, а для нового чата понадобится код привязки.</p>
          <div className="actions">
            <button type="button" className="primary" disabled={busy} onClick={() => void submit('confirm')}>Подтвердить смену</button>
            <button type="button" disabled={busy} onClick={cancelReplacement}>Отмена</button>
          </div>
        </section>}
        {!replacement && !status.managedExternally && <form className="surface service-form" onSubmit={event => {
          event.preventDefault();
          void submit('typed');
        }}>
          <h2>{replacing ? 'Новый бот' : existingBot ? 'Обновить токен' : 'Подключить бота'}</h2>
          <label htmlFor="telegram-token">{replacing ? 'Токен нового бота от BotFather' : existingBot ? 'Новый токен того же бота' : 'Токен бота от BotFather'}</label>
          <input ref={input} id="telegram-token" type="password" autoComplete="off" spellCheck={false} required maxLength={512} disabled={busy} />
          <div className="actions">
            <button className="primary" type="submit" disabled={busy || !!readError}>{replacing ? 'Проверить бота' : 'Сохранить токен'}</button>
            <button type="button" disabled={busy || !!readError} onClick={() => void submit('file')}>Выбрать файл с токеном</button>
            {replacing && <button type="button" disabled={busy} onClick={cancelReplacement}>Отмена</button>}
          </div>
        </form>}
      </>}
      {busy && <p role="status">Настройка Telegram…</p>}
      {actionError && <p className="notice error" role="alert">{actionError}</p>}
    </div>
  </>;
}
