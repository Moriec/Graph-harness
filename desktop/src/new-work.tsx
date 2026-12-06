import { useRef, useState } from 'react';
import type { FormEvent } from 'react';
import type { KernelRun, KernelSnapshot, KernelTask, ProjectResource } from './project-api';
import { errorMessage } from './llm';
import { canDevelop } from './delegation-api';
import { BudgetForm } from './project-budgets';

interface Props {
  api: ProjectResource;
  snapshot: KernelSnapshot;
  ready: boolean;
  onGraph: () => void;
  onPresets: () => void;
  onCancel: () => void;
  onPublished: (task: KernelTask) => void;
  onStarted: (run: KernelRun, sessionId: string | null) => void;
}

export function NewWork({ api, snapshot, ready, onGraph, onPresets, onCancel, onPublished, onStarted }: Props) {
  const [mode, setMode] = useState<'delegate' | 'publish'>('delegate');
  const capableAgents = snapshot.graph.agents.filter(canDevelop);
  const [developerId, setDeveloperId] = useState('');
  const developer = capableAgents.find(agent => agent.id === developerId) ?? capableAgents[0];
  const [checkScript, setCheckScript] = useState('');
  const [tokens, setTokens] = useState('64000');
  const [needsProjectBudget, setNeedsProjectBudget] = useState(false);
  const delegation = useRef<{ key: string; createId: string; startId: string } | undefined>(undefined);
  const [title, setTitle] = useState('');
  const [expected, setExpected] = useState('');
  const [author, setAuthor] = useState(snapshot.runs.at(-1)?.entrySessionId ?? '');
  const [target, setTarget] = useState('');
  const [created, setCreated] = useState<{ id: string; entrySessionId: string }>();
  const [pending, setPending] = useState(false);
  const [error, setError] = useState('');
  const pendingRef = useRef(false);
  const start = useRef<{ goal: string; id: string } | undefined>(undefined);
  const publish = useRef<{ key: string; id: string } | undefined>(undefined);
  const agentName = (id: string) => snapshot.graph.agents.find((agent) => agent.id === id)?.name ?? id;
  const sessions = snapshot.sessions.filter((session) => session.runId);
  const createRun = !author && !created;
  async function submit(event: FormEvent) {
    event.preventDefault();
    const goal = title.trim(),
      result = expected.trim();
    if (!ready || pendingRef.current || !goal || !result) return;
    pendingRef.current = true;
    setPending(true);
    setError('');
    try {
      if (mode === 'delegate') {
        const script = checkScript.trim();
        if (!developer || !script) throw Error('Выберите исполнителя и укажите команду проверки.');
        const tokenLimit = tokens ? Number(tokens) : null;
        if (tokenLimit !== null && (!/^\d+$/.test(tokens) || !Number.isSafeInteger(tokenLimit) || tokenLimit < 1))
          throw Error('Введите положительное целое число токенов.');
        if (!await api.readBudget(null)) {
          setNeedsProjectBudget(true);
          return;
        }
        const key = JSON.stringify([goal, result, developer.id, script, tokenLimit]);
        if (delegation.current?.key !== key)
          delegation.current = { key, createId: crypto.randomUUID(), startId: crypto.randomUUID() };
        const { createId, startId } = delegation.current;
        const run = await api.startRun(createId, goal, [result]);
        if (!await api.readBudget(run.id))
          await api.saveBudget(run.id, { expectedVersion: 0, tokenLimit, moneyLimit: null });
        const started = await api.startDelegation(run.id, { commandId: startId, agentId: developer.id, checkScript: script });
        onStarted(run, started.sessionId);
        return;
      }
      let runId = created?.id ?? sessions.find((session) => session.id === author)?.runId;
      let authorId = created?.entrySessionId ?? author;
      if (!runId && createRun) {
        if (start.current?.goal !== goal) start.current = { goal, id: crypto.randomUUID() };
        const run = await api.startRun(start.current.id, goal);
        setCreated(run);
        runId = run.id;
        authorId = run.entrySessionId;
      }
      if (!runId || !authorId) throw Error('Выберите разговор автора.');
      const body = {
        authorSessionId: authorId,
        title: goal,
        expectedResult: result,
        targetAgentId: target || undefined,
      };
      const key = JSON.stringify([runId, body]);
      if (publish.current?.key !== key) publish.current = { key, id: crypto.randomUUID() };
      onPublished(await api.publish(runId, { ...body, commandId: publish.current.id }));
    } catch (failure) {
      setError(errorMessage(failure, mode === 'delegate' ? 'Не удалось запустить поручение.' : 'Не удалось опубликовать поручение.'));
    } finally {
      pendingRef.current = false;
      setPending(false);
    }
  }
  return (
    <section className="work-section new-work">
      <h2 tabIndex={-1}>Новое поручение</h2>
      {!snapshot.graph.entryAgentId && !sessions.length ? (
        <>
          <p>Добавьте первого агента в граф или выберите готовую команду. Этот агент начнёт разговор по вашему поручению.</p>
          <div className="actions">
            <button className="primary" onClick={onGraph}>
              Добавить агента в граф
            </button>
            <button onClick={onPresets}>Выбрать готовую команду</button>
          </div>
        </>
      ) : (
        <form className="graph-form" onSubmit={submit}>
          <fieldset disabled={pending || !ready}>
            <label>Действие
              <select value={mode} onChange={event => {
                setMode(event.target.value === 'delegate' ? 'delegate' : 'publish');
                setError('');
              }}>
                <option value="delegate">Запустить с проверкой</option>
                <option value="publish">Только опубликовать на доске</option>
              </select>
            </label>
            <label>
              {mode === 'delegate' ? 'Цель работы' : 'Название'}
              <input
                name="goal"
                required
                maxLength={1000}
                value={title}
                onChange={(event) => setTitle(event.target.value)}
              />
            </label>
            <label>
              Ожидаемый результат
              <textarea name="expected" required value={expected} onChange={(event) => setExpected(event.target.value)} />
            </label>
            {mode === 'delegate' ? <>
              <label>Исполнитель
                <select name="developer" required value={developer?.id ?? ''} onChange={event => setDeveloperId(event.target.value)}>
                  {!developer && <option value="">Нет настроенного исполнителя</option>}
                  {capableAgents.map(agent => <option key={agent.id} value={agent.id}>{agent.name}</option>)}
                </select>
              </label>
              {!developer && <p className="notice">Выберите подключение и модель в настройках агента,
                разрешите чтение и изменение файлов. <button type="button" onClick={onGraph}>Открыть граф</button></p>}
              <label>Команда проверки (Bash)
                <textarea name="checkScript" required maxLength={4000} value={checkScript}
                  onChange={event => setCheckScript(event.target.value)} />
              </label>
              <p className="field-note">Проверка запускается в контейнере без сети. Рабочая копия доступна для чтения,
                временные файлы можно писать в /tmp. При ошибке агент получит до 2000 символов вывода и одну попытку доработки.</p>
              <label>Лимит токенов запуска
                <input name="runTokens" inputMode="numeric" pattern="[0-9]+" value={tokens} onChange={event => setTokens(event.target.value)} />
              </label>
              <small>Пустое поле оставляет только общий бюджет проекта.</small>
            </> : <>
            {created ? (
              <p className="field-note">Работа над целью создана. Осталось опубликовать поручение.</p>
            ) : (
              <label>
                К какому разговору относится поручение?
                <select value={author} onChange={(event) => setAuthor(event.target.value)}>
                  {snapshot.graph.entryAgentId && (
                    <option value="">Начать новый разговор · {agentName(snapshot.graph.entryAgentId)}</option>
                  )}
                  {sessions.map((session) => (
                    <option key={session.id} value={session.id}>
                      {snapshot.runs.find((run) => run.id === session.runId)?.goal} ·{' '}
                      {agentName(session.agentId)} · {session.id.slice(0, 8)}
                    </option>
                  ))}
                </select>
              </label>
            )}
            <label>
              Кому поручить?
              <select value={target} onChange={(event) => setTarget(event.target.value)}>
                <option value="">Без назначения</option>
                {snapshot.graph.agents.map((agent) => (
                  <option key={agent.id} value={agent.id}>
                    {agent.name}
                  </option>
                ))}
              </select>
            </label>
            </>}
            <div className="actions">
              <button className="primary" type="submit" disabled={mode === 'delegate' && (!developer || !snapshot.graph.entryAgentId || needsProjectBudget)}>
                {mode === 'delegate' ? pending ? 'Запуск…' : 'Поручить и начать' : pending
                  ? 'Публикация…'
                  : createRun
                    ? 'Создать поручение'
                    : 'Опубликовать поручение'}
              </button>
            </div>
          </fieldset>
        </form>
      )}
      {mode === 'delegate' && needsProjectBudget && <section>
        <h3>Бюджет проекта</h3>
        <p>Перед первым запуском задайте общий бюджет этого проекта.</p>
        <BudgetForm project={api} runId={null} ready={ready} onSaved={() => setNeedsProjectBudget(false)} />
      </section>}
      {error && (
        <p className="notice error" role="alert">
          {error}
        </p>
      )}
      <button className="link-button" disabled={pending} onClick={onCancel}>
        Назад к обзору
      </button>
    </section>
  );
}
