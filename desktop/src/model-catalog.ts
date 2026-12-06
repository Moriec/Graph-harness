import { useEffect, useState } from 'react';
import { errorMessage } from './llm';
import type { LlmOperations, Model } from './llm';

interface CatalogKey {
  connectionId: string;
  attempt: number;
}

type Catalog = CatalogKey & (
  | { state: 'ready'; models: Model[] }
  | { state: 'error'; message: string }
);

export function useCatalog(api: Pick<LlmOperations, 'listLlmModels'>, connectionId: string | null) {
  const [attempt, setAttempt] = useState(0);
  const [catalog, setCatalog] = useState<Catalog | null>(null);

  useEffect(() => {
    setCatalog(null);
    if (!connectionId) return;
    const key = { connectionId, attempt };
    let canceled = false;
    void api.listLlmModels(connectionId).then(
      (models) => { if (!canceled) setCatalog({ ...key, state: 'ready', models }); },
      (cause: unknown) => {
        if (!canceled) setCatalog({ ...key, state: 'error', message: errorMessage(cause, 'Не удалось загрузить модели.') });
      },
    );
    return () => { canceled = true; };
  }, [api, connectionId, attempt]);

  return {
    catalog: catalog?.connectionId === connectionId && catalog.attempt === attempt ? catalog : null,
    reload: () => setAttempt((previous) => previous + 1),
  };
}
