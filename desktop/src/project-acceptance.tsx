import { PatchPreview } from './patch-preview';
import { useEffect, useRef, useState } from 'react';
import { applicableRound } from './work-overview-model';
import { errorMessage } from './llm';
import type { AcceptancePair, ProjectResource, RunAcceptance } from './project-api';

interface AcceptanceProps {
  requestedRoundId?: string;
  project: ProjectResource;
  runId: string;
  ready: boolean;
  eventCursor: string;
  agentName: (id: string) => string;
}

const checkLabel: Record<string, string> = {
  passed: 'Пройдена', failed: 'Провалена', unavailable: 'Среда недоступна',
};
const roundLabel: Record<string, string> = {
  open: 'Идёт голосование', accepted: 'Принят', returned: 'Возвращён', invalidated: 'Утратил силу', replaced: 'Заменён',
};
const admissionLabel: Record<string, string> = {
  waiting: 'Ожидает проверок', changes_required: 'Нужны исправления', admitted: 'Допущен к голосованию',
};

function samePair(left: AcceptancePair, right: AcceptancePair) {
  return left.patchVersion === right.patchVersion && left.criteriaVersion === right.criteriaVersion;
}

export function ProjectAcceptance({ project, runId, ready, eventCursor, agentName, requestedRoundId }: AcceptanceProps) {
  const [data, setData] = useState<RunAcceptance>();
  const [selected, setSelected] = useState<number>();
  const [selectedCriteria, setSelectedCriteria] = useState<number>();
  const [applyError, setApplyError] = useState('');
  const [confirmedKey, setConfirmedKey] = useState('');
  const [error, setError] = useState('');
  const [result, setResult] = useState('');
  const [busy, setBusy] = useState(false);
  const [refresh, setRefresh] = useState(0);
  const submitting = useRef(false);
  const [checking, setChecking] = useState(true);
  const pendingCommand = useRef<{ key: string; id: string } | undefined>(undefined);

  useEffect(() => {
    setChecking(true);
    if (!ready) { setConfirmedKey(''); return; }
    let active = true;
    void project.acceptance(runId).then(
      (next) => { if (active) { setData(next); setError(''); setChecking(false); if (next.application) setApplyError(''); } },
      (failure: unknown) => { if (active) { setConfirmedKey(''); setError(errorMessage(failure, 'Данные приёмки недоступны.')); } },
    );
    return () => { active = false; };
  }, [eventCursor, project, ready, refresh, runId]);

  function choosePatch(value: number) {
    setSelected(value);
    setConfirmedKey('');
    setResult('');
    setApplyError('');
  }

  const patch = data?.patches.find(({ version }) => version === selected) ?? data?.patches.at(-1);
  const criteria = data?.criteria.find(({ version }) => version === selectedCriteria) ?? data?.criteria.at(-1);
  const pair = patch && criteria ? { patchVersion: patch.version, criteriaVersion: criteria.version } : undefined;
  const reports = pair ? data?.reports.filter((report) => samePair(report.pair, pair)) ?? [] : [];
  const round = pair ? data?.rounds.filter((entry) => samePair(entry.pair, pair)).at(-1) : undefined;
  const application = round && data?.application?.roundId === round.id ? data.application : null;
  const approvalKey = round && patch && criteria ? JSON.stringify({
    pair, round, hash: patch.contentHash, criteria: criteria.items, admission: data?.admission, application,
  }) : '';
  const confirmed = Boolean(approvalKey && confirmedKey === approvalKey);
  useEffect(() => {
    setConfirmedKey('');
    pendingCommand.current = undefined;
  }, [approvalKey]);

  const stale = Boolean(requestedRoundId && data && applicableRound(data)?.id !== requestedRoundId);
  const eligible = Boolean(round && data && applicableRound(data)?.id === round.id && ready && !checking && !error && !busy);
  async function apply() {
    if (!eligible || submitting.current || stale || error || !confirmed || round?.state !== 'accepted' || !pair || application || busy) return;
    if (pendingCommand.current?.key !== approvalKey) {
      pendingCommand.current = { key: approvalKey, id: crypto.randomUUID() };
    }
    submitting.current = true;
    setConfirmedKey('');
    setBusy(true);
    setApplyError('');
    try {
      const updated = await project.applyPatch(runId, {
        commandId: pendingCommand.current.id, pair, roundId: round.id, confirmed: true,
      });
      setResult(updated.message ?? updated.state);
      setConfirmedKey('');
      pendingCommand.current = undefined;
      setRefresh((value) => value + 1);
    } catch (failure) {
      setApplyError(errorMessage(failure, 'Результат применения неизвестен. Сверяем состояние со службой.'));
      setChecking(true);
      setRefresh(value => value + 1);
    } finally {
      submitting.current = false;
      setBusy(false);
    }
  }

  return <section className="acceptance-workspace" aria-label="Приёмка запуска">
    {requestedRoundId && <span className="review-caption">Применение изменений</span>}
    <h3>{requestedRoundId ? "Применить изменения?" : "Приёмка"}</h3>
    {applyError && <p className="notice error" role="alert">{applyError}</p>}
    {error && <p className="notice error" role="alert">{error} <button disabled={!ready} onClick={() => setRefresh(n => n + 1)}>Повторить</button></p>}
    {stale && <p className="notice" role="status">{data?.application && data.application.roundId === requestedRoundId
      ? data.application.message || data.application.state : 'Решение по этой версии больше не требуется.'}</p>}
    {data && !stale && <p>{data.reviewedPair ? 'Проверен Тестировщиком' : admissionLabel[data.admission] ?? data.admission}</p>}
    {data && !patch && <p>Патч ещё не опубликован.</p>}
    {!stale && patch && <section className="surface graph-form">
      {requestedRoundId ? <strong>Патч · версия {patch.version}</strong> : <label>Версия патча <select disabled={Boolean(requestedRoundId)} value={patch.version} onChange={(event) => choosePatch(Number(event.target.value))}>
        {data?.patches.map(({ version }) => <option key={version} value={version}>{version}</option>)}
      </select></label>}
      <p className="field-note">База {patch.base}</p>
      <p className="field-note">Авторы {patch.authorIds.map(agentName).join(', ')}</p>
      <PatchPreview key={patch.contentHash} diff={patch.diff}/>
    </section>}
    {!stale && criteria && <section className="surface graph-form">
      {requestedRoundId ? <strong>Проверка версии {criteria.version}</strong> : <label>Версия критериев <select disabled={Boolean(requestedRoundId)} value={criteria.version} onChange={(event) => {
        setSelectedCriteria(Number(event.target.value));
        setConfirmedKey('');
        setResult('');
      }}>
        {data?.criteria.map(({ version }) => <option key={version} value={version}>{version}</option>)}
      </select></label>}
      <ul>{criteria.items.map((item) => <li key={item.id}>
        <strong>{item.expected}</strong><p>{item.method}</p>
        <ul>{reports.filter((report) => report.criterionId === item.id).map((report, index) =>
          <li key={`${report.checkId}:${index}`}>{checkLabel[report.status] ?? report.status} · {report.observation}</li>,
        )}</ul>
      </li>)}</ul>
    </section>}
    {!stale && round && <section className="surface graph-form">
      <h4>Голосование</h4>
      <p>{roundLabel[round.state] ?? round.state} · Порог {round.threshold}</p>
      <ul>{round.votes.map((vote) => <li key={vote.sessionId}>
        <strong>{agentName(vote.agentId)}{vote.author ? ' · автор' : ''}</strong> · {vote.decision}
        <p>{vote.reason}</p>
      </li>)}</ul>
      {round.state === 'accepted' && !application && <div className="graph-form">
        <label className="checkbox"><input type="checkbox" disabled={!eligible} checked={eligible && confirmed} onChange={(event) => setConfirmedKey(event.target.checked ? approvalKey : '')} />
          Подтверждаю применение выбранной версии
        </label>
        <button className="primary" type="button" disabled={!eligible || !confirmed} onClick={() => void apply()}>Применить патч</button>
      </div>}
      {application && <p role="status">{application.message ?? application.state}</p>}
      {result && <p role="status">{result}</p>}
    </section>}
  </section>;
}
