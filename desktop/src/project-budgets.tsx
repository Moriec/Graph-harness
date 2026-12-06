import { useEffect, useId, useState } from 'react';
import type { FormEvent } from 'react';
import { errorMessage } from './llm';
import type { BudgetView } from './llm';
import type { KernelRun, ProjectResource } from './project-api';

export function ProjectBudgets({ project, ready, runs }: {
  project: ProjectResource; ready: boolean; runs: KernelRun[];
}) {
  const [runId, setRunId] = useState('');
  return <section className="surface graph-form" aria-label="Бюджет запросов к моделям">
    <h3>Бюджет запросов к моделям</h3>
    <p className="field-note">Настройте общий бюджет проекта и бюджет каждого запуска. Для личного пространства достаточно общего бюджета.</p>
    {runs.length > 0 && <label>Область бюджета <select value={runId} onChange={(event) => setRunId(event.target.value)}>
      <option value="">Весь проект</option>
      {[...runs].reverse().map(({ id, goal }) => <option key={id} value={id}>{goal} · {id}</option>)}
    </select></label>}
    <BudgetForm key={runId} project={project} runId={runId || null} ready={ready} />
  </section>;
}

export function BudgetForm({ project, runId, ready, onSaved }: {
  project: ProjectResource; runId: string | null; ready: boolean; onSaved?: () => void;
}) {
  const moneyHint = useId();
  const [view, setView] = useState<BudgetView | null>();
  const [tokens, setTokens] = useState('');
  const [currency, setCurrency] = useState('');
  const [money, setMoney] = useState('');
  const [unlimited, setUnlimited] = useState(false);
  const [pending, setPending] = useState(false);
  const [message, setMessage] = useState('');
  const [error, setError] = useState('');
  const [revision, setRevision] = useState(0);

  useEffect(() => {
    if (!ready) return;
    let active = true;
    setView(undefined);
    void project.readBudget(runId).then((next) => {
      if (!active) return;
      setView(next);
      setTokens(next?.policy.tokenLimit?.toString() ?? '');
      const amount = next?.policy.moneyLimit;
      setCurrency(amount?.currency ?? '');
      setMoney(amount ? String(amount.amountMicros / 1_000_000) : '');
      setUnlimited(!!next && next.policy.tokenLimit === null && next.policy.moneyLimit === null);
      setError('');
    }, (failure: unknown) => {
      if (active) setError(errorMessage(failure, 'Не удалось прочитать бюджет.'));
    });
    return () => { active = false; };
  }, [project, runId, ready, revision]);

  async function save(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!ready || pending || view === undefined) return;
    const tokenLimit = tokens ? Number(tokens) : null;
    const micros = money ? Math.round(Number(money) * 1_000_000) : null;
    const invalidTokens = tokenLimit !== null && (!/^\d+$/.test(tokens) || !Number.isSafeInteger(tokenLimit));
    const invalidMoney = micros !== null && (!/^\d+(?:\.\d{1,6})?$/.test(money) || !Number.isSafeInteger(micros)
      || !/^[A-Z]{3}$/.test(currency));
    if (!unlimited && (invalidTokens || invalidMoney || tokenLimit === null && micros === null)) {
      setError('Укажите лимит токенов или сумму и валюту, либо явно разрешите работу без лимита.');
      return;
    }
    setError('');
    setMessage('');
    setPending(true);
    try {
      await project.saveBudget(runId, { expectedVersion: view?.policy.expectedVersion ?? 0,
        tokenLimit: unlimited ? null : tokenLimit,
        moneyLimit: unlimited || micros === null ? null : { currency, amountMicros: micros } });
      setMessage('Бюджет сохранён.');
      setRevision((value) => value + 1);
      onSaved?.();
    } catch (failure) {
      setError(errorMessage(failure, 'Не удалось сохранить бюджет. Обновите значения перед повтором.'));
    } finally {
      setPending(false);
    }
  }

  return <form className="graph-form" onSubmit={(event) => void save(event)}>
    {view === null && <p className="field-note">Политика пока не задана.</p>}
    {view?.policy.tokenLimit !== null && view?.policy.tokenLimit !== undefined &&
      <p>Осталось токенов {view.remaining.tokens ?? 'нет данных'} из {view.policy.tokenLimit}</p>}
    {view?.policy.moneyLimit && <p>Осталось {view.remaining.money === null ? 'нет данных' : view.remaining.money / 1_000_000}
      {' '}{view.policy.moneyLimit.currency}</p>}
    <label className="checkbox">
      <input type="checkbox" checked={unlimited} onChange={(event) => setUnlimited(event.target.checked)} /> Разрешить работу без лимита
    </label>
    <fieldset className="comparison-fieldset graph-form" disabled={unlimited || !ready || view === undefined || pending}>
      <label>Лимит токенов <input inputMode="numeric" value={tokens} onChange={(event) => setTokens(event.target.value)} /></label>
      <label>Лимит расходов <input inputMode="decimal" placeholder="Например, 2.50" aria-describedby={moneyHint}
        value={money} onChange={(event) => setMoney(event.target.value)} /></label>
      <p className="field-note" id={moneyHint}>Введите сумму в валюте тарифа, например 10 или 2.50. Можно указать до шести цифр после точки. Оставьте поле пустым, если ограничиваете только токены.</p>
      {money && <label>Валюта лимита расходов
        <input required maxLength={3} placeholder="Например, USD" value={currency}
          onChange={(event) => setCurrency(event.target.value.toUpperCase())} />
        <span className="field-note">Введите код валюты тарифа модели, например USD для долларов США.</span>
      </label>}
    </fieldset>
    <div className="project-toolbar">
      <button type="submit" disabled={!ready || pending || view === undefined}>Сохранить бюджет</button>
      <button type="button" disabled={!ready || pending} onClick={() => { setMessage(''); setRevision((value) => value + 1); }}>Перечитать</button>
    </div>
    {error && <p className="notice error" role="alert">{error}</p>}
    {message && <p role="status">{message}</p>}
  </form>;
}
