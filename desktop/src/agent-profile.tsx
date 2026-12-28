import { useEffect, useState } from 'react';
import type { ComponentProps, FormEvent } from 'react';
import type { GraphAgent, KernelGraph, ProjectResource } from './project-api';
import type { RouteSelection } from './route-selection';
import type { LlmOperations } from './llm';
import { parseDirectories } from './file-roots';
import { useVertexRoute, VertexRouteFields } from './vertex-route';
import { ProjectSkillFields } from './project-documents';
import { VertexMcp } from './vertex-mcp';

export const memoryPermissions = [
  { id: 'memory_search', label: 'Искать записи в памяти' },
  { id: 'memory_propose', label: 'Предлагать сохранение и удаление записей памяти' },
] as const;

export const researchPermissions = [
  { id: 'web_search', label: 'Искать источники в интернете' },
  { id: 'github_read', label: 'Читать задачи и PR подключённого GitHub-репозитория' },
  { id: 'market_compare', label: 'Искать игры и сравнивать цены в Steam и GOG' },
] as const;

export const personalPermissions = [
  { id: 'personal_schedule', label: 'Читать внешнее расписание' },
  { id: 'personal_calendar_read', label: 'Читать личный календарь и передавать сведения модели' },
  { id: 'personal_calendar_propose', label: 'Предлагать события для подтверждения' },
  { id: 'personal_reminders', label: 'Ставить и отменять напоминания в Telegram' },
] as const;

const profileLabels: Record<string, string> = {
  name: 'Имя',
  description: 'Роль',
  instructions: 'Инструкции',
  permissions: 'Права',
  fileRoots: 'Область файлов',
  taskLimit: 'Лимит поручений',
  skillRefs: 'Навыки',
  mcpRefs: 'Серверы MCP',
};

const permissionNames: Record<string, string> = {
  file_tree: 'Просмотр каталогов', file_read: 'Чтение файлов', file_edit: 'Изменение файлов',
  review: 'Проверка результата', read_goal: 'Чтение цели', list_peers: 'Просмотр участников',
  ...Object.fromEntries([...memoryPermissions, ...researchPermissions, ...personalPermissions]
    .map(({ id, label }) => [id, label])),
};

function settingText(key: string, value: unknown) {
  if (Array.isArray(value)) {
    const labels = key === 'permissions' ? value.map(id => permissionNames[id] ?? 'Другое право') : value;
    return labels.join(', ') || 'нет';
  }
  return typeof value === 'string' || typeof value === 'number' ? value : 'не задано';
}

export function ExistingAgentForm(props: ComponentProps<typeof AgentForm> & { agent: GraphAgent }) {
  const [base, setBase] = useState<{ agent: GraphAgent; isEntry?: boolean }>();
  const current = { agent: props.agent, isEntry: props.isEntry };
  const draft = base ?? current;
  const conflict = Boolean(base && JSON.stringify(base) !== JSON.stringify(current));
  const [reset, setReset] = useState(0);
  function reload() {
    setBase(undefined);
    setReset((value) => value + 1);
  }
  return (
    <div
      onChangeCapture={() => {
        if (!base) setBase(current);
      }}
    >
      {conflict && (
        <section className="notice warning" role="alert">
          <strong>Профиль изменён на службе</strong>
          <p>Ваш ввод остался в форме. Сохранение приостановлено.</p>
          <details>
            <summary>Сравнить с текущими настройками</summary>
            <dl>
              {Object.keys(profileLabels)
                .filter((key) => JSON.stringify(draft.agent[key]) !== JSON.stringify(props.agent[key]))
                .map((key) => (
                  <div key={key}>
                    <dt>{profileLabels[key]}</dt>
                    <dd>Было · {settingText(key, draft.agent[key])}</dd>
                    <dd>На службе · {settingText(key, props.agent[key])}</dd>
                  </div>
                ))}
            </dl>
            {JSON.stringify(draft.agent.route) !== JSON.stringify(props.agent.route) && (
              <p>Изменилось подключение или модель агента.</p>
            )}
            {draft.isEntry !== props.isEntry && <p>Изменилась входная вершина.</p>}
          </details>
          <button type="button" onClick={reload}>
            Сбросить ввод и загрузить профиль
          </button>
        </section>
      )}
      <AgentForm
        {...props}
        {...draft}
        dirty={Boolean(base)}
        resetDraft={conflict ? undefined : reload}
        key={JSON.stringify([draft, reset])}
        editable={props.editable && !conflict}
        onSave={async (...args) => {
          if (conflict) return;
          const saved = await props.onSave(...args);
          if (saved) reload();
          return saved;
        }}
      />
    </div>
  );
}

export function AgentForm({
  project,
  llm,
  active,
  agent,
  isEntry,
  personal,
  editable,
  onSave,
  onClose,
  dirty,
  resetDraft,
  openModel,
}: {
  openModel?: boolean;
  dirty?: boolean;
  resetDraft?: () => void;
  project: ProjectResource;
  llm: LlmOperations;
  active: boolean;
  agent?: GraphAgent;
  isEntry?: boolean;
  personal?: boolean;
  editable: boolean;
  onSave: (
    event: FormEvent<HTMLFormElement>,
    value: RouteSelection,
    effort?: string,
    agent?: GraphAgent,
  ) => Promise<KernelGraph | undefined> | undefined;
  onClose?: () => void;
}) {
  const [tab, setTab] = useState('Профиль');
  useEffect(() => {
    if (openModel) setTab('Модель');
  }, [openModel]);
  const [scope, setScope] = useState('keep');
  const [folders, setFolders] = useState(agent?.fileRoots?.filter((path) => path !== '.').join('\n') ?? '');
  const invalidScope = scope === 'folders' && !parseDirectories(folders);
  const scopeLabel =
    !agent || !Object.hasOwn(agent, 'fileRoots') || agent.fileRoots?.includes('.')
      ? 'Весь проект'
      : agent.fileRoots?.length
        ? agent.fileRoots.join(', ')
        : 'Нет доступа';
  const [effort, setEffort] = useState(agent?.route?.effort);
  const picker = useVertexRoute(llm, active, {
    connectionId: agent?.route?.connectionId ?? '',
    model: agent?.route?.model ?? (agent?.route?.connectionId ? agent?.model : '') ?? '',
  });
  return (
    <form
      className="graph-form agent-profile"
      onInvalid={(event) => {
        const field = event.target as HTMLInputElement;
        const pane = field.closest<HTMLElement>('[data-tab]')?.dataset.tab;
        if (pane) {
          setTab(pane);
          requestAnimationFrame(() => field.focus());
        }
      }}
      onSubmit={(event) => {
        event.preventDefault();
        if (invalidScope) {
          setTab('Доступ');
          return;
        }
        if (editable && picker.valid) onSave(event, picker.value, effort, agent);
      }}
    >
      <div className="profile-tabs" role="group" aria-label="Раздел настроек агента">
        {['Профиль', 'Модель', 'Доступ', 'Инструменты', 'Память'].map((item) => (
          <button type="button" key={item} aria-pressed={tab === item} onClick={() => setTab(item)}>
            {item}
          </button>
        ))}
      </div>
      <div data-tab="Профиль" hidden={tab !== 'Профиль'}>
        <label>
          Имя агента <input name="name" required maxLength={100} defaultValue={agent?.name} />
        </label>
        <label>
          Роль в команде
          <input
            name="description"
            defaultValue={typeof agent?.description === 'string' ? agent.description : ''}
          />
        </label>
        <label>
          Инструкции <textarea name="instructions" defaultValue={agent?.instructions} />
        </label>
        <label className="checkbox">
          <input type="checkbox" name="entry" defaultChecked={isEntry} disabled={isEntry} />
          <span>Начинает новые поручения<small>С этого агента начинается работа графа.</small></span>
        </label>
        {!personal && (
          <label className="task-limit">
            Лимит одновременных поручений
            <input
              type="number"
              required
              name="taskLimit"
              min={0}
              step={1}
              defaultValue={typeof agent?.taskLimit === 'number' ? agent.taskLimit : 1}
            />
            <small>При нуле агент не принимает новые поручения.</small>
          </label>
        )}
      </div>
      <div data-tab="Модель" hidden={tab !== 'Модель'}>
        <h3>Подключение и модель</h3>
        <VertexRouteFields picker={picker} effort={effort} onEffortChange={setEffort} />
        <p className="profile-note">Смена модели сохраняет права агента и доступ к инструментам.</p>
        {!agent?.route?.connectionId && agent?.model && (
          <p className="field-note">Прежняя модель без подключения: {agent.model}</p>
        )}
      </div>
      <div data-tab="Доступ" hidden={tab !== 'Доступ'}>
        {!personal && (
          <>
            <label className="checkbox">
              <input
                type="checkbox"
                name="permissions"
                value="file_tree"
                defaultChecked={agent?.permissions?.includes('file_tree')}
              />{' '}
              <span>Просматривать каталоги<small>Папки и имена файлов рабочей копии.</small></span>
            </label>
            <label className="checkbox">
              <input
                type="checkbox"
                name="permissions"
                value="file_read"
                defaultChecked={agent?.permissions?.includes('file_read')}
              />{' '}
              <span>Читать файлы проекта<small>С правилами AGENTS.md и выбранными навыками.</small></span>
            </label>
            <label className="checkbox">
              <input
                type="checkbox"
                name="permissions"
                value="file_edit"
                defaultChecked={agent?.permissions?.includes('file_edit')}
              />{' '}
              <span>Изменять файлы<small>В рабочей копии запуска.</small></span>
            </label>
            <label className="checkbox">
              <input
                type="checkbox"
                name="permissions"
                value="review"
                defaultChecked={agent?.permissions?.includes('review')}
              />{' '}
              Проверять результат поручения
            </label>
            <label>
              Область файлов
              <select name="scope" value={scope} onChange={(event) => setScope(event.target.value)}>
                <option value="keep">{scopeLabel} · без изменения</option>
                <option value="none">Запретить доступ</option>
                <option value="folders">Только выбранные папки</option>
                <option value="all">Весь проект</option>
              </select>
            </label>
            {scope === 'folders' && (
              <label>
                Папки относительно корня проекта, по одной в строке
                <textarea
                  name="folders"
                  aria-invalid={Boolean(invalidScope)}
                  value={folders}
                  onChange={(event) => setFolders(event.target.value)}
                />
                {invalidScope && (
                  <small role="alert">
                    Укажите хотя бы одну папку. Абсолютные пути, точки и выход за пределы проекта недопустимы.
                  </small>
                )}
              </label>
            )}
            <ProjectSkillFields project={project} selected={agent?.skillRefs ?? []} disabled={!editable} />
          </>
        )}
      </div>
      <div data-tab="Инструменты" hidden={tab !== 'Инструменты'}>
        <section className="tool-permissions">
          <h3>Поиск и внешние источники</h3>
          {researchPermissions.map(({ id, label }) => (
            <label key={id} className="checkbox">
              <input
                type="checkbox"
                name="permissions"
                value={id}
                defaultChecked={agent?.permissions?.includes(id)}
              />{' '}
              {label}
            </label>
          ))}
        </section>
        <VertexMcp project={project} agent={agent} active={active} />
        <label className="checkbox">
          <input
            type="checkbox"
            name="permissions"
            value="read_goal"
            defaultChecked={agent?.permissions?.includes('read_goal')}
          />{' '}
          Читать цель
        </label>
        <label className="checkbox">
          <input
            type="checkbox"
            name="permissions"
            value="list_peers"
            defaultChecked={agent?.permissions?.includes('list_peers')}
          />{' '}
          Читать соседей
        </label>
      </div>
      <div data-tab="Память" hidden={tab !== 'Память'}>
        <h3>{personal ? "Личная память" : "Память проекта"}</h3>
        <p className="field-note">Управляйте доступом агента к сохранённым записям.</p>
        {memoryPermissions.map(({ id, label }) => (
          <label key={id} className="checkbox">
            <input
              type="checkbox"
              name="permissions"
              value={id}
              defaultChecked={agent?.permissions?.includes(id)}
            />{' '}
            {label}
          </label>
        ))}
        <p className="profile-note">Отключение доступа сохраняет существующие записи.</p>
        {personal &&
          personalPermissions.map(({ id, label }) => (
            <label key={id} className="checkbox">
              <input
                type="checkbox"
                name="permissions"
                value={id}
                defaultChecked={agent?.permissions?.includes(id)}
              />{' '}
              {label}
            </label>
          ))}
      </div>
      {!picker.valid && tab !== 'Модель' && (
        <p className="field-note">Проверьте подключение в разделе «Модель».</p>
      )}
      <div className="project-toolbar">
        {agent && <>
          <span role="status" className={dirty ? 'profile-dirty' : 'field-note'}>{dirty ? 'Есть несохранённые изменения' : 'Изменений нет'}</span>
          <button type="button" className="link-button" disabled={!dirty || !resetDraft} onClick={resetDraft}>Сбросить</button>
        </>}
        <button className="primary" type="submit" disabled={!editable || !picker.valid || (!!agent && !dirty)}>
          {agent ? 'Сохранить' : 'Добавить вершину'}
        </button>
        {onClose && (
          <button type="button" onClick={onClose}>
            Отмена
          </button>
        )}
      </div>
    </form>
  );
}
