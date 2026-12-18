import { Bot, Braces, ClipboardCheck, FileSearch, FlaskConical, Layers, ListFilter, Network, Orbit, Search, Settings2, ShieldCheck, Workflow } from 'lucide-react';

const specialties = [
  [/фронт|б[эе]к[еэ]нд|разработ|frontend|backend|developer/i, Braces],
  [/архитект|architect/i, Network],
  [/тест|test|\bqa\b/i, FlaskConical],
  [/анали|документ|редактор|analyst/i, FileSearch],
  [/дизайн|данные|design|data/i, Layers],
  [/безопас|security/i, ShieldCheck],
  [/ревью|review/i, ClipboardCheck],
  [/исслед|research/i, Search],
  [/продакт|product/i, ListFilter],
  [/инфра|infra/i, Settings2],
  [/релиз|release/i, Workflow],
] as const;

export function AgentIcon({ name, entry }: { name: string; entry?: boolean }) {
  const Icon = entry ? Orbit : specialties.find(([pattern]) => pattern.test(name))?.[1] ?? Bot;
  return <Icon aria-hidden="true" />;
}
