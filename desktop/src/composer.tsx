import { useId, useRef, useState } from 'react';
import { ArrowUp, AtSign, Slash, Plus, ChevronDown } from 'lucide-react';
import type { ReactNode } from 'react';

export type ReplyField = (session: string) => ReactNode;

interface Props {
  agent: string;
  model: string;
  onConfigure?: () => void;
  participants?: string[];
  skills?: string[];
  permissions?: string[];
  effort?: string;
  value: string;
  online: boolean;
  pending: boolean;
  compact?: boolean;
  onChange: (text: string) => void;
  onSend: () => void;
}

export function Composer({
  agent,
  model,
  onConfigure,
  value,
  online,
  pending,
  compact,
  onChange,
  onSend,
  participants,
  skills,
  permissions,
  effort,
}: Props) {
  const input = useRef<HTMLTextAreaElement>(null);
  const picker = useRef<HTMLInputElement>(null);
  const listId = useId();
  const [notice, setNotice] = useState('');
  const [menu, setMenu] = useState<{ start: number; end: number; trigger: '@' | '/'; query: string }>();
  const [index, setIndex] = useState(0);
  const choices =
    (menu?.trigger === '@' ? participants : skills)?.filter((item) =>
      item.toLocaleLowerCase().includes(menu?.query.toLocaleLowerCase() ?? ''),
    ) ?? [];
  function suggest(trigger: '@' | '/', start: number, end: number, query = '') {
    setIndex(0);
    setMenu({ start, end, trigger, query });
    input.current?.focus();
  }
  function insert(text: string, start: number, end: number) {
    const field = input.current;
    if (!field) return;
    const next = field.value.slice(0, start) + text + field.value.slice(end);
    if (next.length > field.maxLength) {
      setNotice('Превышен лимит 32 000 символов. Сократите текст.');
      return;
    }
    setMenu(undefined);
    setNotice('');
    onChange(next);
    field.focus();
    requestAnimationFrame(() => field.setSelectionRange(start + text.length, start + text.length));
  }
  async function addText(file: File) {
    if (file.size > 128000) return setNotice('Файл слишком большой для сообщения.');
    try {
      const text = new TextDecoder('utf-8', { fatal: true }).decode(await file.arrayBuffer());
      if (text.includes('\0')) throw Error();
      const field = input.current;
      if (field?.checkVisibility() && field.value === value)
        insert('\n' + file.name + '\n' + text + '\n', field.selectionStart, field.selectionEnd);
      else setNotice('Черновик изменился. Выберите файл ещё раз.');
    } catch {
      setNotice('Выберите текстовый файл в кодировке UTF-8.');
    }
  }
  const disabled = Boolean(menu) || pending || !online || !value.trim();
  return (
    <form
      className="composer"
      data-compact={compact}
      onDragOver={event => {
        if (event.dataTransfer.types.includes('Files')) event.preventDefault();
      }}
      onDrop={event => {
        if (!event.dataTransfer.types.includes('Files')) return;
        event.preventDefault();
        const files = event.dataTransfer.files;
        if (files.length === 1) void addText(files[0]);
        else setNotice('Перетащите один текстовый файл.');
      }}
      onSubmit={(event) => {
        event.preventDefault();
        if (!disabled) onSend();
      }}
    >
      {menu && (
        <div className="suggestions" id={listId} role="listbox" aria-label="Вставить текст">
          {!choices.length && <span role="status">Совпадений нет</span>}
          {choices.map((item, i) => (
            <button
              type="button"
              key={i}
              id={listId + i}
              role="option"
              aria-selected={index === i}
              onMouseDown={(event) => event.preventDefault()}
              tabIndex={-1}
              onClick={() => insert(menu.trigger + item + ' ', menu.start, menu.end)}
            >
              {item}
            </button>
          ))}
        </div>
      )}
      {notice && <p role="status">{notice}</p>}
      <textarea
        ref={input}
        aria-controls={menu ? listId : undefined}
        aria-activedescendant={menu && choices.length ? listId + index : undefined}
        onBlur={() => setMenu(undefined)}
        onClick={() => setMenu(undefined)}
        name={compact ? 'reply' : 'prompt'}
        value={value}
        required
        maxLength={32000}
        aria-label={(compact ? 'Быстрый ответ для ' : 'Сообщение для ') + agent}
        placeholder={compact ? 'Быстрый ответ…' : 'Сообщение агенту «' + agent + '»'}
        onChange={({ currentTarget: field }) => {
          onChange(field.value);
          setNotice('');
          const end = field.selectionStart;
          const hit = field.value.slice(0, end).match(/(?:^|\s)([@/])([^\s@/]*)$/);
          if (hit && (hit[1] === '@' ? participants?.length : skills?.length))
            suggest(hit[1] as '@' | '/', end - hit[2].length - 1, end, hit[2]);
          else setMenu(undefined);
        }}
        onKeyDown={(event) => {
          if (menu && !event.nativeEvent.isComposing && event.keyCode !== 229) {
            if (event.key === 'Escape') {
              event.preventDefault();
              event.stopPropagation();
              setMenu(undefined);
              return;
            }
            if (choices.length && ['ArrowDown', 'ArrowUp'].includes(event.key)) {
              event.preventDefault();
              const next = (index + (event.key === 'ArrowDown' ? 1 : -1) + choices.length) % choices.length;
              setIndex(next);
              document.getElementById(listId + next)?.scrollIntoView({ block: 'nearest' });
              return;
            }
            if (event.key === 'Enter' && choices[index]) {
              event.preventDefault();
              insert(menu.trigger + choices[index] + ' ', menu.start, menu.end);
              return;
            }
            if (['ArrowLeft', 'ArrowRight', 'Home', 'End'].includes(event.key)) setMenu(undefined);
          }
          if (
            event.key !== 'Enter' ||
            !(event.ctrlKey || event.metaKey) ||
            event.nativeEvent.isComposing ||
            event.keyCode === 229
          )
            return;
          event.preventDefault();
          if (!disabled && !event.repeat) event.currentTarget.form?.requestSubmit();
        }}
      />
      <footer>
        {!compact && (
          <div className="insert-tools">
            <input
              type="file"
              ref={picker}
              hidden
              onChange={(event) => {
                const file = event.target.files?.[0];
                event.target.value = '';
                if (file) void addText(file);
              }}
            />
            <button
              type="button"
              aria-label="Вставить текст файла"
              title="Вставить содержимое файла UTF-8 в сообщение"
              onClick={() => picker.current?.click()}
            >
              <Plus />
            </button>
            {(['@', '/'] as const).map((trigger) =>
              (trigger === '@' ? participants : skills)?.length ? (
                <button
                  type="button"
                  key={trigger}
                  aria-label={trigger === '@' ? 'Упомянуть агента' : 'Вставить название навыка'}
                  onClick={() => {
                    const field = input.current!;
                    suggest(trigger, field.selectionStart, field.selectionEnd);
                  }}
                >
                  {trigger === '@' ? <AtSign /> : <Slash />}
                </button>
              ) : null,
            )}
          </div>
        )}
        {value.length >= 30000 && <span>{value.length} / 32000</span>}
        {!online ? (
          <span>Нет связи · черновик сохранён в окне</span>
        ) : compact ? (
          <span>{model}</span>
        ) : (
          <details className="route-info">
            <summary>
              {model}
              <ChevronDown />
            </summary>
            <div>
              <strong>{agent}</strong>
              <p>Модель · {model}</p>
              {effort && <p>Усилие · {effort}</p>}
              <p>Права · {permissions?.join(', ') || 'не указаны'}</p>
              {onConfigure && <button type="button" onClick={event => {
                event.currentTarget.closest('details')!.open = false;
                onConfigure();
              }}>Настроить модель агента</button>}
            </div>
          </details>
        )}
        {!compact && <small>Ctrl / ⌘ + Enter</small>}
        <button className="primary" type="submit" disabled={disabled} aria-label="Отправить" title="Отправить">
          <ArrowUp />
          <span className="sr-only">Отправить</span>
        </button>
      </footer>
    </form>
  );
}
