import assert from 'node:assert/strict';
import { spawn, spawnSync } from 'node:child_process';
import { once } from 'node:events';
import { mkdtemp, mkdir, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { createInterface } from 'node:readline';
import { randomBytes, randomUUID } from 'node:crypto';

assert.ok(process.env.HARNESS_MEMORY_PYTHON, 'Set HARNESS_MEMORY_PYTHON');
assert.ok(process.env.HARNESS_MEMORY_MODEL_DIR, 'Set HARNESS_MEMORY_MODEL_DIR');

const root = await mkdtemp(join(tmpdir(), 'harness-memory-smoke-'));
const jar = fileURLToPath(new URL('../target/harness-backend.jar', import.meta.url));
const java = process.env.JAVA_HOME
  ? join(process.env.JAVA_HOME, 'bin', process.platform === 'win32' ? 'java.exe' : 'java') : 'java';
const token = randomBytes(32).toString('base64url');
const embeddingToken = randomBytes(32).toString('base64url');
const modelId = 'multilingual-e5-small-onnx:f80102d3f2a1229f387d3c81909990d8945513e347b0eab049f7de3c6f98c193';
const fixturePath = fileURLToPath(new URL('./memory-embedding-fixture.py', import.meta.url));

function managedEmbeddingGateway() {
  const child = spawn(process.env.HARNESS_MEMORY_PYTHON, ['-I', fixturePath, '--model-dir', process.env.HARNESS_MEMORY_MODEL_DIR], {
    env: { ...process.env, HARNESS_MEMORY_GATEWAY_TOKEN: embeddingToken },
    stdio: ['ignore', 'pipe', 'inherit'],
  });
  const exit = once(child, 'exit');
  const output = createInterface({ input: child.stdout });
  const ready = new Promise((resolve, reject) => {
    output.on('line', (line) => {
      const match = /^EMBEDDING_FIXTURE_READY (\d+)$/.exec(line);
      if (match) resolve(match[1]);
    });
    exit.then(() => reject(new Error('Embedding fixture exited during startup')), reject);
  });
  return { child, exit, ready };
}

function launch(embeddingPort) {
  const child = spawn(java, ['--enable-native-access=ALL-UNNAMED', '-jar', jar], {
    env: { ...process.env, SERVER_PORT: '0', SERVER_ADDRESS: '127.0.0.1',
      HARNESS_API_TOKEN: token, HARNESS_KERNEL_DB_FILE: join(root, 'kernel.sqlite'),
      HARNESS_MEMORY_GATEWAY_URL: `http://127.0.0.1:${embeddingPort}`,
      HARNESS_MEMORY_GATEWAY_TOKEN: embeddingToken, HARNESS_MEMORY_EMBEDDING_MODEL: modelId },
    stdio: ['ignore', 'pipe', 'inherit'],
  });
  const exit = once(child, 'exit');
  const output = createInterface({ input: child.stdout });
  const ready = new Promise((resolve, reject) => {
    output.on('line', (line) => {
      const match = /^HARNESS_READY (\d+)$/.exec(line);
      if (match) resolve(match[1]);
    });
    exit.then(() => reject(new Error('Memory smoke service exited during startup')), reject);
  });
  return { child, exit, ready };
}

async function stop(instance) {
  if (!instance) return;
  if (instance.child.exitCode === null && instance.child.signalCode === null) instance.child.kill();
  await instance.exit;
}

async function call(port, path, method = 'GET', body) {
  const response = await fetch(`http://127.0.0.1:${port}/api/v1/kernel${path}`, {
    method,
    headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' },
    body: body === undefined ? undefined : JSON.stringify(body),
    signal: AbortSignal.timeout(25_000),
  });
  const value = await response.json();
  assert.ok(response.ok, `HTTP ${response.status} for ${method} ${path}`);
  return value;
}

async function fixtureProject(port, name) {
  const directory = join(root, name);
  await mkdir(directory);
  for (const args of [
    ['init', '-q'],
    ['-c', 'user.name=Harness smoke', '-c', 'user.email=harness-smoke@example.invalid', 'commit', '--allow-empty', '-qm', 'Fixture'],
  ]) assert.equal(spawnSync('git', args, { cwd: directory }).status, 0);
  const project = await call(port, '/projects', 'POST', { directory });
  await call(port, `/projects/${project.id}/graph`, 'PUT', {
    commandId: randomUUID(), expectedRevision: 0, entryAgentId: 'entry',
    agents: [{ id: 'entry', name: 'Memory fixture' }], links: [],
  });
  const run = await call(port, `/projects/${project.id}/runs`, 'POST', { commandId: randomUUID(), goal: name });
  return `/projects/${project.id}/sessions/${run.entrySessionId}`;
}

async function remember(port, session, text, kind) {
  const message = await call(port, `${session}/messages`, 'POST', {
    commandId: randomUUID(), role: 'user', text,
  });
  const proposal = await call(port, `${session}/memory/proposals`, 'POST', {
    commandId: randomUUID(), messageId: message.id, kind, text,
  });
  assert.deepEqual(await call(port, `${session}/memory?id=${proposal.id}`), []);
  const finding = await call(port, `${session}/memory/proposals/${proposal.id}/confirm`, 'POST', { confirmed: true });
  assert.equal(finding.sourceMessageId, message.id);
  return finding;
}

const gateway = managedEmbeddingGateway();
let service;
try {
  const embeddingPort = await gateway.ready;
  service = launch(embeddingPort);
  let port = await service.ready;
  const first = await fixtureProject(port, 'primary');
  const foreign = await fixtureProject(port, 'different');
  const answer = await remember(port, first, 'В постамате открывается ячейка по одноразовому коду из СМС.', 'finding');
  await remember(port, first, 'Сбой генератора отчётов устраняется восстановлением каталога конфигурации.', 'decision');
  await remember(port, foreign, 'Посылку можно забрать из ячейки в пункте выдачи.', 'finding');

  await stop(service);
  service = launch(embeddingPort);
  port = await service.ready;
  const query = encodeURIComponent('Как забрать посылку без курьера?');
  const matches = await call(port, `${first}/memory?query=${query}&limit=2`);
  assert.equal(matches.length, 2);
  assert.equal(matches[0].finding.id, answer.id);
  assert.ok(matches[0].score > matches[1].score);
  const exact = await call(port, `${first}/memory?id=${answer.id}`);
  const source = await call(port, exact[0].finding.sourceUrl.replace('/api/v1/kernel', ''));
  assert.equal(source.message.id, answer.sourceMessageId);
  assert.deepEqual(await call(port, `${foreign}/memory?id=${answer.id}`), []);
  await stop(gateway);
  assert.equal((await call(port, `${first}/memory?id=${answer.id}`))[0].finding.id, answer.id);
  const unavailable = await fetch(`http://127.0.0.1:${port}/api/v1/kernel${first}/memory?query=${query}`, {
    headers: { Authorization: `Bearer ${token}` }, signal: AbortSignal.timeout(25_000),
  });
  assert.equal(unavailable.status, 503);
  console.log(`MEMORY_SMOKE_OK semantic winner ${matches[0].score.toFixed(3)} > ${matches[1].score.toFixed(3)} after restart; source, project isolation, offline exact lookup verified`);
} finally {
  await stop(service);
  await stop(gateway);
  await rm(root, { recursive: true, force: true, maxRetries: 3 });
}
