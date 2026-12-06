export interface RouteSelection { connectionId: string; model: string; }

export function selectConnection(connectionId: string, saved: RouteSelection): RouteSelection {
  return connectionId === saved.connectionId ? saved : { connectionId, model: '' };
}

export function validRoute(value: RouteSelection, saved: RouteSelection, connected: boolean, models?: { id: string }[]) {
  if (value.connectionId === saved.connectionId && value.model === saved.model) return true;
  if (!value.connectionId) return !value.model;
  return connected && Boolean(value.model) && Boolean(models?.some(({ id }) => id === value.model));
}
