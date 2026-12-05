const { spawn } = require('node:child_process');
const { randomBytes } = require('node:crypto');
const { join } = require('node:path');
const { createInterface } = require('node:readline');
const { createLlmGateway } = require('./llm-gateway.cjs');

function startBackend({ packaged, resourcesPath, storage, kernelDbFile, openExternal }) {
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
  const token = randomBytes(32).toString('base64url');
  const env = { ...process.env };
  const appVariables = {
    HARNESS_API_TOKEN: token,
    HARNESS_KERNEL_DB_FILE: kernelDbFile,
    HARNESS_LITELLM_PYTHON: python,
    HARNESS_LITELLM_BRIDGE: join(llmRuntime, 'bridge.py'),
  };
  const privateNames = [...Object.keys(appVariables), 'HARNESS_LLM_STORAGE_KEY', 'HARNESS_LLM_STORAGE_FILE'];
  for (const name of Object.keys(env)) {
    if (privateNames.includes(name.toUpperCase())) delete env[name];
  }
  Object.assign(env, storage.env, appVariables);

  const child = spawn(java, ['--enable-native-access=ALL-UNNAMED', '-jar', jar], {
    env,
    stdio: ['ignore', 'pipe', 'pipe'],
    windowsHide: true,
  });
  const lines = createInterface({ input: child.stdout });
  child.stderr.pipe(process.stderr, { end: false });

  function stop() {
    if (child.exitCode === null && child.signalCode === null) child.kill();
  }

  const ready = new Promise((resolve, reject) => {
    const timeout = setTimeout(() => {
      reject(new Error('Timed out waiting for the Java backend'));
      stop();
    }, 30_000);

    lines.on('line', (line) => {
      const match = /^HARNESS_READY (\d+)$/.exec(line);
      if (match) {
        clearTimeout(timeout);
        resolve(`http://127.0.0.1:${match[1]}`);
      } else {
        console.log(line);
      }
    });
    child.once('error', (error) => {
      clearTimeout(timeout);
      reject(error);
    });
    child.once('exit', (code, signal) => {
      clearTimeout(timeout);
      reject(new Error(`Java backend exited: ${code ?? signal}`));
    });
  });
  // The backend can fail before the renderer asks for its status.
  void ready.catch(() => {});

  return {
    stop,
    llm: createLlmGateway({ baseUrl: ready, token, openExternal, storageMessage: storage.message }),
    async health() {
      const base = await ready;
      const response = await fetch(`${base}/api/v1/health`, {
        headers: { Authorization: `Bearer ${token}` },
        signal: AbortSignal.timeout(5_000),
      });
      if (!response.ok) throw new Error(`Backend health returned HTTP ${response.status}`);
      return response.json();
    },
  };
}

module.exports = { startBackend };
