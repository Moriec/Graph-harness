import delegationReasons from '../../backend/src/main/resources/kernel/delegation-reasons.json';
import { useEffect, useState } from 'react';
import type { Delegation } from './delegation-api';
import { isDelegationActive } from './delegation-api';
import { errorMessage } from './llm';
import type { ProjectResource, RunAcceptance } from './project-api';
import { ProjectCommandReview } from './project-command-review';
import { ProjectCollective } from './project-collective';

const stateLabel: Record<Delegation['state'], string> = {
  idle: '', queued: 'В очереди', developing: 'Агент работает над изменениями',
  dispatching: 'Диспетчер готовит задание', reviewing: 'Тестировщик проверяет результат',
  planning_check: 'Тестировщик выбирает команду проверки', checking: 'Выполняется проверка', passed: 'Проверка пройдена',
  failed: 'Поручение не выполнено', interrupted: 'Работа прервана',
  awaiting_check_approval: 'Команда тестировщика ожидает решения владельца',
  collecting: 'Участники готовят ответы', aggregating: 'Диспетчер собирает ответы в сводку',
  voting: 'Участники голосуют по сводке', waiting_for_members: 'Коллективное поручение ожидает продолжения',
  collective_completed: 'Голосование завершено',
};

const reasonLabel: Record<string, string> = delegationReasons;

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
        if (isDelegationActive(next.state)) {
          const waiting = next.state === 'waiting_for_members' || next.state === 'awaiting_check_approval';
          timer = window.setTimeout(read, waiting ? 4000 : 1400);
        }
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
  return <section id={`delegation-${runId}`} tabIndex={-1} className="work-section" aria-label="Ход поручения">
    <header className="overview-heading">
      <h3>Ход поручения</h3>
      <button type="button" disabled={!ready} onClick={() => setRefresh(value => value + 1)}>Обновить</button>
    </header>
    {error && <p className="notice error" role="alert">{error}</p>}
    {data && data.state !== 'idle' && <>
      <p role="status"><strong>{data.state === 'dispatching' && !data.agentId
        ? 'Диспетчер выбирает участников и готовит задания' : stateLabel[data.state]}</strong>
        {!data.team && !data.collective && data.agentId && ' · ' + agentName(data.agentId)}
        {!data.collective && data.attempt > 0 && ` · Попытка ${data.attempt} из 2`}</p>
      {data.collective && <ProjectCollective key={runId} work={data.collective} state={data.state}
        project={project} runId={runId} ready={ready && !error} onSession={onSession}
        onRetry={next => { setData(next); setRefresh(value => value + 1); }} />}
      {data.team && !data.collective && <div><h4>Участники</h4><ol>{[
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
      {data.state === 'awaiting_check_approval' && data.checkTicketId && team?.testerId &&
        data.patchVersion != null && data.criteriaVersion != null && <ProjectCommandReview
          key={data.checkTicketId} active ready={ready && !error} project={project} agentName={agentName} ticketId={data.checkTicketId}
          verification={{ runId, taskId: data.taskId, testerId: team.testerId, attempt: data.attempt,
            patchVersion: data.patchVersion, criteriaVersion: data.criteriaVersion }} />}
      {data.checkScript && data.state !== 'awaiting_check_approval' && <><h4>Команда проверки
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
