import type { Harness } from './llm';

export interface UsageFilter {
  projectId?: string;
  connectionId?: string;
  runId?: string;
  from?: string;
  until?: string;
}

interface Amount { currency: string; source: string; amount: number; }
interface Units { inputTokens: number | null; cachedInputTokens: number | null; outputTokens: number | null; }
interface Cache { percentage: number | null; measured: number; total: number; }
interface UsageTotals {
  calls: number; cache: Cache; money: Amount[]; unknownPrices: number; usage: Units;
}
interface UsageGroup extends UsageTotals { key: string; }
interface ProviderQuota {
  connectionId: string; scope: string; window: string | null; unit: string; remaining: number;
  observedAt: string; resetsAt: string | null;
}
interface Budget {
  projectId: string | null; runId: string | null; unit: string; limit: number | null;
  remaining: number | null; source: string;
}

export interface UsageSummary {
  gatewaySource: string | null;
  gatewayState: 'loaded' | 'not_configured' | 'unavailable';
  connections: string[];
  summary: UsageTotals & {
    byModel: UsageGroup[]; byRun: UsageGroup[];
    providerQuotas: ProviderQuota[]; budgets: Budget[];
  };
}

export interface TraceSpan {
  id: string;
  parentId: string;
  kind: string;
  tool: string | null;
  state: string;
  dispatch: string | null;
  startedAt: string;
  latencyMs: number;
  telemetry: { model: string | null; providerRequestId: string | null; usage: Units } | null;
}
export interface RunCheck {
  sequence: number;
  checkId: string;
  criterionId: string;
  patchVersion: number;
  criteriaVersion: number;
  state: string;
}
export interface RunTrace {
  context: {
    traceId: string; projectId: string; runId: string; agentId: string; sessionId: string;
    connectionId: string | null; model: string | null; startedAt: string;
  };
  state: string;
  latencyMs: number | null;
  spans: TraceSpan[];
}

export function observabilityApi(api: Harness, targetId: number) {
  return {
    summary: (filter: UsageFilter) => api.getUsageSummary(targetId, filter),
  };
}
