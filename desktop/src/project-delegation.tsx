import { useEffect, useState } from 'react';
import type { Delegation } from './delegation-api';
import { isDelegationActive } from './delegation-api';
import { errorMessage } from './llm';
import type { ProjectResource, RunAcceptance } from './project-api';

const stateLabel: Record<Delegation['state'], string> = {
  idle: '', queued: 'В очереди', developing: 'Агент работает над изменениями',
  dispatching: 'Диспетчер готовит задание', reviewing: 'Тестировщик проверяет результат',
  planning_check: 'Тестировщик выбирает команду проверки', checking: 'Выполняется проверка', passed: 'Проверка пройдена',
  failed: 'Поручение не выполнено', interrupted: 'Работа прервана',
};

const reasonLabel: Record<string, string> = {
  budget_policy_missing: 'Для запуска отсутствует бюджет.',
  budget_unverifiable: 'Шлюз не смог подтвердить остаток бюджета для этой модели.',
  budget_exhausted: 'Доступного бюджета не хватило на следующий запрос к модели.',
  check_failed: 'Команда проверки завершилась с ошибкой.',
  check_timeout: 'Истекло время выполнения команды проверки.',
  check_unavailable: 'Не удалось запустить проверку в контейнере.',
  invalid_check_plan: 'Тестировщик не вернул допустимую команду проверки.',
  check_denied: 'Правила проекта запрещают выбранную команду проверки.',
  check_plan_input_too_large: 'Материалы для выбора команды проверки превышают допустимый объём.',
  output_limit: 'Модель исчерпала лимит токенов ответа, прежде чем завершила ход.',
  tool_error: 'Один из инструментов агента завершился ошибкой, поэтому поручение остановилось.',
  no_file_edit: 'Агент завершил ход без изменения файлов.',
  empty_diff: 'В рабочей копии нет изменений для проверки.',
  unchanged_diff: 'После доработки патч остался прежним.',
  workspace_dirty: 'Рабочая копия уже содержала другие изменения.',
  branch_changed: 'Исходная ветка изменилась после создания запуска.',
  invalid_review: 'Тестировщик вернул решение в неверном формате. Требуются PASS или REVISE с объяснением.',
  tester_revise: 'Тестировщик запросил доработку патча.',
  feedback_link_denied: 'В графе нет разрешённой связи для передачи замечаний от тестировщика разработчику.',
  feedback_scope_denied: 'Передача замечаний остановлена. У разработчика нет доступа ко всем материалам ревью.',
  check_superseded: 'Для этой версии патча появился другой отчёт проверки.',
  review_input_too_large: 'Патч или вывод команды слишком велик для полной проверки тестировщиком.',
  review_diff_encoding: 'Тестировщик не смог прочитать патч как текст.',
  acceptance_version_conflict: 'Версия патча или критериев изменилась во время проверки.',
  graph_plan_input_too_large: 'Для выбора команды получилось слишком много возможных пар. Уточните связи передачи поручений в графе.',
  no_eligible_team: 'В графе нет доступной команды. Проверьте права агентов, их модели и направленные связи для передачи поручений.',
  invalid_graph_plan: 'Диспетчер не подготовил допустимый план с участниками, заданием и критериями проверки.',
  team_selection_denied: 'Граф не разрешает работу выбранной команды. Проверьте связи и права участников.',
  team_invalid: 'Для работы нужны три разные вершины графа.',
  dispatcher_not_entry: 'Диспетчер должен быть входным агентом графа и запуска.',
  dispatcher_unavailable: 'У диспетчера отсутствует подключение или модель.',
  developer_unavailable: 'Проверьте модель разработчика и его права на чтение и изменение файлов рабочей копии.',
  tester_unavailable: 'Тестировщику нужны модель, право проверки и чтение всего проекта.',
  handoff_link_revoked: 'Граф больше не разрешает передачу поручения между выбранными участниками.',
  invalid_handoff: 'Диспетчер не подготовил задание для разработчика.',
  developer_scope_changed: 'Во время поручения изменился список каталогов, доступных разработчику.',
  workspace_changed: 'Рабочая копия изменилась во время проверки патча.',
  service_restarted: 'Служба перезапустилась во время работы.',
};

const verdictLabel: Record<string, string> = { PASS: 'Принято', REVISE: 'Нужна доработка' };

export function ProjectDelegation({ project, runId, ready, agentName, expected, onSession }: {
  project: ProjectResource; runId: string; ready: boolean; agentName: (id: string) => string; expected?: string;
  onSession?: (id: string) => void;
}) {
  const [data, setData] = useState<Delegation>();
  const [acceptance, setAcceptance] = useState<RunAcceptance>();
  const [error, setError] = useState('');
  const [refresh, setRefresh] = useState(0);
  useEffect(() => {
    if (!ready) return;
    let active = true;
    let timer: number | undefined;
    let lastPatchVersion: number | null = null;
    let lastReviewCount = 0;
    async function read() {
      try {
        const next = await project.delegation(runId);
        if (!active) return;
        setData(next);
        const reviewCount = next.team?.reviews?.length ?? 0;
        if (next.patchVersion != null && (next.patchVersion !== lastPatchVersion || reviewCount !== lastReviewCount)) {
          const artifacts = await project.acceptance(runId);
          if (!active) return;
          if (!artifacts.patches.some(item => item.version === next.patchVersion)) throw Error('Версия патча пока недоступна.');
          setAcceptance(artifacts);
          lastPatchVersion = next.patchVersion;
          lastReviewCount = reviewCount;
        }
        setError('');
        if (isDelegationActive(next.state))
          timer = window.setTimeout(read, 1400);
      } catch (failure) {
        if (active) {
          setError(errorMessage(failure, 'Не удалось прочитать состояние поручения.'));
          timer = window.setTimeout(read, 4000);
        }
      }
    }
    void read();
    return () => { active = false; window.clearTimeout(timer); };
  }, [project, runId, ready, refresh]);

  if ((!data || data.state === 'idle') && !error) return null;
  const team = data?.team;
  const patch = acceptance?.patches.find(item => item.version === data?.patchVersion);
  const reviews = team?.reviews?.map(item => ({
    item,
    patch: acceptance?.patches.find(entry => entry.version === item.patchVersion),
    report: acceptance?.reports.find(entry => entry.checkId === item.checkId &&
      entry.pair.patchVersion === item.patchVersion && entry.pair.criteriaVersion === item.criteriaVersion),
  }));
  const currentReview = reviews?.find(({ item }) => item.patchVersion === data?.patchVersion && item.criteriaVersion === data?.criteriaVersion);
  return <section className="work-section" aria-label="Ход поручения">
    <header className="overview-heading">
      <h3>Ход поручения</h3>
      <button type="button" disabled={!ready} onClick={() => setRefresh(value => value + 1)}>Обновить</button>
    </header>
    {error && <p className="notice error" role="alert">{error}</p>}
    {data && data.state !== 'idle' && <>
      <p role="status"><strong>{data.state === 'dispatching' && !data.agentId
        ? 'Диспетчер выбирает участников и формулирует критерии' : stateLabel[data.state]}</strong>
        {!data.team && data.agentId && ' · ' + agentName(data.agentId)}{data.attempt > 0 && ` · Попытка ${data.attempt} из 2`}</p>
      {data.team && <div><h4>Участники</h4><ol>{[
        ['Диспетчер', data.team.dispatcherId, data.team.dispatcherSessionId],
        ['Разработчик', data.agentId, data.sessionId],
        ['Тестировщик', data.team.testerId, data.team.testerSessionId],
      ].map(([role, agent, session]) => agent && <li key={role}>{role} · {session && onSession
        ? <button type="button" className="link-button" aria-label={`Открыть разговор: ${role}, ${agentName(agent)}`}
          onClick={() => onSession(session)}>{agentName(agent)}</button> : agentName(agent)}</li>)}</ol></div>}
      {data.criteria?.length ? <div><h4>Критерии проверки</h4>
        <ul className="delegation-prose">{data.criteria.map((item, index) => <li key={index}>{item}</li>)}</ul>
      </div> : !data.criteria && expected && <p><strong>Ожидаемый результат</strong> · {expected}</p>}
      {data.reason && <p className="notice">{reasonLabel[data.reason] ?? data.reason}
        {data.reason === 'tester_revise' && data.attempt === 2 && ' Исчерпаны обе попытки разработки.'}</p>}
      {data.team?.handoff && <><h4>Задание диспетчера</h4><p className="delegation-prose">{data.team.handoff}</p></>}
      {patch && !currentReview?.patch && <details open>
        <summary>Изменения · патч {patch.version}</summary>
        <pre className="patch-diff">{patch.diff}</pre>
      </details>}
      {data.checkScript && <><h4>Команда проверки
        {data.checkSource === 'owner' && ' · владелец'}
        {data.checkSource === 'tester' && team?.testerId && ` · ${agentName(team.testerId)}`}
      </h4><pre className="patch-diff">{data.checkScript}</pre></>}
      {data.exitCode != null && !currentReview?.report && <p>Код выхода проверки: <strong>{data.exitCode}</strong></p>}
      {data.output && !currentReview?.report && <><h4>Вывод проверки</h4><pre className="patch-diff">{data.output}</pre></>}
      {team && reviews?.length ? <section aria-label="История ревью">
        <h4>История ревью</h4>
        <ol>{reviews.map(({ item, patch, report }) => <li key={`${item.patchVersion}-${item.criteriaVersion}`}>
          <strong>Патч {item.patchVersion} · критерии {item.criteriaVersion}</strong>
          <p>{item.verdict} · {verdictLabel[item.verdict] ?? item.verdict}</p>
          <p className="delegation-prose">{item.review}</p>
          {item.feedbackDelivered && team.testerId && data.agentId && <p>Замечания переданы · {agentName(team.testerId)} → {agentName(data.agentId)}</p>}
          {(patch || report) && <details>
            <summary>Патч и проверка</summary>
            {patch && <><h5>Изменения</h5><pre className="patch-diff">{patch.diff}</pre></>}
            {report && <><h5>Вывод проверки</h5><pre className="patch-diff">{report.observation}</pre></>}
          </details>}
        </li>)}</ol>
      </section> : <>
        {team?.verdict && <p><strong>Решение тестировщика</strong> · {verdictLabel[team.verdict] ?? team.verdict}</p>}
        {team?.review && <><h4>Заключение тестировщика</h4><p className="delegation-prose">{team.review}</p></>}
      </>}
    </>}
  </section>;
}
