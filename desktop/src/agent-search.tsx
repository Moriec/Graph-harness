import { useRef, useState } from 'react';
import { Search, X } from 'lucide-react';
import type { GraphAgent, KernelTask } from './project-api';

export function AgentSearch({
  agents,
  tasks,
  select,
}: {
  agents: GraphAgent[];
  tasks: KernelTask[];
  select: (id: string) => void;
}) {
  const dialog = useRef<HTMLDialogElement>(null);
  const [query, setQuery] = useState('');
  const term = query.trim().toLocaleLowerCase();
  const involved = new Set(
    tasks
      .filter((task) => task.title.toLocaleLowerCase().includes(term))
      .flatMap((task) => [task.authorAgentId, task.assigneeAgentId, task.targetAgentId]),
  );
  const matches = agents.filter(
    (agent) => agent.name.toLocaleLowerCase().includes(term) || involved.has(agent.id),
  );
  function choose(id: string) {
    dialog.current?.close();
    select(id);
  }
  return (
    <>
      <button
        type="button"
        className="find-agent"
        title="Поиск агента · Ctrl / ⌘ K"
        aria-label="Поиск агента"
        onClick={() => {
          setQuery('');
          dialog.current?.showModal();
        }}
      >
        <Search />
      </button>
      <dialog ref={dialog} className="agent-search" aria-label="Поиск агента">
        <form
          onSubmit={(event) => {
            event.preventDefault();
            if (matches.length) choose(matches[0].id);
          }}
        >
          <input
            type="search"
            autoFocus
            aria-label="Имя агента"
            placeholder="Агент или поручение"
            value={query}
            onChange={(event) => setQuery(event.target.value)}
          />
          <button type="button" aria-label="Закрыть" onClick={() => dialog.current?.close()}>
            <X />
          </button>
        </form>
        {!matches.length && <p role="status">Агенты не найдены</p>}
        {matches.map((agent) => (
          <button key={agent.id} onClick={() => choose(agent.id)}>
            {agent.name}
            <small>{agent.id.slice(0, 8)}</small>
          </button>
        ))}
      </dialog>
    </>
  );
}
