export const apiKeyProviders = {
  OPENAI: 'OpenAI',
  ANTHROPIC: 'Anthropic',
  GEMINI: 'Gemini',
  ZAI: 'Z.AI (GLM)',
} as const;

export type ApiKeyProvider = keyof typeof apiKeyProviders;

export interface Connection {
  id: string;
  label: string;
  kind: 'CHATGPT_PLUS' | `${ApiKeyProvider}_API_KEY`;
  connected: boolean;
}

export interface Role {
  id: string;
  name: string;
  connectionId: string | null;
  model: string | null;
}

export interface Model {
  id: string;
  label: string;
}

export interface Settings {
  connections: Connection[];
  roles: Role[];
  oauth: {
    status: 'IDLE' | 'PENDING' | 'ERROR';
    message: string | null;
    verificationUrl: string | null;
    userCode: string | null;
  };
  storagePersistent: boolean;
  storageMessage: string | null;
}

export interface Reply {
  model: string;
  text: string;
  inputTokens: number | null;
  outputTokens: number | null;
}

export interface Harness {
  getBackendHealth(): Promise<boolean>;
  getLlmSettings(): Promise<Settings>;
  addOpenAiConnection(input: { label: string; apiKey: string }): Promise<Connection>;
  addApiKeyConnection(input: { provider: ApiKeyProvider; label: string; apiKey: string }): Promise<Connection>;
  openChatGptDevicePage(): Promise<void>;
  removeLlmConnection(id: string): Promise<void>;
  startChatGptSignIn(): Promise<void>;
  cancelChatGptSignIn(): Promise<void>;
  forgetChatGptRegistration(): Promise<void>;
  listLlmModels(id: string): Promise<Model[]>;
  saveLlmRole(id: string, input: Omit<Role, 'id'>): Promise<Role>;
  deleteLlmRole(id: string): Promise<void>;
  respondAsLlmRole(id: string, input: { prompt: string }): Promise<Reply>;
  testLlmRole(id: string): Promise<Reply>;
}

declare global {
  interface Window {
    harness?: Harness;
  }
}

export const chatGptConnectionId = 'chatgpt-plus';

const providerByKind = {
  OPENAI_API_KEY: apiKeyProviders.OPENAI,
  ANTHROPIC_API_KEY: apiKeyProviders.ANTHROPIC,
  GEMINI_API_KEY: apiKeyProviders.GEMINI,
  ZAI_API_KEY: apiKeyProviders.ZAI,
};

export function connectionName(connection: Connection) {
  return connection.kind === 'CHATGPT_PLUS'
    ? connection.label
    : `${connection.label} · ${providerByKind[connection.kind]}`;
}

export function errorMessage(error: unknown, fallback: string) {
  if (!(error instanceof Error)) return fallback;
  return error.message.replace(/^Error invoking remote method '[^']+': (?:Error: )?/, '').trim() || fallback;
}
