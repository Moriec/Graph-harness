function projectPath(id) {
  if (typeof id !== 'string' || !/^[a-f0-9-]{36}$/.test(id)) {
    throw new Error('Некорректный ID проекта.');
  }
  return `/projects/${id}`;
}

function resourceId(value) {
  if (typeof value !== 'string' || value.length > 200 || !value || value === '.' || value === '..') {
    throw new Error('Некорректный ID объекта проекта.');
  }
  return encodeURIComponent(value);
}

function calendarSessionQuery(sessionId) {
  return sessionId === undefined ? '' : '?sessionId=' + resourceId(sessionId);
}

function usageQuery(filter) {
  const values = new URLSearchParams();
  for (const name of ['projectId', 'connectionId', 'runId', 'from', 'until']) {
    const value = filter?.[name];
    if (typeof value === 'string' && value.length && value.length <= 200) values.set(name, value);
  }
  return values;
}

function runUsageQuery(id, runId) {
  projectPath(id);
  if (typeof runId !== 'string' || !/^[a-f0-9-]{36}$/.test(runId)) throw new Error('Некорректный ID запуска.');
  return usageQuery({ projectId: id, runId });
}

function memoryPath(id, sessionId) {
  return `${projectPath(id)}/sessions/${resourceId(sessionId)}/memory`;
}

// Upstream errors may echo submitted credentials. Only local messages cross Telegram IPC.
const telegramErrors = new Map([
  ['telegram_bot_mismatch', 'К этому профилю подключён другой бот. Для другого аккаунта выберите «Сменить бота».'],
  ['telegram_replacement_stale', 'Проверка устарела. Нажмите «Отмена» и заново выберите нового бота.'],
  ['telegram_replacement_invalid', 'Для смены нужен токен другого бота. Токен текущего можно обновить отдельно.'],
  ['telegram_replacement_busy', 'Бот обрабатывает сообщение. Повторите подтверждение через несколько секунд.'],
  ['telegram_legacy_binding', 'Запустите службу с прежним файлом токена, чтобы подтвердить бота для существующей привязки.'],
  ['telegram_busy', 'Telegram обслуживает другой экземпляр службы. Настройте бота в нём или остановите этот экземпляр.'],
  ['telegram_managed_externally', 'Токен задан в настройках запуска службы. Измените его в указанном там файле.'],
  ['telegram_storage_unavailable', 'Защищённое хранилище токена недоступно. Проверьте настройки хранилища на хосте службы.'],
  ['telegram_unavailable', 'Не удалось связаться с Telegram. Проверьте подключение службы и повторите попытку.'],
  ['telegram_already_bound', 'Чат уже привязан.'],
]);

function createKernelClient({ endpoint, token }) {
  async function request(method, path, body, timeout = 8_000, allowEmpty = false) {
    let response;
    try {
      const url = await endpoint();
      const headers = { Authorization: `Bearer ${token}` };
      if (body !== undefined) headers['Content-Type'] = 'application/json';
      response = await fetch(`${url}/api/v1/kernel${path}`, {
        method, headers, body: body === undefined ? undefined : JSON.stringify(body),
        redirect: 'error', signal: AbortSignal.timeout(timeout),
      });
    } catch {
      throw new Error('Нет связи с выбранной службой.');
    }
    if (allowEmpty && response.status === 204) return null;
    const value = await response.json().catch(() => null);
    if (!response.ok || value === null) {
      if (response.status === 404 && (path.endsWith('/delegation/team') || path.endsWith('/delegation/graph'))) {
        throw new Error('Командный запуск недоступен (HTTP 404). Проверьте, что запуск существует, и обновите службу Graph Harness до версии с поддержкой этого режима поручений.');
      }
      if (value?.code === 'preset_grants_managed') {
        throw new Error('Доступом к подключениям управляет администратор службы. Попросите его разрешить подключение для этого проекта.');
      }
      const referenceError = value?.code === 'preset_reference_unresolved' || value?.code === 'agent_template_reference_unresolved';
      const message = referenceError
        ? 'Для входного агента недоступен ресурс. Проверьте подключение, навыки и MCP в настройках графа и допуск проекта к подключению на хосте службы.'
        : value?.message || (response.status === 404
        ? 'Служба не нашла запрошенный ресурс.' : 'Служба не выполнила запрос проекта.');
      const error = new Error(`${message} (HTTP ${response.status})`);
      error.code = value?.code;
      throw error;
    }
    return value;
  }

  async function telegramStatus(method, body, path = '/personal/telegram') {
    let value;
    try {
      value = await request(method, path, body, 25_000);
    } catch (error) {
      const fallback = method !== 'GET' ? 'Не удалось подключить бота. Проверьте токен и доступ службы к Telegram.'
        : 'Не удалось получить состояние Telegram.';
      throw Error(telegramErrors.get(error.code) ?? fallback);
    }
    const { configured, bound, botUsername, modelReplies, managedExternally } = value;
    if ([configured, bound, modelReplies, managedExternally].some(flag => typeof flag !== 'boolean')
        || !(botUsername === null || typeof botUsername === 'string' && /^[A-Za-z0-9_]{1,32}$/.test(botUsername))) {
      throw Error('Служба вернула неизвестный формат настроек Telegram. Проверьте версию службы.');
    }
    return { configured, bound, botUsername, modelReplies, managedExternally };
  }

  async function calendarConnection(method, body) {
    try {
      const { connected, managedExternally } = await request(method, '/personal/calendar/connection', body);
      if (typeof connected !== 'boolean' || typeof managedExternally !== 'boolean') throw Error();
      return { connected, managedExternally };
    } catch {
      throw Error(method === 'GET' ? 'Не удалось получить состояние Google Calendar.' : 'Не удалось сохранить подключение Google Calendar.');
    }
  }

  function budgetScope(id, runId) {
    projectPath(id);
    if (runId !== null) resourceId(runId);
    return { projectId: id, runId };
  }

  return {
    readBudget(id, runId) {
      const scope = budgetScope(id, runId);
      const query = new URLSearchParams({ projectId: scope.projectId });
      if (scope.runId !== null) query.set('runId', scope.runId);
      return request('GET', `/gateway-usage/budget?${query}`, undefined, undefined, true);
    },
    saveBudget(id, runId, input) {
      return request('PUT', '/gateway-usage/budget', { ...budgetScope(id, runId), expectedVersion: input.expectedVersion,
        tokenLimit: input.tokenLimit, moneyLimit: input.moneyLimit });
    },
    registerComparisonBudget(id, runId) {
      return request('PUT', '/gateway-usage/comparison-budget', budgetScope(id, runId), undefined, true);
    },
    workDecisions: (id) => request('GET', `${projectPath(id)}/work-decisions`),
    commandReview: (id, ticket) => request('GET', `${projectPath(id)}/command-reviews/${resourceId(ticket)}`),
    commandReviews: (id) => request('GET', `${projectPath(id)}/command-reviews`),
    decideCommand(id, review, approve) {
      if (typeof approve !== 'boolean') throw new Error('Подтвердите или отклоните указанную команду.');
      return request('POST', `${projectPath(id)}/command-reviews/${resourceId(review)}/decision`, { approve }, 45_000);
    },
    memoryProposals: (id, sessionId) => request('GET', `${memoryPath(id, sessionId)}/proposals`),
    confirmMemoryProposal: (id, sessionId, proposalId) => request(
      'POST', `${memoryPath(id, sessionId)}/proposals/${resourceId(proposalId)}/confirm`, { confirmed: true }, 23_000,
    ),
    skipMemoryProposal: (id, sessionId, proposalId) => request(
      'POST', `${memoryPath(id, sessionId)}/proposals/${resourceId(proposalId)}/skip`, undefined, undefined, true,
    ),
    forgetMemoryProposal: (id, sessionId, proposalId) => request(
      'POST', `${memoryPath(id, sessionId)}/proposals/${resourceId(proposalId)}/forget`, { confirmed: true }, undefined, true,
    ),
    savedConversationMemory: (id, sessionId) => request('GET', `${memoryPath(id, sessionId)}/saved`),
    deletePersonalSession: (id, sessionId, commandId, forgetMemoryIds) => request(
      'POST', `${projectPath(id)}/sessions/${resourceId(sessionId)}/delete`, { commandId, forgetMemoryIds },
    ),
    memorySearch(id, sessionId, filter) {
      const parameters = new URLSearchParams();
      for (const name of ['query', 'id', 'taskId']) {
        const value = filter?.[name];
        if (typeof value === 'string' && value.trim()) parameters.set(name, value.trim());
      }
      return request('GET', `${memoryPath(id, sessionId)}?${parameters}`, undefined, 23_000);
    },
    memorySource: (id, sessionId, findingId) => request(
      'GET', `${memoryPath(id, sessionId)}/${resourceId(findingId)}/source`,
    ),
    usageSummary: (filter) => request('GET', `/observability/summary?${usageQuery(filter)}`),
    runTraces: (id, runId) => request('GET', `/observability/traces?${runUsageQuery(id, runId)}`),
    runChecks: (id, runId) => request('GET', `/observability/checks?${runUsageQuery(id, runId)}`),
    listAgentTemplates: () => request('GET', '/agent-templates'),
    createAgentTemplate: (configuration) => request('POST', '/agent-templates', configuration),
    editAgentTemplate: (id, body) => request('PUT', `/agent-templates/${resourceId(id)}`, body),
    removeAgentTemplate: (id, version) => request('DELETE',
      `/agent-templates/${resourceId(id)}?${new URLSearchParams({ version: String(version) })}`,
      undefined, undefined, true),
    previewAgentTemplate: (id, selection) => request('POST', `${projectPath(id)}/agent-template-preview`, selection),
    addAgentTemplate: (id, body) => request('POST', `${projectPath(id)}/agent-template`, body),
    listMcpServers: (id) => request('GET', `${projectPath(id)}/mcp-servers`),
    registerMcpServer: (id, server) => request('POST', `${projectPath(id)}/mcp-servers`, { id: server.id, url: server.url }, 25_000),
    discoverMcpTools: (id, server) => request('GET', `${projectPath(id)}/mcp-servers/${resourceId(server)}/tools`, undefined, 25_000),
    listPresets: () => request('GET', '/presets'),
    createPreset: (body) => request('POST', '/presets', body),
    preset: (id, version) => request('GET',
      `/presets/${resourceId(id)}?${new URLSearchParams({ version: String(version) })}`,
    ),
    renamePreset: (id, name) => request('PATCH', `/presets/${resourceId(id)}`, { name }),
    savePresetVersion: (id, body) => request('POST', `/presets/${resourceId(id)}/versions`, body),
    comparisons: (id) => request('GET', `${projectPath(id)}/comparisons`),
    previewComparison: (id, body) => request('POST', `${projectPath(id)}/comparisons/preview`, body),
    startComparison: (id, body) => request('POST', `${projectPath(id)}/comparisons`, body),
    comparison: (id, comparisonId) => request('GET', `${projectPath(id)}/comparisons/${resourceId(comparisonId)}`),
    previewPreset: (id, selection) => request('POST', `${projectPath(id)}/preset-preview`, selection),
    allowPresetConnection: (id, connection) => request('PUT',
      `${projectPath(id)}/preset-connections/${resourceId(connection)}`, { confirmed: true }, 8_000, true),
    applyPreset: (id, body) => request('POST', `${projectPath(id)}/preset`, body),
    listProjects: () => request('GET', '/projects'),
    async removeProject(id) {
      await request('DELETE', projectPath(id), undefined, undefined, true);
    },
    createProject(name, commandId) {
      return request('POST', '/projects/create', { name, commandId }, 20_000);
    },
    openProject(directory) {
      if (typeof directory !== 'string' || !directory.trim() || directory.length > 4096) {
        throw new Error('Укажите путь к репозиторию на хосте службы.');
      }
      return request('POST', '/projects', { directory });
    },
    messages(id, sessionId) {
      if (typeof sessionId !== 'string' || !/^[a-f0-9-]{36}$/.test(sessionId)) {
        throw new Error('Некорректный ID сессии.');
      }
      return request('GET', `${projectPath(id)}/sessions/${sessionId}/messages`);
    },
    snapshot: (id) => request('GET', `${projectPath(id)}/snapshot`),
    acceptance: (id, runId) => request('GET',
      `${projectPath(id)}/runs/${resourceId(runId)}/acceptance`,
    ),
    applyPatch: (id, runId, body) => request('POST',
      `${projectPath(id)}/runs/${resourceId(runId)}/acceptance/apply`, body, 30_000,
    ),
    executeTurn: (id, sessionId, commandId, text) => request(
      'POST', `${projectPath(id)}/sessions/${resourceId(sessionId)}/turns`, { commandId, text, ownerDirected: true }, 100_000,
    ),
    telegramStatus: () => telegramStatus('GET'),
    configureTelegram(token) {
      if (typeof token !== 'string' || token.length > 512 || !/^\d+:[A-Za-z0-9_-]+$/.test(token.trim())) {
        throw Error('Укажите токен Telegram от BotFather.');
      }
      return telegramStatus('PUT', { token: token.trim() });
    },
    async previewTelegramReplacement(token) {
      if (typeof token !== 'string' || token.length > 512 || !/^\d+:[A-Za-z0-9_-]+$/.test(token.trim())) {
        throw Error('Укажите токен Telegram от BotFather.');
      }
      try {
        const { confirmationId, botUsername } = await request('POST', '/personal/telegram/replacement', { token: token.trim() }, 25_000);
        if (!/^[A-Za-z0-9_-]{1,128}$/.test(confirmationId ?? '') || !/^[A-Za-z0-9_]{1,32}$/.test(botUsername ?? '')) throw Error();
        return { confirmationId, botUsername };
      } catch (error) {
        throw Error(telegramErrors.get(error.code) ?? 'Не удалось проверить нового бота. Проверьте токен и соединение.');
      }
    },
    confirmTelegramReplacement(confirmationId) {
      return telegramStatus('POST', { confirmationId }, '/personal/telegram/replacement/confirm');
    },
    async createTelegramBinding() {
      try {
        const { code, expiresAt } = await request('POST', '/personal/telegram/bind');
        if (typeof code !== 'string' || !/^[A-Za-z0-9_-]{1,128}$/.test(code)
            || typeof expiresAt !== 'string' || !Number.isFinite(Date.parse(expiresAt))) throw Error();
        return { code, expiresAt };
      } catch (error) {
        throw Error(telegramErrors.get(error.code) ?? 'Не удалось получить код привязки.');
      }
    },
    openPersonal: () => request('POST', '/personal'),
    createPersonalSession: (id, commandId) => request('POST', `${projectPath(id)}/personal-sessions`, { commandId }),
    calendarConnection: () => calendarConnection('GET'),
    saveCalendarConnection: ({ clientId, clientSecret, refreshToken }) =>
      calendarConnection('PUT', { clientId, clientSecret, refreshToken }),
    calendarProposals: (sessionId) => request('GET', '/personal/calendar/proposals' + calendarSessionQuery(sessionId)),
    confirmCalendarProposal: (id, sessionId) => request(
      'POST', `/personal/calendar/proposals/${resourceId(id)}/confirm${calendarSessionQuery(sessionId)}`, undefined, 60_000,
    ),
    sessionWork: (id, sessionId) => request('GET', `${projectPath(id)}/sessions/${resourceId(sessionId)}/work`),
    board: (id) => request('GET', `${projectPath(id)}/board`),
    documents: (id) => request('GET', `${projectPath(id)}/documents`),
    document: (id, skill) => request('GET', `${projectPath(id)}/document${skill === null ? '' : '?' + new URLSearchParams({ skill })}`),
    saveDocument: (id, edit) => request('PUT', `${projectPath(id)}/document`, edit, 30_000),
    saveGraph: (id, graph) => request('PUT', `${projectPath(id)}/graph`, graph),
    savePosition: (id, agentId, commandId, { x, y }) => request(
      'PUT', `${projectPath(id)}/layout/${resourceId(agentId)}`, { commandId, x, y },
    ),
    publishTask: (id, runId, task) => request(
      'POST', `${projectPath(id)}/runs/${resourceId(runId)}/tasks`, task,
    ),
    claimTask: (id, taskId, body) => request(
      'POST', `${projectPath(id)}/tasks/${resourceId(taskId)}/claim`, body,
    ),
    completeTask: (id, taskId, body) => request(
      'POST', `${projectPath(id)}/tasks/${resourceId(taskId)}/complete`, body,
    ),
    async changes(id, cursor) {
      if (typeof cursor !== 'string' || cursor.length > 160) throw new Error('Некорректный курсор событий.');
      try {
        return { page: await request('GET', `${projectPath(id)}/events?${new URLSearchParams({ after: cursor })}`) };
      } catch (error) {
        if (error.code !== 'cursor_unavailable') throw error;
        return { snapshot: await request('GET', `${projectPath(id)}/snapshot`) };
      }
    },
    startDelegation(id, runId, input) {
      const path = `${projectPath(id)}/runs/${resourceId(runId)}/delegation`;
      const team = input.dispatcherId != null || input.testerId != null;
      return request('POST', team ? path + '/team' : path, input);
    },
    startGraphDelegation: (id, runId, input) => request('POST', `${projectPath(id)}/runs/${resourceId(runId)}/delegation/graph`, input),
    retryGraphDelegation: (id, runId, commandId) => request('POST', `${projectPath(id)}/runs/${resourceId(runId)}/delegation/graph/retry`, { commandId }),
    delegation: (id, runId) => request('GET', `${projectPath(id)}/runs/${resourceId(runId)}/delegation`),
    startRun(id, commandId, goal, criteria = []) {
      if (typeof goal !== 'string' || !goal.trim() || goal.length > 1000) throw new Error('Укажите цель запуска.');
      if (typeof commandId !== 'string' || !/^[a-f0-9-]{36}$/.test(commandId)) {
        throw new Error('Некорректный ID команды.');
      }
      return request('POST', `${projectPath(id)}/runs`, { commandId, goal, criteria });
    },
  };
}

module.exports = { createKernelClient };
