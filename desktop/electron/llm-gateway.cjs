const ERROR_MESSAGES = {
  invalid_input: 'Проверьте данные запроса и повторите попытку.',
  connection_not_found: 'Подключение не найдено.',
  role_not_found: 'Агент не найден.',
  connection_required: 'Выберите подключение и модель для агента.',
  chatgpt_sign_in_required: 'Войдите в ChatGPT, чтобы использовать это подключение.',
  sign_in_pending: 'Вход через ChatGPT уже начат.',
  oauth_failed: 'Не удалось войти через ChatGPT. Попробуйте снова.',
  storage_unavailable: 'Защищённое хранилище LLM недоступно.',
  openai_auth_failed: 'OpenAI отклонил API-ключ. Проверьте ключ подключения.',
  openai_rate_limit: 'Достигнут лимит запросов для подключения OpenAI.',
  chatgpt_usage_limit: 'Достигнут лимит использования для подключения ChatGPT.',
  model_unavailable: 'Выбранная модель недоступна для этого подключения.',
  openai_unavailable: 'OpenAI временно недоступен.',
  openai_rejected: 'OpenAI отклонил запрос.',
  openai_invalid_response: 'OpenAI вернул некорректный ответ.',
  inference_busy: 'Harness уже выполняет два запроса. Дождитесь завершения одного из них.',
  tool_check_failed: 'Модель не завершила проверку вызова функции.',
  transport_error: 'Локальной службе не удалось подключиться к OpenAI.',
};

function publicFields(value, fields) {
  return Object.fromEntries(fields.map((field) => [field, value[field]]));
}

const publicConnection = (connection) => publicFields(connection, ['id', 'label', 'kind', 'connected']);
const publicRole = (role) => publicFields(role, ['id', 'name', 'connectionId', 'model']);
const publicReply = (reply) => publicFields(reply, ['model', 'text', 'inputTokens', 'outputTokens']);

function pathId(id) {
  if (typeof id !== 'string' || !/^[A-Za-z0-9_-]{1,128}$/.test(id)) {
    throw new Error('Некорректный идентификатор LLM.');
  }
  return encodeURIComponent(id);
}

function requestBody(input, requiredFields, nullableFields = []) {
  const isString = (field) => typeof input?.[field] === 'string';
  if (!requiredFields.every(isString)
      || !nullableFields.every((field) => isString(field) || input?.[field] === null)) {
    throw new Error(ERROR_MESSAGES.invalid_input);
  }
  return publicFields(input, [...requiredFields, ...nullableFields]);
}

function authorizationUrl(value) {
  try {
    const url = new URL(value);
    if (url.origin === 'https://auth.openai.com' && url.pathname === '/api/accounts/authorize'
        && !url.username && !url.password && !url.href.includes('#')) {
      return url.href;
    }
  } catch {
    // Never include a malformed URL, which may contain the OAuth state, in an error.
  }
  throw new Error('ChatGPT вернул некорректный адрес авторизации.');
}

function createLlmGateway({ baseUrl, token, openExternal, storageMessage, browserSignIn = true }) {
  async function request(method, path, body, timeout = 30_000) {
    let response;
    try {
      const base = await (typeof baseUrl === 'function' ? baseUrl() : baseUrl);
      const headers = { Authorization: `Bearer ${token}` };
      if (body !== undefined) headers['Content-Type'] = 'application/json';
      response = await fetch(`${base}/api/v1/llm${path}`, {
        method,
        headers,
        body: body === undefined ? undefined : JSON.stringify(body),
        redirect: 'error',
        signal: AbortSignal.timeout(timeout),
      });
    } catch {
      throw new Error('Локальная служба LLM недоступна или не ответила вовремя.');
    }
    if (!response.ok) {
      const error = await response.json().catch(() => null);
      const code = error?.code;
      throw new Error(typeof code === 'string' && Object.hasOwn(ERROR_MESSAGES, code)
        ? ERROR_MESSAGES[code]
        : 'Не удалось выполнить запрос к локальной службе LLM.');
    }
    if (response.status === 204) return undefined;
    try {
      return await response.json();
    } catch {
      throw new Error('Локальная служба LLM вернула некорректный ответ.');
    }
  }

  // Keep cancellation ordered with browser launch, including cleanup after launch fails.
  let signInOperation = Promise.resolve();
  function queueSignIn(operation) {
    const result = signInOperation.then(operation);
    signInOperation = result.catch(() => {});
    return result;
  }

  return {
    async getLlmSettings() {
      const settings = await request('GET', '/settings');
      const storagePersistent = settings.storagePersistent === true;
      return {
        connections: settings.connections.map(publicConnection),
        roles: settings.roles.map(publicRole),
        oauth: publicFields(settings.oauth, ['status', 'message']),
        storagePersistent,
        storageMessage: storagePersistent ? null : storageMessage ?? settings.storageMessage ?? null,
      };
    },
    async addOpenAiConnection(input) {
      return publicConnection(await request('POST', '/connections/openai',
        requestBody(input, ['label', 'apiKey'])));
    },
    async removeLlmConnection(id) {
      await request('DELETE', `/connections/${pathId(id)}`);
    },
    startChatGptSignIn() {
      return queueSignIn(async () => {
        if (!browserSignIn) throw new Error('Вход через браузер доступен на компьютере службы.');
        const result = await request('POST', '/chatgpt/sign-in');
        try {
          const url = authorizationUrl(result?.authorizationUrl);
          try {
            await openExternal(url);
          } catch {
            throw new Error('Не удалось открыть браузер для входа через ChatGPT.');
          }
        } catch (error) {
          await request('DELETE', '/chatgpt/sign-in').catch(() => {});
          throw error;
        }
      });
    },
    cancelChatGptSignIn() {
      return queueSignIn(async () => {
        await request('DELETE', '/chatgpt/sign-in');
      });
    },
    forgetChatGptRegistration() {
      return queueSignIn(async () => {
        await request('DELETE', '/chatgpt/registration');
      });
    },
    async listLlmModels(id) {
      const models = await request('GET', `/connections/${pathId(id)}/models`);
      return models.map((model) => publicFields(model, ['id', 'label']));
    },
    async saveLlmRole(id, input) {
      return publicRole(await request('PUT', `/roles/${pathId(id)}`,
        requestBody(input, ['name'], ['connectionId', 'model'])));
    },
    async deleteLlmRole(id) {
      await request('DELETE', `/roles/${pathId(id)}`);
    },
    async respondAsLlmRole(id, input) {
      return publicReply(await request('POST', `/roles/${pathId(id)}/respond`,
        requestBody(input, ['prompt']), 150_000));
    },
    async testLlmRole(id) {
      return publicReply(await request('POST', `/roles/${pathId(id)}/test`, undefined, 240_000));
    },
  };
}

module.exports = { createLlmGateway };
