const assert = require('node:assert/strict');
const { test } = require('node:test');
const { readFileSync } = require('node:fs');
const { mkdtemp, writeFile, rm } = require('node:fs/promises');
const { join } = require('node:path');
const { tmpdir } = require('node:os');
const vm = require('node:vm');
const { createHmac } = require('node:crypto');
const { createServiceRouter } = require('./service-router.cjs');
const { createKernelClient } = require('./kernel-client.cjs');

const status = { configured: true, botUsername: 'fixture_bot', modelReplies: true, bound: false, managedExternally: false };
const botToken = '12345:synthetic_token_only';
const binding = { code: 'fixture-code', expiresAt: '2026-12-10T09:00:00Z' };

function bridge(router, chooseFile) {
  const handlers = new Map();
  const { registerTelegramHandlers } = require('./telegram-settings.cjs');
  registerTelegramHandlers((name, fn) => handlers.set(name, fn), router, chooseFile);
  let api;
  vm.runInNewContext(readFileSync(join(__dirname, 'preload.cjs'), 'utf8'), {
    require: () => ({
      contextBridge: { exposeInMainWorld: (_, value) => { api = value; } },
      ipcRenderer: { invoke: (name, ...args) => handlers.get(name)(...args) },
    }),
  });
  return api;
}

test('selected token file and masked entry reach only the authenticated service, and errors cannot echo a token', async t => {
  const dir = await mkdtemp(join(tmpdir(), 'telegram-file-test-'));
  t.after(() => rm(dir, { recursive: true, force: true }));
  const file = join(dir, 'fixture.txt');
  await writeFile(file, botToken + '\n');
  const serviceToken = 'synthetic-service-token';
  let provesIdentity = true;
  let errorCode = null;
  const calls = [];
  t.mock.method(global, 'fetch', async (url, init) => {
    assert.equal(new URL(url).origin, 'http://127.0.0.1:23456');
    const path = new URL(url).pathname;
    if (path === '/api/v1/service/challenge') {
      const proof = createHmac('sha256', provesIdentity ? serviceToken : 'different')
        .update(init.headers['X-Harness-Challenge']).digest('hex');
      return new Response(proof, { headers: { 'Content-Length': '64' } });
    }
    if (path.endsWith('/health')) return Response.json({ status: 'ok' });
    assert.equal(init.redirect, 'error');
    assert.equal(init.headers.Authorization, 'Bearer ' + serviceToken);
    calls.push([path, init.method, init.body ? JSON.parse(init.body) : null]);
    if (errorCode) return Response.json({ code: errorCode, message: botToken }, { status: 409 });
    if (path.endsWith('/replacement')) return Response.json({ confirmationId: 'temporary-confirmation', botUsername: 'next_bot', token: botToken });
    return Response.json(path.endsWith('/bind') ? binding : { ...status, token: botToken });
  });
  const router = createServiceRouter({ local: async () => { throw Error('unexpected local service'); } });
  const target = await router.select({ mode: 'remote', label: 'Test', address: '127.0.0.1:23456', token: serviceToken });
  const api = bridge(router, async () => file);
  const path = '/api/v1/kernel/personal/telegram';
  assert.deepEqual(await api.getTelegramStatus(target.id), status);
  assert.deepEqual(await api.configureTelegramFile(target.id), status);
  assert.deepEqual(await api.configureTelegram(target.id, botToken), status);
  assert.deepEqual(await api.createTelegramBinding(target.id), binding);
  assert.deepEqual(calls, [
    [path, 'GET', null], [path, 'PUT', { token: botToken }], [path, 'PUT', { token: botToken }], [path + '/bind', 'POST', null],
  ]);
  assert.deepEqual(await api.previewTelegramReplacementFile(target.id), { confirmationId: 'temporary-confirmation', botUsername: 'next_bot' });
  assert.deepEqual(await api.confirmTelegramReplacement(target.id, 'temporary-confirmation'), status);
  assert.deepEqual(calls.slice(-2), [
    [path + '/replacement', 'POST', { token: botToken }], [path + '/replacement/confirm', 'POST', { confirmationId: 'temporary-confirmation' }],
  ]);
  for (const [code, detail] of [
    ['telegram_bot_mismatch', /другой бот/],
    ['telegram_legacy_binding', /прежним файлом/],
    ['telegram_busy', /другой экземпляр/],
    ['telegram_managed_externally', /настройках запуска/],
    ['telegram_storage_unavailable', /хранилище/],
  ]) {
    errorCode = code;
    await assert.rejects(api.configureTelegram(target.id, botToken), error => detail.test(error.message) && !error.message.includes(botToken));
  }
  errorCode = 'telegram_already_bound';
  await assert.rejects(api.createTelegramBinding(target.id), /уже привязан/);
  errorCode = 'unexpected';
  await assert.rejects(api.configureTelegram(target.id, botToken), error => !String(error).includes(botToken));
  const delivered = calls.length;
  provesIdentity = false;
  await assert.rejects(api.configureTelegramFile(target.id));
  assert.equal(calls.length, delivered);
});

test('changing service while the file dialog is open, cancelling it, or choosing unrelated content sends nothing', async t => {
  const router = createServiceRouter({ local: async () => ({ kernel: createKernelClient({ endpoint: () => { throw Error(); } }) }) });
  const invoke = t.mock.method(router, 'invokeKernel');
  const target = router.target();
  assert.equal(await bridge(router, async () => null).configureTelegramFile(target.id), null);
  const dir = await mkdtemp(join(tmpdir(), 'telegram-wrong-file-'));
  t.after(() => rm(dir, { recursive: true, force: true }));
  const file = join(dir, 'fixture.txt');
  await writeFile(file, 'contents of an unrelated private file');
  await assert.rejects(bridge(router, async () => file).configureTelegramFile(target.id));
  await writeFile(file, botToken);
  const api = bridge(router, async () => { await router.select({ mode: 'local' }); return file; });
  await assert.rejects(api.configureTelegramFile(target.id));
  assert.equal(invoke.mock.callCount(), 0);
});
