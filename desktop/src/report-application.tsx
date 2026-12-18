import { ChevronRight, FileDiff, X } from 'lucide-react';
import { PatchPreview } from './patch-preview';
import { useEffect, useMemo, useRef, useState } from 'react';
import { errorMessage } from './llm';
import type { AcceptancePair, ProjectResource } from './project-api';

interface Props {
  project: ProjectResource;
  runId: string;
  ready: boolean;
  cursor?: string;
}

export function ReportApplication({ project, runId, ready, cursor }: Props) {
  const [review, setReview] = useState<{version:number; diff:string; contentHash:string}>();
  const stats = useMemo(() => {
    if (!review) return;
    let added = 0, removed = 0, inHunk = false;
    for (const line of review.diff.split('\n')) {
      if (line.startsWith('diff ')) inHunk = false;
      if (line.startsWith('@@')) inHunk = true;
      if (!inHunk) continue;
      if (line.startsWith('+')) added++;
      if (line.startsWith('-')) removed++;
    }
    return added || removed ? { added, removed } : undefined;
  }, [review]);
  const drawer = useRef<HTMLDialogElement>(null);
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
      setReview(snapshot.patches?.find(patch => patch.version === snapshot.reviewedPair?.patchVersion));
      setState(snapshot.application?.state ?? '');
    }, failure => {
      if (!active || submitting.current) return;
      setPair(null);
      setReview(undefined);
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
    {review && <>
      <button className="review-link" type="button" onClick={() => drawer.current?.showModal()}>
        <FileDiff/>Изменения · версия {review.version}
        {stats && <span className="diff-count"><span>+{stats.added}</span> −{stats.removed}</span>}
        <ChevronRight/>
      </button>
      <dialog ref={drawer} className="review-drawer" aria-label="Изменения">
        <header><h3>Изменения</h3><button aria-label="Закрыть изменения" onClick={() => drawer.current?.close()}><X/></button></header>
        <PatchPreview key={review.contentHash} diff={review.diff} expanded />
        <p className="field-note">Предпросмотр. Изменения не применяются к файлам при просмотре.</p>
      </dialog>
    </>}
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
