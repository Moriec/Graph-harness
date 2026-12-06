import { useEffect, useState } from 'react';
import { errorMessage } from './llm';
import type { GraphAgent, ProjectResource } from './project-api';
import type { McpServer, McpTool } from './project-mcp-api';

export function VertexMcp({ project, agent, active }: {
  project: ProjectResource; agent?: GraphAgent; active: boolean;
}) {
  const [open, setOpen] = useState(false);
  const [servers, setServers] = useState<McpServer[]>([]);
  const [error, setError] = useState('');
  const [attempt, setAttempt] = useState(0);
  const [loaded, setLoaded] = useState(false);
  useEffect(() => {
    if (!active || !open) return;
    let current = true;
    setError('');
    setLoaded(false);
    void project.listMcpServers().then(list => {
      if (current) { setServers(list); setLoaded(true); }
    }, failure => {
      if (current) setError(errorMessage(failure, 'Не удалось прочитать подключения MCP.'));
    });
    return () => { current = false; };
  }, [project, active, open, attempt]);
  const ids = [...new Set([...(agent?.mcpRefs ?? []), ...servers.map(server => server.id)])];
  return <details onToggle={event => setOpen(event.currentTarget.open)}>
    <summary>Инструменты MCP</summary>
    {loaded && !ids.length && <p>Подключите сервер в меню «Инструменты» → «Серверы MCP».</p>}
    {error && <p role="alert">{error} <button type="button" onClick={() => setAttempt(n => n + 1)}>Повторить</button></p>}
    {ids.map(id => <ServerPermissions key={id} id={id} project={project} agent={agent}
      available={servers.some(server => server.id === id)} active={active && open} />)}
  </details>;
}

function ServerPermissions({ id, project, agent, available, active }: {
  id: string; project: ProjectResource; agent?: GraphAgent; available: boolean; active: boolean;
}) {
  const prefix = 'mcp_' + id + '_';
  const original = (agent?.mcpRefs?.includes(id) ? agent.permissions ?? [] : [])
    .filter(permission => permission.startsWith(prefix));
  const [enabled, setEnabled] = useState(agent?.mcpRefs?.includes(id) ?? false);
  const [selected, setSelected] = useState(original);
  const [tools, setTools] = useState<McpTool[]>([]);
  const [error, setError] = useState('');
  const [pending, setPending] = useState(false);
  const [attempt, setAttempt] = useState(0);
  useEffect(() => {
    if (!enabled || !active || !available) return;
    let current = true;
    setPending(true);
    setError('');
    void project.discoverMcpTools(id).then(found => {
      if (current) setTools(found);
    }, failure => {
      if (current) { setTools([]); setError(errorMessage(failure, 'Не удалось получить инструменты.')); }
    }).finally(() => { if (current) setPending(false); });
    return () => { current = false; };
  }, [project, id, enabled, active, available, attempt]);

  const names = [...new Set([...tools.map(tool => tool.name), ...selected])];
  return <fieldset className="comparison-fieldset graph-form">
    {original.map(permission => <input key={permission} type="hidden" name="managedPermission" value={permission} />)}
    <label className="checkbox"><input type="checkbox" name="mcpRef" value={id} checked={enabled}
      onChange={event => { setEnabled(event.target.checked); if (!event.target.checked) setSelected([]); }} />
      {id}
    </label>
    {enabled && <>
      {selected.map(name => <input key={name} type="hidden" name="permissions" value={name} />)}
      {pending && available && <p role="status">Загружаем инструменты…</p>}
      {error && <p role="alert">{error} <button type="button" onClick={() => setAttempt(n => n + 1)}>Повторить</button></p>}
      {available && !pending && !error && !names.length && <p>Сервер пока не предоставил инструментов.</p>}
      {names.map(name => <label key={name} className="checkbox">
        <input type="checkbox" checked={selected.includes(name)} onChange={event =>
          setSelected(event.target.checked ? [...selected, name] : selected.filter(item => item !== name))} />
        <span>{name.slice(prefix.length)}{tools.find(tool => tool.name === name)?.description &&
          <small className="field-note"> · {tools.find(tool => tool.name === name)?.description}</small>}</span>
      </label>)}
    </>}
  </fieldset>;
}
