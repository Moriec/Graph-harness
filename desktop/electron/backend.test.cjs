const assert = require('node:assert/strict');
const { spawn } = require('node:child_process');
const { once } = require('node:events');
const { mkdtemp, rm } = require('node:fs/promises');
const { tmpdir } = require('node:os');
const { join, resolve } = require('node:path');
const { createInterface } = require('node:readline');
const { test } = require('node:test');
const java = process.env.JAVA_HOME
  ? join(process.env.JAVA_HOME, 'bin', process.platform === 'win32' ? 'java.exe' : 'java')
  : 'java';
const jar = resolve(__dirname, '../../backend/target/harness-backend.jar');

function startJava(dataDirectory, token) {
  const process = spawn(java, ['--enable-native-access=ALL-UNNAMED', '-jar', jar], {
    env: { ...globalThis.process.env, HARNESS_API_TOKEN: token, HARNESS_DATA_DIR: dataDirectory },
    stdio: ['ignore', 'pipe', 'pipe'],
  });
  const exit = once(process, 'exit');
  let output = '';
  process.stdout.on('data', (data) => { output += data; });
  process.stderr.on('data', (data) => { output += data; });
  const lines = createInterface({ input: process.stdout });
  const ready = new Promise((resolve, reject) => {
    lines.on('line', (line) => {
      const match = /^HARNESS_READY (\d+)$/.exec(line);
      if (match) resolve(Number(match[1]));
    });
    exit.then(() => reject(new Error(output)), reject);
  });
  void ready.catch(() => {});
  return { process, ready, exit, output: () => output };
}

test('the Java service excludes another process from its data directory', { timeout: 30_000 }, async (t) => {
  const dataDirectory = await mkdtemp(join(tmpdir(), 'harness-service-test-'));
  const server = startJava(dataDirectory, 'local-test-token');
  let competing;
  t.after(async () => {
    for (const service of [server, competing].filter(Boolean)) {
      service.process.kill();
      await service.exit;
    }
    await rm(dataDirectory, { recursive: true, force: true });
  });

  await server.ready;
  competing = startJava(dataDirectory, 'different-test-token');
  await assert.rejects(competing.ready, /already in use/);
  assert.notEqual((await competing.exit)[0], 0);
});

test('exiting the desktop leaves the service and its settings available to a new client', {
  timeout: 45_000,
}, async (t) => {
  const { connectLocalService } = require('./backend.cjs');
  const profile = await mkdtemp(join(tmpdir(), 'harness-electron-test-'));
  let pid;
  t.after(async () => {
    if (pid) process.kill(pid);
    await rm(profile, { recursive: true, force: true, maxRetries: 3 });
  });
  const settings = { name: 'Persistent service', connectionId: null, model: null };
  const id = '0cdacaa0-cda7-433f-8446-005f289036bd';
  const client = {
    packaged: false, userDataPath: profile, storage: { env: {}, message: null },
  };
  const backend = resolve(__dirname, 'backend.cjs');
  const launcher = spawn(process.execPath, ['-e', `
    const { connectLocalService } = require(${JSON.stringify(backend)});
    (async () => {
      const service = await connectLocalService(${JSON.stringify(client)});
      console.log(service.startedPid);
      await service.llm.saveLlmRole(${JSON.stringify(id)}, ${JSON.stringify(settings)});
    })().catch((error) => { console.error(error); process.exitCode = 1; });
  `], { stdio: ['ignore', 'pipe', 'inherit'] });
  const lines = createInterface({ input: launcher.stdout });
  lines.on('line', (line) => { pid = Number(line); });
  assert.equal((await once(launcher, 'exit'))[0], 0);
  assert.ok(Number.isInteger(pid));

  const reopened = await connectLocalService(client);
  assert.equal(reopened.startedPid, undefined);
  assert.deepEqual((await reopened.llm.getLlmSettings()).roles, [{ id, ...settings }]);
});

test('a stale service marker cannot reveal the client token to a different process', {
  timeout: 45_000,
}, async (t) => {
  const { createServer } = require('node:http');
  const { writeFile } = require('node:fs/promises');
  const { connectLocalService } = require('./backend.cjs');
  const profile = await mkdtemp(join(tmpdir(), 'harness-stale-port-test-'));
  const authorizationHeaders = [];
  const impostor = createServer((request, response) => {
    authorizationHeaders.push(request.headers.authorization);
    response.setHeader('content-type', 'application/json');
    response.end(JSON.stringify({ status: 'ok' }));
  });
  impostor.listen(0, '127.0.0.1');
  await once(impostor, 'listening');
  let service;
  t.after(async () => {
    service?.stopForSmoke();
    await new Promise((resolve) => impostor.close(resolve));
    await rm(profile, { recursive: true, force: true, maxRetries: 3 });
  });
  await writeFile(join(profile, 'service.port'), String(impostor.address().port));

  service = await connectLocalService({ packaged: false, userDataPath: profile, storage: { env: {} } });
  assert.equal((await service.health()).status, 'ok');
  assert.ok(service.startedPid);
  assert.ok(authorizationHeaders.length > 0);
  assert.ok(authorizationHeaders.every((header) => header === undefined));
});

test('simultaneous launchers share the same service token and instance', {
  timeout: 45_000,
}, async (t) => {
  const { connectLocalService } = require('./backend.cjs');
  const profile = await mkdtemp(join(tmpdir(), 'harness-two-launchers-test-'));
  const connections = [];
  t.after(async () => {
    connections.forEach((service) => service.stopForSmoke());
    await rm(profile, { recursive: true, force: true, maxRetries: 3 });
  });
  const client = { packaged: false, userDataPath: profile, storage: { env: {} } };
  const roles = [
    { id: '90ae49e8-5999-4915-a444-1ff3d68673b4', name: 'First launcher' },
    { id: 'c19f130e-c3d5-4ebe-9f31-ec99120f19f2', name: 'Second launcher' },
  ];
  await Promise.all(roles.map(async ({ id, name }) => {
    const service = await connectLocalService(client);
    connections.push(service);
    await service.llm.saveLlmRole(id, { name, connectionId: null, model: null });
  }));
  assert.deepEqual(
    (await connections[0].llm.getLlmSettings()).roles.map(({ id }) => id).sort(),
    roles.map(({ id }) => id).sort(),
  );
});

test('restarting the service restores personal project and session data in its SQLite directory', {
  timeout: 45_000,
}, async (t) => {
  const { access } = require('node:fs/promises');
  const dataDirectory = await mkdtemp(join(tmpdir(), 'harness-kernel-restart-'));
  const token = 'kernel-restart-test-token';
  let service = startJava(dataDirectory, token);
  t.after(async () => {
    service.process.kill();
    await service.exit;
    await rm(dataDirectory, { recursive: true, force: true });
  });

  async function request(port, method, path, body) {
    const response = await fetch(`http://127.0.0.1:${port}/api/v1/kernel${path}`, {
      method,
      headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' },
      body: body === undefined ? undefined : JSON.stringify(body),
    });
    assert.ok(response.ok, `HTTP ${response.status} for ${method} ${path}`);
    return response.json();
  }

  const port = await service.ready;
  const personal = await request(port, 'POST', '/personal');
  const history = `/projects/${personal.id}/sessions/${personal.personalSessionId}/messages`;
  const message = await request(port, 'POST', history, {
    commandId: 'message-restart', role: 'user', text: 'Persist in the service data directory.',
  });
  await access(join(dataDirectory, 'kernel.sqlite'));

  service.process.kill();
  await service.exit;
  service = startJava(dataDirectory, token);
  const reopened = await service.ready;
  assert.deepEqual(await request(reopened, 'POST', '/personal'), personal);
  assert.deepEqual(await request(reopened, 'GET', history), [message]);
});
