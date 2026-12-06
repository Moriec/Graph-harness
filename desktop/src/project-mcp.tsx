import { useEffect, useState } from 'react';
import type { FormEvent } from 'react';
import { errorMessage } from './llm';
import type { ProjectResource } from './project-api';
import type { McpServer, McpTool } from './project-mcp-api';

export function ProjectMcp({ project, ready }: { project: ProjectResource; ready: boolean }) {
  const [servers, setServers] = useState<McpServer[]>([]);
  const [id, setId] = useState('');
  const [url, setUrl] = useState('');
  const [busy, setBusy] = useState(false);
  const [loading, setLoading] = useState(true);
  const [catalog, setCatalog] = useState<{ id: string; tools: McpTool[] }>();
  const [error, setError] = useState('');
  const [refresh, setRefresh] = useState(0);

  useEffect(() => {
    let current = true;
    if (ready) {
      setLoading(true);
      setError('');
      project.listMcpServers().then(result => {
        if (current) setServers(result);
      }).catch(failure => {
        if (current) setError(errorMessage(failure, 'Не удалось прочитать список серверов MCP.'));
      }).finally(() => {
        if (current) setLoading(false);
      });
    }
    return () => { current = false; };
  }, [project, ready, refresh]);

  const disabled = !ready || loading || busy;

  async function register(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (disabled) return;
    const endpoint = { id: id.trim(), url: url.trim() };
    setBusy(true);
    setError('');
    try {
      const tools = await project.registerMcpServer(endpoint);
      setCatalog({ id: endpoint.id, tools });
      setServers(current => [...current.filter(server => server.id !== endpoint.id), endpoint]
        .sort((a, b) => a.id.localeCompare(b.id)));
      setId('');
      setUrl('');
    } catch (failure) {
      setError(errorMessage(failure, 'Не удалось подключить сервер MCP.'));
    } finally {
      setBusy(false);
    }
  }

  async function discover(serverId: string) {
    if (disabled) return;
    setBusy(true);
    setError('');
    setCatalog(undefined);
    try {
      setCatalog({ id: serverId, tools: await project.discoverMcpTools(serverId) });
    } catch (failure) {
      setError(errorMessage(failure, 'Не удалось получить инструменты MCP.'));
    } finally {
      setBusy(false);
    }
  }

  return <section className="memory-workspace" aria-label="Серверы MCP">
    <h3>Серверы MCP</h3>
    <p className="field-note">Введите адрес работающего сервера Streamable HTTP на компьютере службы Graph Harness. Доступ к инструментам выдаётся в настройках вершины.</p>
    <form className="graph-form" onSubmit={register}>
      <label>Короткое имя сервера<input required pattern="[a-z][a-z0-9]{0,15}" maxLength={16} placeholder="research"
        title="От 1 до 16 строчных латинских букв и цифр, первый символ — буква"
        disabled={disabled} value={id} onChange={event => setId(event.target.value)} /></label>
      <label>Адрес MCP-сервера<input required type="url" placeholder="http://127.0.0.1:8809/mcp"
        disabled={disabled} value={url} onChange={event => setUrl(event.target.value)} /></label>
      <button disabled={disabled || !id.trim() || !url.trim()} type="submit">Подключить MCP</button>
    </form>
    {error && <p role="alert" className="notice error">{error}</p>}
    <button className="link-button" type="button" disabled={disabled}
      onClick={() => setRefresh(value => value + 1)}>Обновить список серверов</button>
    {busy && <p role="status">Запрашиваем инструменты MCP…</p>}
    {loading && ready && <p role="status">Загружаем серверы…</p>}
    {!loading && ready && !error && !servers.length && <p>В проекте пока нет серверов MCP.</p>}
    <ul>{servers.map(server =>
      <li key={server.id} className="surface"><strong>{server.id}</strong> <code>{server.url}</code>
        <button type="button" className="link-button" disabled={disabled}
          onClick={() => void discover(server.id)}>Инструменты {server.id}</button>
      </li>)}</ul>
    {catalog && <div className="surface">
      <h4>Инструменты {catalog.id}</h4>
      {catalog.tools.length ? <ul>{catalog.tools.map(tool => <li key={tool.name}>
        <code>{tool.name}</code>{tool.description && <p>{tool.description}</p>}
      </li>)}</ul> : <p>Сервер не предоставил совместимых инструментов.</p>}
    </div>}
  </section>;
}
