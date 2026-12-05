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

function createKernelClient({ endpoint, token }) {
  async function request(method, path, body, timeout = 8_000) {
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
    const value = await response.json().catch(() => null);
    if (!response.ok || value === null) {
      const error = new Error(value?.message || 'Служба не выполнила запрос проекта.');
      error.code = value?.code;
      throw error;
    }
    return value;
  }

  return {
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
    applyPreset: (id, body) => request('POST', `${projectPath(id)}/preset`, body),
    listProjects: () => request('GET', '/projects'),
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
      'POST', `${projectPath(id)}/sessions/${resourceId(sessionId)}/turns`, { commandId, text }, 100_000,
    ),
    openPersonal: () => request('POST', '/personal'),
    board: (id) => request('GET', `${projectPath(id)}/board`),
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
    startRun(id, commandId, goal) {
      if (typeof goal !== 'string' || !goal.trim() || goal.length > 1000) throw new Error('Укажите цель запуска.');
      if (typeof commandId !== 'string' || !/^[a-f0-9-]{36}$/.test(commandId)) {
        throw new Error('Некорректный ID команды.');
      }
      return request('POST', `${projectPath(id)}/runs`, { commandId, goal, criteria: [] });
    },
  };
}

module.exports = { createKernelClient };
