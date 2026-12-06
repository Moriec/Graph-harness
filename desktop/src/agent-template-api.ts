import type { Harness } from './llm';
import type { GraphAgent } from './project-api';

export interface AgentConfiguration {
  name: string;
  description?: string | null;
  instructions?: string | null;
  route?: { connectionId: string; model: string; effort?: string | null } | null;
  permissions?: string[];
  skillRefs?: string[];
  mcpRefs?: string[];
  fileRoots?: string[] | null;
  taskLimit?: number | null;
}

export interface AgentTemplate { id: string; version: number; configuration: AgentConfiguration; }
export interface AgentTemplateSelection { templateId: string; version: number; }
export interface AgentTemplateAdd extends AgentTemplateSelection { commandId: string; expectedRevision: number; }
export interface AgentTemplateEdit { expectedVersion: number; configuration: AgentConfiguration; }
export interface AgentTemplatePreview { unresolved: { type: string; key: string }[]; }

export function agentTemplatesApi(api: Harness, targetId: number) {
  return {
    list: () => api.listAgentTemplates(targetId),
    create: (configuration: AgentConfiguration) => api.createAgentTemplate(targetId, configuration),
    edit: (id: string, input: AgentTemplateEdit) => api.editAgentTemplate(targetId, id, input),
    remove: (id: string, version: number) => api.removeAgentTemplate(targetId, id, version),
  };
}
export type AgentTemplatesApi = ReturnType<typeof agentTemplatesApi>;

export function templateConfiguration(agent: GraphAgent): AgentConfiguration {
  const { name, instructions, permissions, skillRefs, mcpRefs, route, description, fileRoots, taskLimit } = agent;
  return {
    name, instructions, permissions, skillRefs, mcpRefs,
    route: route?.connectionId && route.model ? {
      connectionId: route.connectionId, model: route.model, effort: route.effort,
    } : undefined,
    description: typeof description === 'string' ? description : undefined,
    fileRoots: Array.isArray(fileRoots) ? fileRoots : fileRoots === null ? [] : undefined,
    taskLimit: typeof taskLimit === 'number' ? taskLimit : undefined,
  };
}
