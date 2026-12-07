import { spawn, spawnSync } from 'node:child_process';
import { lstatSync, mkdirSync, mkdtempSync, realpathSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { createInterface } from 'node:readline';
import { fileURLToPath } from 'node:url';

const output = fileURLToPath(new URL('../out/', import.meta.url));
const directory = join(output, `Graph Harness-${process.platform}-${process.arch}`);
const executable = process.platform === 'win32'
  ? join(directory, 'graph-harness.exe')
  : join(directory, 'Graph Harness.app', 'Contents', 'MacOS', 'graph-harness');

const resources = process.platform === 'win32'
  ? join(directory, 'resources')
  : join(directory, 'Graph Harness.app', 'Contents', 'Resources');

const profile = mkdtempSync(join(realpathSync(tmpdir()), 'graph-harness-smoke-run-'));
try {
  const result = spawnSync(executable, ['--smoke-test', `--user-data-dir=${profile}`], {
    encoding: 'utf8',
    timeout: 60_000,
    windowsHide: true,
  });
  if (result.stdout) process.stdout.write(result.stdout);
  if (result.stderr) process.stderr.write(result.stderr);
  if (result.error) throw result.error;
  if (result.status !== 0 || !result.stdout.includes('HARNESS_SMOKE_OK') || !result.stdout.includes('HARNESS_CALENDAR_SMOKE_OK')) {
    throw new Error(`Packaged desktop smoke test failed (exit code ${result.status})`);
  }
  await smokeProxy();
} finally {
  if (realpathSync(profile) === profile) {
    rmSync(profile, { recursive: true, force: true, maxRetries: 3 });
  }
}

async function smokeProxy() {
  const runtime = join(resources, 'llm-runtime');
  const python = process.platform === 'win32' ? join(runtime, 'python.exe') : join(runtime, 'bin', 'python3');
  const tokenDirectory = join(profile, 'litellm');
  mkdirSync(tokenDirectory);
  if (!lstatSync(python, { throwIfNoEntry: false })?.isFile()) {
    throw new Error('Missing bundled Python executable: ' + python);
  }
  const probe = spawnSync(python, ['-I', '-B', '-X', 'utf8', '-c', 'import sys; print(sys.prefix)'], {
    cwd: tokenDirectory,
    encoding: 'utf8',
    timeout: 10_000,
    windowsHide: true,
  });
  if (probe.error) throw probe.error;
  if (probe.status !== 0) {
    throw new Error('Bundled Python failed to start: ' + probe.stderr.trim());
  }
  if (realpathSync(probe.stdout.trim()) !== realpathSync(runtime)) {
    throw new Error('Bundled Python loaded its environment outside the package: ' + probe.stdout.trim());
  }

  const masterKey = 'sk-harness-smoke';
  const alias = 'harness-smoke-model';
  const processUnderTest = spawn(python, ['-I', '-B', join(runtime, 'bridge.py'), 'proxy'], {
    cwd: tokenDirectory,
    stdio: ['pipe', 'pipe', 'inherit'],
    timeout: 90_000,
    windowsHide: true,
  });
  let launchError;
  const completion = new Promise((resolve) => {
    processUnderTest.once('error', (error) => { launchError = error; });
    processUnderTest.once('close', (code) => resolve(code));
  });
  processUnderTest.stdin.on('error', (error) => { launchError ??= error; });
  processUnderTest.stdin.write(JSON.stringify({
    masterKey,
    tokenDirectory,
    models: [{ alias, providerModel: 'openai/gpt-4o-mini', apiKey: 'sk-unused-smoke-test' }],
  }) + '\n');

  let status;
  try {
    const lines = createInterface({ input: processUnderTest.stdout });
    let port;
    for await (const line of lines) {
      const prefix = 'HARNESS_LITELLM ';
      if (!line.startsWith(prefix)) continue;
      const event = JSON.parse(line.slice(prefix.length));
      if (event.event === 'error') throw new Error('Packaged LiteLLM failed: ' + event.code);
      if (event.event === 'ready') {
        port = event.port;
        break;
      }
    }
    if (!port) throw launchError ?? new Error('Packaged LiteLLM did not report ready');
    const modelsUrl = 'http://127.0.0.1:' + port + '/v1/models';
    const unauthorized = await fetch(modelsUrl, { signal: AbortSignal.timeout(5_000) });
    if (unauthorized.status !== 401) throw new Error('Packaged LiteLLM accepted an unauthorized request');
    await unauthorized.body?.cancel();

    const authorized = await fetch(modelsUrl, {
      headers: { Authorization: 'Bearer ' + masterKey },
      signal: AbortSignal.timeout(5_000),
    });
    if (!authorized.ok || !(await authorized.json()).data?.some((model) => model.id === alias)) {
      throw new Error('Packaged LiteLLM did not list the configured model');
    }
  } finally {
    processUnderTest.stdin.end();
    status = await completion;
  }
  if (launchError) throw launchError;
  if (status !== 0) throw new Error('Packaged LiteLLM did not shut down cleanly (exit code ' + status + ')');
  console.log('HARNESS_LITELLM_SMOKE_OK');
}
