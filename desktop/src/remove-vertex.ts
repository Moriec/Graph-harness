import type { KernelGraph } from './project-api';

export function withoutVertex(graph: KernelGraph, id: string, replacement: string | null) {
  const agents = graph.agents.filter(agent => agent.id !== id);
  let entryAgentId = graph.entryAgentId;
  if (entryAgentId === id) {
    if (agents.length && !agents.some(agent => agent.id === replacement)) {
      throw new Error('Выберите агента, который будет принимать новые поручения.');
    }
    entryAgentId = agents.length ? replacement : null;
  }
  const links = graph.links.filter(link => link.fromAgentId !== id && link.toAgentId !== id);
  return { agents, links, entryAgentId };
}
