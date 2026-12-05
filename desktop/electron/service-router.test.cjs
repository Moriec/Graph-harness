const assert = require('node:assert/strict');
const { createHmac } = require('node:crypto');
const { once } = require('node:events');
const { createServer } = require('node:http');
const { test } = require('node:test');
const token = 'remote-test-service-token';

async function server(port = 0, roles = []) {
  const instance = createServer((request, response) => {
    if (request.url === '/api/v1/service/challenge') {
      const proof = createHmac('sha256', token).update(request.headers['x-harness-challenge']).digest('hex');
      response.writeHead(200, { 'Content-Length': proof.length }).end(proof);
      return;
    }
    if (request.headers.authorization !== `Bearer ${token}`) {
      response.writeHead(401).end();
      return;
    }
    response.setHeader('content-type', 'application/json');
    if (request.url === '/api/v1/health') {
      response.end(JSON.stringify({ status: 'ok' }));
      return;
    }
    if (request.url === '/api/v1/llm/settings') {
      response.end(JSON.stringify({
        roles, connections: [], oauth: { status: 'IDLE' }, storagePersistent: true,
      }));
      return;
    }
    response.writeHead(404).end();
  });
  instance.listen(port, '127.0.0.1');
  await once(instance, 'listening');
  return instance;
}

function stop(instance) {
  return new Promise((resolve) => instance.close(resolve));
}

test('a remote connection survives an interruption without routing commands locally', async (t) => {
  const { createServiceRouter } = require('./service-router.cjs');
  const role = { id: 'remote-task-fixture', name: 'Server', connectionId: null, model: null };
  let instance = await server(0, [role]);
  t.after(() => stop(instance));
  const port = instance.address().port;
  let localStarts = 0;
  const router = createServiceRouter({
    local: async () => { localStarts++; throw new Error('local was used'); },
    openExternal: async () => {},
  });
  const selected = await router.select({ mode: 'remote', label: 'Server', address: `127.0.0.1:${port}`, token });
  assert.equal(selected.label, 'Server');
  assert.deepEqual((await router.invokeLlm(selected.id, 'getLlmSettings')).roles, [role]);
  await stop(instance);
  assert.equal(await router.health(), false);
  await assert.rejects(router.invokeLlm(selected.id, 'saveLlmRole', role.id, role));
  assert.equal(router.target().label, 'Server');

  instance = await server(port, [role]);
  assert.equal(await router.health(), true);
  assert.deepEqual((await router.invokeLlm(selected.id, 'getLlmSettings')).roles, [role]);
  assert.equal(localStarts, 0);
});

test('rejects invalid addresses and wrong tokens before selecting a remote target', async (t) => {
  const { createServiceRouter } = require('./service-router.cjs');
  const instance = await server();
  t.after(() => stop(instance));
  const port = instance.address().port;
  const router = createServiceRouter({ local: async () => {}, openExternal: async () => {} });
  for (const address of [
    '10.0.0.1:1234', 'localhost:1234', '127.0.0.1:1234/path',
    'http://user@127.0.0.1:1234', 'http://127.0.0.1:1234?token=secret',
    'http://127.0.0.1:65536',
  ]) {
    await assert.rejects(router.select({ mode: 'remote', label: 'Server', address, token }), /127\.0\.0\.1/);
  }
  await assert.rejects(router.select({
    mode: 'remote', label: 'Server', address: `127.0.0.1:${port}`, token: 'wrong-token',
  }), /проверьте туннель и токен/i);
  assert.equal(router.target().mode, 'remote');
  assert.equal(router.target().needsToken, true);
});

test('a remote selection persists without its token and leaves local commands blocked after restart', async (t) => {
  const { createServiceRouter } = require('./service-router.cjs');
  const instance = await server();
  t.after(() => stop(instance));
  const port = instance.address().port;
  let stored;
  let localCalls = 0;
  const local = async () => { localCalls++; throw new Error('local was used'); };
  const saveTarget = async (target) => { stored = target; };
  const router = createServiceRouter({ local, saveTarget });
  const selected = await router.select({ mode: 'remote', label: 'Server', address: `127.0.0.1:${port}`, token });
  assert.deepEqual(stored, { mode: 'remote', address: `127.0.0.1:${port}`, label: 'Server' });
  assert.notEqual(selected.id, 0);
  await assert.rejects(router.invokeLlm(0, 'getLlmSettings'), /Служба изменилась/);

  const reopened = createServiceRouter({ local, initialTarget: stored, saveTarget });
  assert.equal(reopened.target().mode, 'remote');
  assert.equal(reopened.target().needsToken, true);
  assert.equal(await reopened.health(), false);
  await assert.rejects(reopened.invokeLlm(reopened.target().id, 'getLlmSettings'), /токен/);
  assert.equal(localCalls, 0);
});
