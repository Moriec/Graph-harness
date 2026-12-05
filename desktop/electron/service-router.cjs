const { checkHealth, proveIdentity } = require('./backend.cjs');
const { createKernelClient } = require('./kernel-client.cjs');
const { createLlmGateway } = require('./llm-gateway.cjs');

const localTarget = { mode: 'local', label: 'Этот компьютер', address: '', id: 0 };

function remoteTarget(input) {
  const match = /^(?:http:\/\/)?(127\.0\.0\.1:[1-9]\d{0,4})$/.exec(input.address);
  if (!match || Number(match[1].split(':')[1]) > 65535) {
    throw new Error('Укажите адрес туннеля в формате 127.0.0.1:порт.');
  }
  const label = typeof input.label === 'string' ? input.label.trim() : '';
  if (!label || label.length > 100) throw new Error('Укажите имя удалённого хоста.');
  return { mode: 'remote', label, address: match[1] };
}

function restoreTarget(input) {
  if (input === null || input?.mode === 'local') return localTarget;
  try {
    return { ...remoteTarget(input), id: 0, needsToken: true };
  } catch {
    return { mode: 'remote', label: 'Удалённая служба', address: '', id: 0, needsToken: true };
  }
}

function createServiceRouter({ local, openExternal, initialTarget = null, saveTarget = async () => {} }) {
  let selected = restoreTarget(initialTarget);
  let active;
  let localService;
  let revision = 0;
  let saving = Promise.resolve();

  function persist(target) {
    const next = saving.then(() => saveTarget(target));
    saving = next.catch(() => {});
    return next;
  }

  async function current() {
    if (selected.mode === 'remote') {
      if (!active) throw new Error('Введите токен выбранной удалённой службы.');
      return active;
    }
    localService ??= Promise.resolve().then(local).catch((error) => {
      localService = undefined;
      throw error;
    });
    return localService;
  }

  return {
    target: () => selected,
    async select(input) {
      if (input?.mode === 'local') {
        active = undefined;
        selected = { ...localTarget, id: ++revision };
        await persist({ mode: 'local' });
        return selected;
      }
      if (input?.mode !== 'remote') throw new Error('Выберите режим подключения.');
      const descriptor = remoteTarget(input);
      const id = ++revision;
      active = undefined;
      selected = { ...descriptor, id, needsToken: true };
      await persist(descriptor);
      const { token } = input;
      if (typeof token !== 'string' || !/^[!-~]{8,512}$/.test(token)) {
        throw new Error('Введите токен API службы.');
      }
      const { address } = descriptor;
      const url = `http://${address}`;
      async function endpoint() {
        await proveIdentity(url, token);
        return url;
      }
      const health = async () => checkHealth(await endpoint(), token);
      try {
        await health();
      } catch {
        throw new Error('Не удалось подключиться к удалённой службе. Проверьте туннель и токен.');
      }
      if (revision !== id) throw new Error('Выбран другой адрес службы.');
      active = {
        health,
        kernel: createKernelClient({ endpoint, token }),
        llm: createLlmGateway({ baseUrl: endpoint, token, openExternal, browserSignIn: false }),
      };
      selected = { ...descriptor, id };
      return selected;
    },
    async health() {
      try {
        return (await (await current()).health()).status === 'ok';
      } catch {
        return false;
      }
    },
    async invokeLlm(targetId, method, ...args) {
      if (targetId !== selected.id) throw new Error('Служба изменилась.');
      return (await current()).llm[method](...args);
    },
    async invokeKernel(targetId, method, ...args) {
      if (targetId !== selected.id) throw new Error('Служба проекта изменилась.');
      return (await current()).kernel[method](...args);
    },
    async stopLocalForSmoke() {
      (await localService)?.stopForSmoke();
    },
  };
}

module.exports = { createServiceRouter };
