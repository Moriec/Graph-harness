const { spawn } = require('node:child_process');
const { randomBytes } = require('node:crypto');
const { join } = require('node:path');
const { createInterface } = require('node:readline');

function startBackend({ packaged, resourcesPath }) {
  const javaName = process.platform === 'win32' ? 'java.exe' : 'java';
  const javaHome = packaged ? join(resourcesPath, 'runtime') : process.env.JAVA_HOME;
  const java = javaHome ? join(javaHome, 'bin', javaName) : javaName;
  const jar = packaged
    ? join(resourcesPath, 'harness-backend.jar')
    : join(__dirname, '..', '..', 'backend', 'target', 'harness-backend.jar');
  const token = randomBytes(32).toString('base64url');

  const child = spawn(java, ['-jar', jar], {
    env: { ...process.env, HARNESS_API_TOKEN: token },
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
