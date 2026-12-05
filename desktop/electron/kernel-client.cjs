function projectPath(id) {
  if (typeof id !== 'string' || !/^[a-f0-9-]{36}$/.test(id)) {
    throw new Error('Некорректный ID проекта.');
  }
  return `/projects/${id}`;
}

function createKernelClient({ endpoint, token }) {
  async function request(method, path, body) {
    let response;
    try {
      const url = await endpoint();
      const headers = { Authorization: `Bearer ${token}` };
      if (body !== undefined) headers['Content-Type'] = 'application/json';
      response = await fetch(`${url}/api/v1/kernel${path}`, {
        method, headers, body: body === undefined ? undefined : JSON.stringify(body),
        redirect: 'error', signal: AbortSignal.timeout(8_000),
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
