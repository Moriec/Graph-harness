import { presetDisplayName } from './preset-name';
import { useEffect, useState } from 'react';
import type { FormEvent } from 'react';
import { errorMessage } from './llm';
import type {
  ComparisonInput, ComparisonLabel, ComparisonPlan, ComparisonReport, ComparisonResult, ComparisonSide,
  ComparisonSummary, KernelPreset, ProjectApi, ProjectResource,
} from './project-api';

interface Props {
  service: ProjectApi;
  project: ProjectResource;
  ready: boolean;
  suggestedBase?: string | null;
  onOpenRun: (side: ComparisonSide) => void;
}

const format = new Intl.NumberFormat('ru-RU');
const outcomeLabels: Record<string, string> = {
  pending: 'Ожидает проверки',
  passed: 'Пройдено',
  failed: 'Условие не выполнено',
  unavailable: 'Стенд недоступен',
  budget_exhausted: 'Достигнут лимит',
  budget_policy_missing: 'Лимиты не подтверждены шлюзом',
  completed: 'Ход завершён',
  running: 'В работе',
  open: 'Идёт голосование',
  accepted: 'Принято',
  returned: 'На доработке',
  replaced: 'Раунд заменён',
  invalidated: 'Допуск отозван',
  applied: 'Патч применён',
  applying: 'Патч применяется',
  conflict: 'Конфликт применения',
  unknown: 'Исход неизвестен',
};

function label(state: string | null) {
  return state ? outcomeLabels[state] ?? state : 'Ожидается';
}

function presetLabel(preset: ComparisonLabel, presets: KernelPreset[]) {
  return `${presetDisplayName(preset.name, preset.selection.presetId, presets)} · версия ${preset.selection.version}`;
}

function measured(value: number | null, measuredTurns: number, turns: number) {
  return value == null ? 'Нет данных' : `${format.format(value)} (${measuredTurns}/${turns} ходов)`;
}

function duration(milliseconds: number | null | undefined) {
  if (milliseconds == null || !Number.isSafeInteger(milliseconds) || milliseconds < 0) return 'Нет данных';
  if (milliseconds < 1000) return `${format.format(milliseconds)} мс`;
  const seconds = Math.floor(milliseconds / 1000);
  const minutes = Math.floor(seconds / 60);
  if (minutes === 0) return `${format.format(seconds)} с`;
  if (minutes < 60) return `${format.format(minutes)} мин ${seconds % 60} с`;
  return `${format.format(Math.floor(minutes / 60))} ч ${minutes % 60} мин`;
}

function ComparisonSideReport({ title, result, side, criteria, currency, onOpenRun }: {
  title: string;
  result: ComparisonResult;
  side: ComparisonSide;
  criteria: Record<string, string>;
  currency: string | null | undefined;
  onOpenRun: (side: ComparisonSide) => void;
}) {
  const { usage, costMicros } = result;
  const cost = typeof costMicros === 'number' && Number.isSafeInteger(costMicros) && costMicros >= 0
    && currency && /^[A-Z]{3}$/.test(currency)
    ? new Intl.NumberFormat('ru-RU', { style: 'currency', currency, currencyDisplay: 'code', maximumFractionDigits: 6 })
      .format(costMicros / 1_000_000)
    : 'Неизвестна';
  return <section className="surface graph-form comparison-result" aria-label={title}>
    <h4>{title}</h4>
    <p><strong>{result.observations.filter(item => item.status === 'passed').length} из {Object.keys(criteria).length}</strong> условий пройдено</p>
    <p>Стоимость · {cost}</p>
    <ul className="comparison-observations">{result.observations.map((observation) => <li key={observation.criterionId}>
      <strong>{criteria[observation.criterionId] ?? 'Критерий недоступен'}</strong>
      <p>{label(observation.status)}</p>
      {observation.observation && <p>{observation.observation}</p>}
      {observation.artifactRef && <p className="field-note">Отчёт {observation.artifactRef}</p>}
    </li>)}</ul>
    <details><summary>Подробные метрики</summary>
      <dl className="comparison-stats">
        <dt>Работа сессий</dt><dd>{duration(result.workMs)}</dd>
        <dt>Ожидание сессий</dt><dd>{duration(result.waitMs)}</dd>
        {result.turnTiming && <><dt>Измеренные ходы</dt><dd>{duration(result.turnTiming.durationMs)} ({result.turnTiming.measuredTurns}/{result.turnTiming.tracedTurns} в трассе)</dd></>}
        <dt>Ходы через шлюз</dt><dd>{format.format(usage.gatewayTurns)}</dd>
        <dt>Модели</dt><dd>{usage.models.length ? usage.models.join(', ') : 'Нет данных'}</dd>
        <dt>Входные токены</dt><dd>{measured(usage.inputTokens, usage.measuredInput, usage.gatewayTurns)}</dd>
        <dt>Из кэша</dt><dd>{measured(usage.cachedInputTokens, usage.measuredCachedInput, usage.gatewayTurns)}</dd>
        <dt>Выходные токены</dt><dd>{measured(usage.outputTokens, usage.measuredOutput, usage.gatewayTurns)}</dd>
        <dt>Бюджет</dt><dd>{result.budgetState === 'registered' ? 'Подтверждён' : 'Ожидает подтверждения шлюзом'}</dd>
        {result.turnState && <><dt>Последний ход</dt><dd>{label(result.turnState)}</dd></>}
        <dt>Голосование</dt><dd>{label(result.reviewState)}</dd>
        {result.application && <><dt>Применение</dt><dd>{label(result.application.state)}</dd></>}
      </dl>
      <p className="field-note">Время работы суммируется по сессиям.</p>
    </details>
    <div><button type="button" onClick={() => onOpenRun(side)}>Разговор этой команды</button></div>
  </section>;
}

export function ProjectComparison({ service, project, ready, suggestedBase, onOpenRun }: Props) {
  const [presets, setPresets] = useState<KernelPreset[]>([]);
  const [saved, setSaved] = useState<ComparisonSummary[]>([]);
  const [leftId, setLeftId] = useState('');
  const [rightId, setRightId] = useState('');
  const [leftVersion, setLeftVersion] = useState('1');
  const [rightVersion, setRightVersion] = useState('1');
  const [goal, setGoal] = useState('Исправить двойную отправку формы');
  const [base, setBase] = useState(suggestedBase ?? '');
  const [conditions, setConditions] = useState('Один POST при двойном Enter или клике\nИндикатор ожидания\nПовтор после ошибки');
  const [materials, setMaterials] = useState('');
  const [tokens, setTokens] = useState('2048');
  const [preview, setPreview] = useState<{ plan: ComparisonPlan; input: ComparisonInput }>();
  const [report, setReport] = useState<ComparisonReport>();
  const [selected, setSelected] = useState('');
  const [pending, setPending] = useState(false);
  const [error, setError] = useState('');

  useEffect(() => {
    if (!ready) return;
    let active = true;
    void Promise.all([service.presets(), project.comparisons()]).then(
      ([items, pairs]) => {
        if (!active) return;
        setPresets(items);
        setSaved(pairs);
      },
      (failure: unknown) => { if (active) setError(errorMessage(failure, 'Не удалось прочитать сравнения или пресеты.')); },
    );
    return () => { active = false; };
  }, [ready, service, project]);

  useEffect(() => {
    if (suggestedBase) setBase((current) => current || suggestedBase);
  }, [suggestedBase]);

  const left = presets.find((preset) => preset.id === leftId);
  const right = presets.find((preset) => preset.id === rightId);

  async function action(run: () => Promise<void>, fallback: string) {
    if (pending || !ready) return;
    setError('');
    setPending(true);
    try {
      await run();
    } catch (failure) {
      setError(errorMessage(failure, fallback));
    } finally {
      setPending(false);
    }
  }

  function showPreview(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!left || !right) return;
    const checks = conditions.split(/\r?\n/).map((text) => text.trim()).filter(Boolean);
    const perSide = Number(tokens);
    if (!checks.length || !Number.isSafeInteger(perSide) || perSide < 1 || perSide > Math.floor(Number.MAX_SAFE_INTEGER / 2)) {
      setError('Укажите обязательные условия и целочисленный лимит токенов.');
      return;
    }
    const input: ComparisonInput = {
      commandId: crypto.randomUUID(),
      left: { presetId: left.id, version: Number(leftVersion) },
      right: { presetId: right.id, version: Number(rightVersion) },
      scenario: {
        goal: goal.trim(),
        base: base.trim(),
        standVersion: 'gh16-form-v1',
        initialContext: materials.split(/\r?\n/).map((text) => text.trim()).filter(Boolean),
        criteria: checks.map((expected, index) => ({ id: `check-${index + 1}`, expected, method: 'Chromium' })),
      },
      perSide: { tokens: perSide },
    };
    void action(async () => setPreview({ plan: await project.previewComparison(input), input }), 'Не удалось подготовить сравнение.');
  }

  function start() {
    if (!preview) return;
    void action(async () => {
      const pair = await project.startComparison(preview.input);
      setPreview(undefined);
      setSelected(pair.id);
      setReport(undefined);
      setSaved((pairs) => pairs.some(({ id }) => id === pair.id) ? pairs : [{
        id: pair.id, goal: pair.plan.scenario.goal, left: pair.plan.left, right: pair.plan.right,
      }, ...pairs]);
      setReport(await project.comparison(pair.id));
    }, 'Не удалось запустить пару или прочитать результат.');
  }

  function registerBudget() {
    if (!report) return;
    const { comparison } = report;
    void action(async () => {
      await project.registerComparisonBudget(comparison.left.runId);
      setReport(await project.comparison(comparison.id));
    }, 'Не удалось сохранить бюджеты сравнения.');
  }

  function readReport(id: string) {
    if (!id) {
      setSelected('');
      setReport(undefined);
      return;
    }
    setSelected(id);
    if (report?.comparison.id !== id) setReport(undefined);
    void action(async () => setReport(await project.comparison(id)), 'Не удалось прочитать отчёт.');
  }

  return <section className="graph-form" aria-label="Сравнение пресетов">
    <h3>Сравнение пресетов</h3>
    <form className="surface graph-form" onInvalidCapture={event => {
      const details = (event.target as HTMLElement).closest('details');
      if (details) details.open = true;
    }} onSubmit={showPreview} onChange={() => { setPreview(undefined); setError(''); }}>
      <fieldset className="comparison-fieldset graph-form" disabled={!ready || pending}>
        <legend>Две команды, одна задача</legend>
        <p className="field-note">Обе команды получат одинаковые условия. На учебном стенде Chromium проверяет форму отправки.</p>
        <div className="comparison-columns">
          <div className="graph-form">
            <label>Первый пресет <select aria-label="Первый пресет" required value={leftId} onChange={(event) => {
              const next = presets.find((preset) => preset.id === event.target.value);
              setLeftId(event.target.value);
              setLeftVersion(String(next?.version ?? 1));
            }}>
              <option value="">Выберите пресет</option>
              {presets.map((preset) => <option key={preset.id} value={preset.id}>{presetDisplayName(preset.name, preset.id, presets)}</option>)}
            </select></label>
          </div>
          <div className="graph-form">
            <label>Второй пресет <select aria-label="Второй пресет" required value={rightId} onChange={(event) => {
              const next = presets.find((preset) => preset.id === event.target.value);
              setRightId(event.target.value);
              setRightVersion(String(next?.version ?? 1));
            }}>
              <option value="">Выберите пресет</option>
              {presets.map((preset) => <option key={preset.id} value={preset.id}>{presetDisplayName(preset.name, preset.id, presets)}</option>)}
            </select></label>
          </div>
        </div>
        <label>Цель <input value={goal} onChange={(event) => setGoal(event.target.value)} required maxLength={1000} /></label>
        <label>Обязательные условия, по одному на строку
          <textarea value={conditions} onChange={(event) => setConditions(event.target.value)} required rows={3} />
        </label>
        <details open={suggestedBase ? undefined : true}>
          <summary>Настройки сравнения</summary>
          <div className="graph-form">
            <label>Git-коммит <input value={base} placeholder="Полный хеш коммита" onChange={(event) => setBase(event.target.value)}
              pattern="[0-9a-fA-F]{40}|[0-9a-fA-F]{64}" required /></label>
            <label>Версия первого пресета <input type="number" min={1} max={left?.version} required value={leftVersion}
              onChange={(event) => setLeftVersion(event.target.value)} /></label>
            <label>Версия второго пресета <input type="number" min={1} max={right?.version} required value={rightVersion}
              onChange={(event) => setRightVersion(event.target.value)} /></label>
            <label>Общий исходный контекст
              <textarea value={materials} onChange={(event) => setMaterials(event.target.value)} rows={2} />
            </label>
            <label>Лимит токенов на попытку <input type="number" min={1} required value={tokens}
              onChange={(event) => setTokens(event.target.value)} /></label>
          </div>
        </details>
        <div><button type="submit">Предпросмотр сравнения</button></div>
      </fieldset>
    </form>
    {preview && <section className="surface graph-form" aria-label="План сравнения">
      <h4>План сравнения</h4>
      <p>{presetLabel(preview.plan.left, presets)} · {presetLabel(preview.plan.right, presets)}</p>
      <p>{preview.plan.scenario.goal}</p>
      <p>{format.format(preview.plan.perSide.tokens ?? 0)} токенов на сторону, {format.format(preview.plan.total.tokens ?? 0)} суммарно</p>
      <div><button type="button" className="primary" disabled={!ready || pending} onClick={start}>Создать два запуска</button></div>
    </section>}
    {saved.length > 0 && <div className="project-toolbar">
      <label>Сохранённое сравнение <select value={selected} disabled={!ready || pending}
        onChange={(event) => readReport(event.target.value)}>
        <option value="">Выберите сравнение</option>
        {saved.map((pair, index) => <option key={pair.id} value={pair.id}>{pair.goal} · {pair.left.name} / {pair.right.name} · сравнение {index + 1}</option>)}
      </select></label>
      <button type="button" disabled={!ready || pending || !selected} onClick={() => readReport(selected)}>Обновить отчёт</button>
      {report?.left.budgetState === 'registration_required' && <button type="button" disabled={!ready || pending}
        onClick={registerBudget}>Сохранить бюджеты двух запусков</button>}
    </div>}
    {report && <div className="comparison-columns">
      <ComparisonSideReport title={presetLabel(report.comparison.plan.left, presets)} result={report.left} side={report.comparison.left}
        criteria={Object.fromEntries(report.comparison.plan.scenario.criteria.map(({ id, expected }) => [id, expected]))}
        currency={report.comparison.plan.perSide.currency} onOpenRun={onOpenRun} />
      <ComparisonSideReport title={presetLabel(report.comparison.plan.right, presets)} result={report.right} side={report.comparison.right}
        criteria={Object.fromEntries(report.comparison.plan.scenario.criteria.map(({ id, expected }) => [id, expected]))}
        currency={report.comparison.plan.perSide.currency} onOpenRun={onOpenRun} />
    </div>}
    {error && <p className="notice error" role="alert">{error}</p>}
  </section>;
}
