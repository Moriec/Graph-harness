import { useEffect, useState } from 'react';
import { errorMessage } from './llm';
import type { ProjectApi } from './project-api';
import type { CalendarProposal } from './project-owner-api';

interface Props {
  service: ProjectApi;
  sessionId: string;
  cursor: string;
  turnRefresh: number;
}

export function PersonalCalendarProposals({ service, sessionId, cursor, turnRefresh }: Props) {
  const [proposals, setProposals] = useState<CalendarProposal[]>([]);
  const [confirming, setConfirming] = useState<string>();
  const [confirmed, setConfirmed] = useState('');
  const [error, setError] = useState('');
  const [loadError, setLoadError] = useState('');

  useEffect(() => {
    let current = true;
    void service.calendarProposals(sessionId).then(
      (pending) => { if (current) { setProposals(pending); setLoadError(''); } },
      (failure: unknown) => { if (current) setLoadError(errorMessage(failure, 'Не удалось прочитать черновики календаря.')); },
    );
    return () => { current = false; };
  }, [service, sessionId, cursor, turnRefresh]);

  async function confirm(id: string) {
    if (confirming) return;
    setConfirming(id);
    setConfirmed('');
    setError('');
    try {
      const event = await service.confirmCalendarProposal(id, sessionId);
      setProposals((current) => current.filter((entry) => entry.id !== id));
      setConfirmed(event.summary);
    } catch (failure) {
      setError(errorMessage(failure, 'Не удалось создать событие в календаре.'));
    } finally {
      setConfirming(undefined);
    }
  }

  return <>
    {loadError && <p className="notice error" role="alert">{loadError}</p>}
    {error && <p className="notice error" role="alert">{error}</p>}
    {confirmed && <p className="notice" role="status">Событие «{confirmed}» в личном календаре.</p>}
    {proposals.length > 0 && <section aria-label="Подтверждение событий календаря">
      <h3>Черновики событий</h3>
      {proposals.map((draft) => <article className="surface selected-task calendar-proposal" key={draft.id}>
        <h4>{draft.summary}</h4>
        <dl>
          <dt>Начало</dt><dd><time dateTime={draft.startsAt}>{draft.startsAt.replace('T', ' ')}</time></dd>
          <dt>Конец</dt><dd><time dateTime={draft.endsAt}>{draft.endsAt.replace('T', ' ')}</time></dd>
          <dt>Часовой пояс</dt><dd>{draft.zone}</dd>
        </dl>
        <div className="project-toolbar">
          <button type="button" disabled={Boolean(confirming)} onClick={() => void confirm(draft.id)}>
            {confirming === draft.id ? 'Создаётся…' : 'Создать в личном календаре'}
          </button>
        </div>
      </article>)}
    </section>}
  </>;
}
