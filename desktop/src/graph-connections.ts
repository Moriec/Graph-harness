import type { GraphLink } from './project-api';

export interface AgentConnection {
  id: string;
  source: string;
  target: string;
  reciprocal: boolean;
  directions: GraphLink[];
}

export function agentConnections(links: GraphLink[]): AgentConnection[] {
  const pairs = new Map<string, AgentConnection>();
  for (const link of links) {
    const { fromAgentId: source, toAgentId: target } = link;
    const id = JSON.stringify([source, target].sort());
    const existing = pairs.get(id);
    if (existing) {
      existing.directions.push(link);
      if (source !== existing.source) existing.reciprocal = true;
    } else {
      pairs.set(id, { id, source, target, reciprocal: false, directions: [link] });
    }
  }
  return [...pairs.values()];
}

export function connectAgents(links: GraphLink[], source: string, target: string, extra?: 'task' | 'handoff') {
  if (source === target) return links;
  let result = links;
  for (const [fromAgentId, toAgentId] of [[source, target], [target, source]]) {
    const needed = fromAgentId === source && extra ? ['question', extra] : ['question'];
    const matching = result.filter(link => link.fromAgentId === fromAgentId && link.toAgentId === toAgentId);
    if (!matching.length) {
      result = [...result, { fromAgentId, toAgentId, permissions: needed }];
      continue;
    }
    const existing = matching[0];
    const missing = needed.filter(permission => !matching.some(link => link.permissions?.includes(permission)));
    if (missing.length) {
      result = result.map(link => link === existing
        ? { ...link, permissions: [...(link.permissions ?? []), ...missing] } : link);
    }
  }
  return result;
}
