import { useEffect, useRef, useState } from 'react';
import { errorMessage } from './llm';
import type { AcceptancePair, ProjectResource } from './project-api';

interface Props {
  project: ProjectResource;
  runId: string;
  ready: boolean;
  cursor?: string;
}

export function ReportApplication({ project, runId, ready, cursor }: Props) {
  const [pair, setPair] = useState<AcceptancePair | null>(null);
  const [state, setState] = useState('');
  const [error, setError] = useState('');
  const [revision, refresh] = useState(0);
  const [busy, setBusy] = useState(false);
  const submitting = useRef(false);
  const command = useRef<{ key: string; id: string } | null>(null);

  useEffect(() => {
    if (!ready) return;
    let active = true;
    void project.acceptance(runId).then(snapshot => {
      if (!active || submitting.current) return;
      setPair(snapshot.reviewedPair ?? null);
      setState(snapshot.application?.state ?? '');
    }, failure => {
      if (!active || submitting.current) return;
      setPair(null);
      setError(errorMessage(failure, 'Не удалось прочитать состояние патча.'));
    });
    return () => { active = false; };
  }, [project, runId, ready, cursor, revision]);

  async function apply() {
    if (!ready || !pair || submitting.current) return;
    submitting.current = true;
    setBusy(true);
    setError('');
    const key = JSON.stringify([runId, pair.patchVersion, pair.criteriaVersion]);
    if (command.current?.key !== key) command.current = { key, id: crypto.randomUUID() };
    try {
      const result = await project.applyPatch(runId, { commandId: command.current.id, pair, roundId: null, confirmed: true });
      setState(result.state);
      command.current = null;
    } catch (failure) {
      setError(errorMessage(failure, 'Не удалось применить патч в папку проекта.'));
    } finally {
      submitting.current = false;
      setBusy(false);
      refresh(n => n + 1);
    }
  }

  return <>
    {state === 'applied' && <p role="status">Изменения применены в папке проекта.</p>}
    {state === 'applying' && <p role="status">Применяем изменения…</p>}
    {state === 'unknown' && <p role="status">Служба не смогла подтвердить результат. Проверьте файлы в папке проекта.</p>}
    {state === 'conflict' && <p role="status">Патч не применён. Проверьте текущую ветку и локальные изменения в затронутых файлах.</p>}
    {pair && (!state || state === 'conflict') && <button type="button" disabled={!ready || busy} onClick={() => void apply()}>
      Применить в проект
    </button>}
    {error && <p role="alert">{error} <button type="button" disabled={!ready || busy} onClick={() => {
      setError('');
      refresh(n => n + 1);
    }}>Обновить</button></p>}
  </>;
}
