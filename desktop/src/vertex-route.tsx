import { useEffect, useState } from 'react';
import { connectionName, errorMessage } from './llm';
import type { Connection, LlmOperations } from './llm';
import { useCatalog } from './model-catalog';
import { selectConnection, validRoute } from './route-selection';
import type { RouteSelection } from './route-selection';

type RouteApi = Pick<LlmOperations, 'getLlmSettings' | 'listLlmModels'>;

export function useVertexRoute(api: RouteApi, active: boolean, saved: RouteSelection) {
  const [value, setValue] = useState(saved);
  const [attempt, setAttempt] = useState(0);
  const [connections, setConnections] = useState<Connection[] | null>(null);
  const [error, setError] = useState('');
  useEffect(() => {
    let current = true;
    setConnections(null);
    setError('');
    if (active) {
      void api.getLlmSettings().then(
        settings => { if (current) setConnections(settings.connections); },
        cause => { if (current) setError(errorMessage(cause, 'Не удалось загрузить подключения.')); },
      );
    }
    return () => { current = false; };
  }, [api, active, attempt]);
  const connection = connections?.find(item => item.id === value.connectionId);
  const connected = Boolean(active && connection?.connected);
  const { catalog, reload } = useCatalog(api, connected ? value.connectionId : null);
  const models = catalog?.state === 'ready' ? catalog.models : undefined;
  return { value, saved, active, connections, connection, connected, catalog, models, error,
    valid: validRoute(value, saved, connected, models),
    changeConnection: (id: string) => setValue(selectConnection(id, saved)),
    changeModel: (model: string) => setValue(current => ({ ...current, model })),
    retryConnections: () => setAttempt(current => current + 1), retryModels: reload,
  };
}

export function VertexRouteFields({ picker: p }: { picker: ReturnType<typeof useVertexRoute> }) {
  const { value, connection, models, catalog } = p;
  const savedPair = value.connectionId === p.saved.connectionId && value.model === p.saved.model;
  const waiting = p.active && !p.connections && !p.error;
  const outsideCatalog = Boolean(value.model && !models?.some(item => item.id === value.model));
  return <>
    <label>Подключение <select name="connectionId" value={value.connectionId} disabled={!p.active || waiting}
      onChange={event => p.changeConnection(event.target.value)}>
      <option value="">Без подключения</option>
      {value.connectionId && !connection?.connected && <option value={value.connectionId}>
        {connection ? connectionName(connection) : value.connectionId}{p.connections ? ' · недоступно' : ' · сохранено'}
      </option>}
      {p.connections?.filter(item => item.connected).map(item =>
        <option key={item.id} value={item.id}>{connectionName(item)}</option>)}
    </select></label>
    <label>Модель <select name="model" value={value.model} disabled={!p.connected || !models?.length}
      onChange={event => p.changeModel(event.target.value)}>
      <option value="">{value.connectionId ? 'Выберите модель' : 'Сначала выберите подключение'}</option>
      {outsideCatalog && <option value={value.model}>{value.model}{models ? ' · вне списка' : savedPair ? ' · сохранена' : ' · выбрана'}</option>}
      {models?.map(item => <option key={item.id} value={item.id}>{item.label}</option>)}
    </select></label>
    {p.error && <div className="notice error" role="alert">{p.error} <button type="button" onClick={p.retryConnections}>Повторить загрузку подключений</button></div>}
    {waiting && <p className="field-note" role="status">Загрузка подключений…</p>}
    {p.connections && !p.connections.some(item => item.connected) && <p className="field-note">Нет доступных подключений. Добавьте подключение в настройках службы.</p>}
    {p.connected && !catalog && <p className="field-note" role="status">Загрузка моделей…</p>}
    {catalog?.state === 'error' && <div className="notice error" role="alert">{catalog.message} <button type="button" onClick={p.retryModels}>Повторить загрузку моделей</button></div>}
    {models?.length === 0 && <p className="field-note">Служба вернула пустой список моделей.</p>}
  </>;
}
