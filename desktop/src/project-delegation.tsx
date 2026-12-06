import { useEffect, useState } from 'react';
import type { Delegation } from './delegation-api';
import { isDelegationActive } from './delegation-api';
import { errorMessage } from './llm';
import type { ProjectResource } from './project-api';

const stateLabel: Record<Delegation['state'], string> = {
  idle: '', queued: 'В очереди', developing: 'Агент работает над изменениями',
  checking: 'Выполняется проверка', passed: 'Проверка пройдена',
  failed: 'Поручение не выполнено', interrupted: 'Работа прервана',
};

const reasonLabel: Record<string, string> = {
  budget_policy_missing: 'Для запуска отсутствует бюджет.',
  budget_unverifiable: 'Шлюз не смог подтвердить остаток бюджета для этой модели.',
  budget_exhausted: 'Доступного бюджета не хватило на следующий запрос к модели.',
  check_failed: 'Команда проверки завершилась с ошибкой.',
  check_timeout: 'Истекло время выполнения команды проверки.',
  check_unavailable: 'Не удалось запустить проверку в контейнере.',
  tool_error: 'Один из инструментов агента завершился ошибкой, поэтому поручение остановилось.',
  no_file_edit: 'Агент завершил ход без изменения файлов.',
  empty_diff: 'В рабочей копии нет изменений для проверки.',
  unchanged_diff: 'После доработки патч остался прежним.',
  workspace_dirty: 'Рабочая копия уже содержала другие изменения.',
  branch_changed: 'Исходная ветка изменилась после создания запуска.',
  service_restarted: 'Служба перезапустилась во время работы.',
};

export function ProjectDelegation({ project, runId, ready, agentName, expected }: {
  project: ProjectResource; runId: string; ready: boolean; agentName: (id: string) => string; expected?: string;
}) {
  const [data, setData] = useState<Delegation>();
  const [patch, setPatch] = useState<{ version: number; diff: string }>();
  const [error, setError] = useState('');
  const [refresh, setRefresh] = useState(0);
  useEffect(() => {
    if (!ready) return;
    let active = true;
    let timer: number | undefined;
    let lastPatchVersion: number | null = null;
    async function read() {
      try {
        const next = await project.delegation(runId);
        if (!active) return;
        setData(next);
        if (next.patchVersion != null && next.patchVersion !== lastPatchVersion) {
          const acceptance = await project.acceptance(runId);
          if (!active) return;
          const selected = acceptance.patches.find(item => item.version === next.patchVersion);
          if (!selected) throw Error('Версия патча пока недоступна.');
          setPatch(selected);
          lastPatchVersion = selected.version;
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
  return <section className="work-section" aria-label="Ход поручения">
    <header className="overview-heading">
      <h3>Ход поручения</h3>
      <button type="button" disabled={!ready} onClick={() => setRefresh(value => value + 1)}>Обновить</button>
    </header>
    {error && <p className="notice error" role="alert">{error}</p>}
    {data && data.state !== 'idle' && <>
      <p role="status"><strong>{stateLabel[data.state]}</strong>
        {data.agentId && ' · ' + agentName(data.agentId)}{data.attempt > 0 && ' · Попытка ' + data.attempt}</p>
      {expected && <p><strong>Ожидаемый результат</strong> · {expected}</p>}
      {data.reason && <p className="notice">{reasonLabel[data.reason] ?? data.reason}</p>}
      {data.patchVersion != null && patch?.version === data.patchVersion && <details open>
        <summary>Изменения · патч {patch.version}</summary>
        <pre className="patch-diff">{patch.diff}</pre>
      </details>}
      {data.checkScript && <><h4>Команда проверки</h4><pre className="patch-diff">{data.checkScript}</pre></>}
      {data.exitCode != null && <p>Код выхода проверки: <strong>{data.exitCode}</strong></p>}
      {data.output && <><h4>Вывод проверки</h4><pre className="patch-diff">{data.output}</pre></>}
    </>}
  </section>;
}
