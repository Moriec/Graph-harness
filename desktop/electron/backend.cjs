const { spawn } = require('node:child_process');
const { createHmac, randomBytes, timingSafeEqual } = require('node:crypto');
const { closeSync, openSync } = require('node:fs');
const { link, mkdir, readFile, unlink, writeFile } = require('node:fs/promises');
const { join } = require('node:path');
const { setTimeout: delay } = require('node:timers/promises');
const { createKernelClient } = require('./kernel-client.cjs');
const { createLlmGateway } = require('./llm-gateway.cjs');

function javaCommand({ packaged, resourcesPath }) {
  const javaName = process.platform === 'win32' ? 'java.exe' : 'java';
  const javaHome = packaged ? join(resourcesPath, 'runtime') : process.env.JAVA_HOME;
  const java = javaHome ? join(javaHome, 'bin', javaName) : javaName;
  const jar = packaged
    ? join(resourcesPath, 'harness-backend.jar')
    : join(__dirname, '..', '..', 'backend', 'target', 'harness-backend.jar');
  const llmRuntime = packaged
    ? join(resourcesPath, 'llm-runtime')
    : join(__dirname, '..', '.bundle', 'llm-runtime');
  const python = process.platform === 'win32'
    ? join(llmRuntime, 'python.exe')
    : join(llmRuntime, 'bin', 'python3');
  return { java, jar, python, bridge: join(llmRuntime, 'bridge.py') };
}

function serviceEnvironment(storage, token, overrides) {
  const privateNames = [
    'HARNESS_API_TOKEN', 'HARNESS_DATA_DIR', 'HARNESS_KERNEL_DB_FILE',
    'HARNESS_LITELLM_PYTHON', 'HARNESS_LITELLM_BRIDGE',
    'HARNESS_LLM_STORAGE_KEY', 'HARNESS_LLM_STORAGE_FILE', 'SERVER_ADDRESS', 'SERVER_PORT',
  ];
  const env = Object.fromEntries(Object.entries(process.env)
    .filter(([name]) => !privateNames.includes(name.toUpperCase())));
  return { ...env, ...storage.env, ...overrides, HARNESS_API_TOKEN: token };
}

async function checkHealth(baseUrl, token) {
  const response = await fetch(`${baseUrl}/api/v1/health`, {
    headers: { Authorization: `Bearer ${token}` },
    redirect: 'error',
    signal: AbortSignal.timeout(2_000),
  });
  if (!response.ok) throw new Error(`Backend health returned HTTP ${response.status}`);
  const result = await response.json();
  if (result.status !== 'ok') throw new Error('Unexpected backend health response');
  return result;
}

async function localToken(directory) {
  const path = join(directory, 'client-token');
  let token;
  try {
    token = await readFile(path, 'utf8');
  } catch (error) {
    if (error.code !== 'ENOENT') throw error;
    const temporary = join(directory, `client-token-${randomBytes(12).toString('hex')}.tmp`);
    await writeFile(temporary, randomBytes(32).toString('base64url'), { flag: 'wx', mode: 0o600 });
    try {
      await link(temporary, path);
    } catch (error) {
      if (error.code !== 'EEXIST') throw error;
    } finally {
      await unlink(temporary);
    }
    token = await readFile(path, 'utf8');
  }
  if (!/^[A-Za-z0-9_-]{43}$/.test(token)) {
    throw new Error('Файл токена локальной службы повреждён.');
  }
  return token;
}

async function proveIdentity(baseUrl, token) {
  const nonce = randomBytes(32).toString('hex');
  const response = await fetch(`${baseUrl}/api/v1/service/challenge`, {
    headers: { 'X-Harness-Challenge': nonce },
    redirect: 'error',
    signal: AbortSignal.timeout(2_000),
  });
  const expected = createHmac('sha256', token).update(nonce).digest('hex');
  // The service sets Content-Length for the fixed-size proof.
  if (!response.ok || response.headers.get('content-length') !== '64') {
    throw new Error('Служба не подтвердила свою подлинность.');
  }
  const proof = await response.text();
  if (!/^[a-f0-9]{64}$/.test(proof) || !timingSafeEqual(Buffer.from(proof), Buffer.from(expected))) {
    throw new Error('Служба не подтвердила свою подлинность.');
  }
}

async function connectLocalService({ packaged, resourcesPath, userDataPath, storage, openExternal }) {
  const dataDirectory = userDataPath;
  await mkdir(dataDirectory, { recursive: true, mode: 0o700 });
  const token = await localToken(dataDirectory);
  const marker = join(dataDirectory, 'service.port');

  async function endpoint() {
    const port = await readFile(marker, 'utf8');
    if (!/^\d{1,5}$/.test(port) || Number(port) < 1 || Number(port) > 65535) {
      throw new Error('Файл адреса локальной службы повреждён.');
    }
    const url = `http://127.0.0.1:${port}`;
    await proveIdentity(url, token);
    return url;
  }

  async function health() {
    return await checkHealth(await endpoint(), token);
  }

  let startedPid;
  let ready = Promise.resolve();
  let child;
  if (!(await health().catch(() => null))) {
    const { java, jar, python, bridge } = javaCommand({ packaged, resourcesPath });
    const env = serviceEnvironment(storage, token, {
      HARNESS_DATA_DIR: dataDirectory, HARNESS_LITELLM_PYTHON: python, HARNESS_LITELLM_BRIDGE: bridge,
    });
    const log = openSync(join(dataDirectory, 'service.log'), 'a', 0o600);
    try {
      child = spawn(java, ['--enable-native-access=ALL-UNNAMED', '-jar', jar], {
        detached: true,
        env,
        stdio: ['ignore', log, log],
        windowsHide: true,
      });
    } finally {
      closeSync(log);
    }
    child.unref();

    let spawnError;
    child.on('error', (error) => { spawnError = error; });
    startedPid = child.pid;
    ready = (async () => {
      const deadline = Date.now() + 30_000;
      do {
        if (await health().catch(() => null)) return;
        if (spawnError) break;
        // A second launcher can lose the directory lock while the winner is starting.
        await delay(250);
      } while (Date.now() < deadline);
      throw new Error('Локальная служба не запустилась. Проверьте service.log в каталоге службы.');
    })();
    void ready.catch(() => {});
  }

  const resolvedEndpoint = async () => { await ready; return endpoint(); };
  return {
    startedPid,
    kernel: createKernelClient({ endpoint: resolvedEndpoint, token }),
    stopForSmoke: () => child?.kill(),
    llm: createLlmGateway({
      baseUrl: resolvedEndpoint,
      token, openExternal, storageMessage: storage.message,
    }),
    async health() {
      await ready;
      return health();
    },
  };
}

module.exports = { checkHealth, connectLocalService, proveIdentity };
