import { useEffect, useMemo, useState } from 'react';
import { errorMessage } from './llm';
import type { Connection, Harness, ServiceTarget } from './llm';
import { observabilityApi } from './observability-api';
import type { RunCheck, RunTrace, TraceSpan, UsageSummary } from './observability-api';
import type { KernelProject, ProjectResource } from './project-api';

const numberFormat = new Intl.NumberFormat('ru-RU', { maximumFractionDigits: 4 });
const moneyFormat = new Intl.NumberFormat('ru-RU', { maximumSignificantDigits: 12 });
const dateFormat = new Intl.DateTimeFormat('ru-RU', { dateStyle: 'short', timeStyle: 'short' });
const stateNames: Record<string, string> = {
  reply: 'Ответ получен', ok: 'Выполнено', completed: 'Завершён', running: 'В работе',
  outcome_unknown: 'Результат неизвестен', permission_denied: 'Доступ запрещён',
  invalid_response: 'Некорректный ответ', tool_error: 'Ошибка инструмента', cancelled: 'Отменён',
  unsupported_route: 'Модель не настроена', deadline_exceeded: 'Истёк срок', gateway_unavailable: 'Шлюз недоступен',
  passed: 'Пройдена', failed: 'Провалена', unavailable: 'Недоступна',
};

function amount(value: number | null | undefined) {
  return value == null ? 'нет данных' : numberFormat.format(value);
}
function date(value: string | null) {
  return value ? dateFormat.format(new Date(value)) : 'нет данных';
}
function fromDay(day: string, following = false) {
  if (!day) return;
  const time = new Date(`${day}T00:00:00`);
  if (following) time.setDate(time.getDate() + 1);
  return time.toISOString();
}

function Money({ usage }: { usage: UsageSummary['summary'] | UsageSummary['summary']['byRun'][number] }) {
  return <>
    {usage.money.length ? <ul>
      {usage.money.map((entry) => <li key={`${entry.currency}:${entry.source}`}>
        <strong>{moneyFormat.format(entry.amount)} {entry.currency}</strong> · {entry.source}
      </li>)}
    </ul> : <p>Нет оценённой стоимости</p>}
    <p className="field-note">Запросов без известной цены {usage.unknownPrices} из {usage.calls}</p>
  </>;
}

function Cache({ usage }: { usage: UsageSummary['summary'] | UsageSummary['summary']['byRun'][number] }) {
  return <p>Вход из кэша {usage.cache.percentage === null ? 'нет данных' : `${amount(usage.cache.percentage)} %`}
    <span className="field-note"> · измерено {usage.cache.measured} из {usage.cache.total} вызовов</span>
  </p>;
}

function UsageTotals({ view }: { view: UsageSummary }) {
  const { summary } = view;
  return <div className="usage-overview">
    <section className="surface" aria-label="Денежный расход">
      <h3>Потрачено</h3>
      <Money usage={summary} />
      {view.gatewaySource && <p className="field-note">Источник отчёта {view.gatewaySource}</p>}
      {view.gatewayState === 'unavailable' && <p className="notice warning">Отчёт шлюза недоступен.</p>}
    </section>
    <section className="surface" aria-label="Статистика токенов">
      <h3>Использование</h3>
      <Cache usage={summary} />
      <dl className="usage-details">
        <dt>Вход</dt><dd>{amount(summary.usage.inputTokens)}</dd>
        <dt>Из кэша</dt><dd>{amount(summary.usage.cachedInputTokens)}</dd>
        <dt>Выход</dt><dd>{amount(summary.usage.outputTokens)}</dd>
      </dl>
    </section>
  </div>;
}

export function UsageDashboard({ root, target, connections }: {
  root: Harness; target: ServiceTarget; connections: Connection[];
}) {
  const api = useMemo(() => observabilityApi(root, target.id), [root, target.id]);
  const [projects, setProjects] = useState<KernelProject[]>([]);
  const labels = useMemo(() => Object.fromEntries(connections.map(({ id, label }) => [id, label])), [connections]);
  const [projectId, setProjectId] = useState('');
  const [connectionId, setConnectionId] = useState('');
  const [start, setStart] = useState('');
  const [end, setEnd] = useState('');
  const [view, setView] = useState<UsageSummary>();
  const [error, setError] = useState('');

  useEffect(() => {
    let active = true;
    void root.listKernelProjects(target.id).then(
      (items) => { if (active) setProjects(items); },
      () => undefined,
    );
    return () => { active = false; };
  }, [root, target.id]);

  useEffect(() => {
    let active = true;
    setError('');
    setView(undefined);
    if (start && end && start > end) {
      setError('Начало периода должно предшествовать концу.');
      setView(undefined);
      return;
    }
    void api.summary({
      projectId: projectId || undefined, connectionId: connectionId || undefined, from: fromDay(start), until: fromDay(end, true),
    }).then(
      (next) => { if (active) { setView(next); setError(''); } },
      (failure: unknown) => { if (active) { setView(undefined); setError(errorMessage(failure, 'Не удалось прочитать расходы.')); } },
    );
    return () => { active = false; };
  }, [api, connectionId, end, projectId, start]);

  const runIds = new Set(view?.summary.byRun.map(group => group.key));
  for (const budget of view?.summary.budgets ?? []) {
    if (budget.runId) runIds.add(budget.runId);
  }
  const runLabels = new Map([...runIds].map((id, index) => [id, 'Запуск ' + (index + 1)]));
  function budgetLabel(projectId: string | null, runId: string | null) {
    if (runId) return runLabels.get(runId);
    if (!projectId) return 'Общий';
    const project = projects.find(item => item.id === projectId);
    return project?.directory?.split(/[\\/]/).filter(Boolean).at(-1)
      || (project?.kind === 'personal' ? 'Личное пространство' : 'Проект');
  }

  return <section className="usage-dashboard" aria-labelledby="usage-heading">
    <h2 id="usage-heading">Расходы</h2>
    <div className="usage-filters">
      <label>Проект <select value={projectId} onChange={(event) => {
        setProjectId(event.target.value);
        setConnectionId('');
      }}>
        <option value="">Все проекты</option>
        {projects.map((project) => <option key={project.id} value={project.id}>
          {project.directory?.split(/[\\/]/).filter(Boolean).at(-1) || 'Личное пространство'}
        </option>)}
      </select></label>
      <label>Подключение <select value={connectionId} onChange={(event) => setConnectionId(event.target.value)}>
        <option value="">Все подключения</option>
        {view?.connections.map((id, index) => <option key={id} value={id}>{labels[id] ?? 'Подключение ' + (index + 1)}</option>)}
      </select></label>
      <label>С <input type="date" value={start} onChange={(event) => setStart(event.target.value)} /></label>
      <label>По <input type="date" value={end} onChange={(event) => setEnd(event.target.value)} /></label>
    </div>
    {error && <p className="notice error" role="alert">{error}</p>}
    {!view && !error && <p role="status">Загрузка расходов…</p>}
    {view && <>
      <UsageTotals view={view} />
      <section className="surface">
        <h3>Осталось</h3>
        <h4>Бюджет</h4>
        {view.summary.budgets.length ? <ul>{view.summary.budgets.map((budget, index) => <li key={index}>
          {budgetLabel(budget.projectId, budget.runId)} · {amount(budget.remaining)} из {amount(budget.limit)} {budget.unit} · {budget.source}
        </li>)}</ul> : <p>Нет данных о бюджете</p>}
        <h4>Квоты провайдера общие для подключения</h4>
        {view.summary.providerQuotas.length ? <ul>{view.summary.providerQuotas.map((quota) => <li
          key={`${quota.connectionId}:${quota.scope}:${quota.window}:${quota.unit}`}>
          <strong>{labels[quota.connectionId] ?? 'Подключение недоступно'}</strong> · {amount(quota.remaining)} {quota.unit} · {quota.scope}{quota.window ? ` · ${quota.window}` : null}
          <p className="field-note">Обновлено {date(quota.observedAt)} · сброс {date(quota.resetsAt)}</p>
        </li>)}</ul> : <p>Нет данных о квотах провайдера</p>}
      </section>
      {[
        { title: 'По модели', data: view.summary.byModel },
        { title: 'По запуску', data: view.summary.byRun, labels: runLabels },
      ].map(({ title, data, labels }) => <details className="surface" key={title}>
        <summary>{title}</summary>
        <ul>{data.map((group) => <li className="usage-row" key={group.key}>
          <strong>{(labels?.get(group.key) ?? group.key) || 'Не указан'}</strong>
          <Money usage={group} />
          <Cache usage={group} />
        </li>)}</ul>
      </details>)}
    </>}
  </section>;
}

export function RunObservability({ project, runId, ready, cursor }: {
  project: ProjectResource; runId: string; ready: boolean; cursor: string;
}) {
  const [expanded, setExpanded] = useState(false);
  const [view, setView] = useState<UsageSummary>();
  const [traces, setTraces] = useState<RunTrace[]>([]);
  const [checks, setChecks] = useState<RunCheck[]>([]);
  const [error, setError] = useState('');

  useEffect(() => {
    if (!ready || !expanded) return;
    let active = true;
    void Promise.all([project.usage(runId), project.traces(runId), project.checks(runId)]).then(
      ([summary, records, currentChecks]) => {
        if (active) { setView(summary); setTraces(records); setChecks(currentChecks); setError(''); }
      },
      (failure: unknown) => { if (active) setError(errorMessage(failure, 'Не удалось загрузить статистику.')); },
    );
    return () => { active = false; };
  }, [cursor, expanded, project, ready, runId]);

  return <details className="surface run-observability" onToggle={(event) => {
    if (event.target === event.currentTarget) setExpanded(event.currentTarget.open);
  }}>
    <summary>Расходы и проверки</summary>
    <div className="usage-dashboard">
    {expanded && ready && !view && !error && <p role="status">Загрузка статистики…</p>}
    {error && <p role="alert">{error}</p>}
    {view && <UsageTotals view={view} />}
    {checks.length > 0 && <section>
      <h4>Проверки запуска</h4>
      <ul>{checks.map((check, index) => <li key={check.sequence}>
        Проверка {index + 1} · {stateNames[check.state] ?? check.state}
        <p className="field-note">Патч {check.patchVersion}, критерии {check.criteriaVersion}</p>
      </li>)}</ul>
    </section>}
    {traces.map((trace) => <details key={trace.context.traceId}>
      <summary>{stateNames[trace.state] ?? trace.state} · {amount(trace.latencyMs)} мс · {date(trace.context.startedAt)}</summary>
      <ul>{trace.spans.filter((span) => span.kind === 'gateway').map((span) => <li className="usage-row" key={span.id}>
        <ObservationSpan span={span} />
        <ul>{trace.spans.filter((entry) => entry.parentId === span.id).map((child) =>
          <li className="trace-child" key={child.id}><ObservationSpan span={child} /></li>,
        )}</ul>
      </li>)}</ul>
    </details>)}
    </div>
  </details>;
}

function ObservationSpan({ span }: { span: TraceSpan }) {
  const usage = span.telemetry?.usage;
  return <>
    <p><strong>{span.tool ?? span.telemetry?.model ?? 'Шлюз'}</strong> · {stateNames[span.state] ?? span.state} · {amount(span.latencyMs)} мс</p>
    {usage && <p className="field-note">Вход {amount(usage.inputTokens)} · кэш {amount(usage.cachedInputTokens)} · выход {amount(usage.outputTokens)}</p>}
  </>;
}
