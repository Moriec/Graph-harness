import { useMemo, useRef, useState } from 'react';
import type { FormEvent } from 'react';
import type { KernelRun, KernelSnapshot, KernelTask, ProjectResource } from './project-api';
import { errorMessage } from './llm';
import { canDevelop, delegationTeam, singleDevelopers } from './delegation-api';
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
  const [developerId, setDeveloperId] = useState('');
  const [testerId, setTesterId] = useState('');
  const team = useMemo(() => delegationTeam(snapshot.graph, developerId, testerId), [snapshot.graph, developerId, testerId]);
  const [mode, setMode] = useState<'team' | 'single' | 'publish'>(team.preferred ? 'team' : 'single');
  const delegated = mode !== 'publish';
  const developers = mode === 'team' ? team.developers : singleDevelopers(snapshot.graph.agents);
  const developer = mode === 'team' ? team.developer : developers.find(agent => agent.id === developerId) ?? developers[0];
  const configured = mode === 'team' ? !team.problems.length : developer && canDevelop(developer);
  const [checkScript, setCheckScript] = useState('');
  const [tokens, setTokens] = useState('');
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
      if (delegated) {
        const script = checkScript.trim();
        if (!developer || !configured) throw Error('Настройте участников поручения.');
        if (mode === 'single' && !script) throw Error('Укажите команду проверки.');
        const tokenLimit = tokens ? Number(tokens) : null;
        if (tokenLimit !== null && (!/^\d+$/.test(tokens) || !Number.isSafeInteger(tokenLimit) || tokenLimit < 1))
          throw Error('Введите положительное целое число токенов.');
        if (!await api.readBudget(null)) {
          setNeedsProjectBudget(true);
          return;
        }
        const options = mode === 'team'
          ? { dispatcherId: team.dispatcher!.id, testerId: team.tester!.id, ...(script && { checkScript: script }) }
          : { checkScript: script };
        const key = JSON.stringify([goal, result, developer.id, options, tokenLimit]);
        if (delegation.current?.key !== key)
          delegation.current = { key, createId: crypto.randomUUID(), startId: crypto.randomUUID() };
        const { createId, startId } = delegation.current;
        const run = await api.startRun(createId, goal, [result]);
        if (!await api.readBudget(run.id))
          await api.saveBudget(run.id, { expectedVersion: 0, tokenLimit, moneyLimit: null });
        const started = await api.startDelegation(run.id, { commandId: startId, agentId: developer.id, ...options });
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
      setError(errorMessage(failure, delegated ? 'Не удалось запустить поручение.' : 'Не удалось опубликовать поручение.'));
    } finally {
      pendingRef.current = false;
      setPending(false);
    }
  }
  const commandField = <label>Команда проверки (Bash)
    <textarea name="checkScript" required={mode === 'single'} maxLength={4000} value={checkScript}
      onChange={event => setCheckScript(event.target.value)} />
  </label>;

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
                setMode(event.target.value as 'team' | 'single' | 'publish');
                setError('');
              }}>
                {(mode === 'team' || snapshot.graph.agents.length >= 3) && <option value="team">Поручить команде графа</option>}
                <option value="single">Поручить одному исполнителю с проверкой</option>
                <option value="publish">Только опубликовать на доске</option>
              </select>
            </label>
            <label>
              {delegated ? 'Цель работы' : 'Название'}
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
            {delegated ? <>
              {mode === 'team' && <p><strong>Диспетчер</strong> · {team.dispatcher?.name ?? 'Входной агент не выбран'}</p>}
              <label>{mode === 'team' ? 'Разработчик' : 'Исполнитель'}
                <select name="developer" required value={developer?.id ?? ''} onChange={event => {
                  setDeveloperId(event.target.value);
                  setTesterId('');
                }}>
                  {!developer && <option value="">Нет настроенного исполнителя</option>}
                  {developers.map(agent => <option key={agent.id} value={agent.id}>{agent.name}</option>)}
                </select>
              </label>
              {mode === 'team' && <>
                <label>Тестировщик
                  <select name="tester" required value={team.tester?.id ?? ''} onChange={event => setTesterId(event.target.value)}>
                    {!team.tester && <option value="">Выберите третью вершину</option>}
                    {team.testers.map(agent => <option key={agent.id} value={agent.id}>{agent.name}</option>)}
                  </select>
                </label>
                {team.problems.length > 0 && <div className="notice">
                  {team.problems.map(problem => <p key={problem}>{problem}</p>)}
                  <button type="button" onClick={onGraph}>Открыть граф</button>
                </div>}
              </>}
              {mode === 'single' && !configured && <p className="notice">Выберите подключение и модель в настройках агента,
                разрешите чтение и изменение файлов. <button type="button" onClick={onGraph}>Открыть граф</button></p>}
              {mode === 'team' ?
                <p className="field-note">{checkScript.trim() ? 'В изолированной копии будет выполнена ваша команда проверки.'
                  : 'Тестировщик подберёт команду и запустит проверку в изолированной копии проекта.'}</p>
              : <>{commandField}
                <p className="field-note">Команда выполняется в контейнере без сети. Рабочая копия доступна для чтения,
                  временные файлы можно писать в /tmp. При ненулевом коде выхода у разработчика есть одна попытка доработки.</p>
              </>}
              <details>
                <summary>Дополнительно</summary>
                {mode === 'team' && commandField}
                <label>Лимит токенов запуска
                  <input name="runTokens" inputMode="numeric" pattern="[0-9]+" placeholder="Бюджет проекта"
                    value={tokens} onChange={event => setTokens(event.target.value)} />
                </label>
                <small>Оставьте поле пустым, чтобы использовать общий бюджет проекта.</small>
              </details>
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
              <button className="primary" type="submit" disabled={delegated && (!configured || !snapshot.graph.entryAgentId || needsProjectBudget)}>
                {delegated ? pending ? 'Запуск…' : 'Поручить и начать' : pending
                  ? 'Публикация…'
                  : createRun
                    ? 'Создать поручение'
                    : 'Опубликовать поручение'}
              </button>
            </div>
          </fieldset>
        </form>
      )}
      {delegated && needsProjectBudget && <section>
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
