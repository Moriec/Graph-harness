const test = require('node:test');
const assert = require('node:assert/strict');
const { createHash } = require('node:crypto');
const { calendarSignIn } = require('./calendar-oauth.cjs');

const config = { clientId: '123.apps.googleusercontent.com', clientSecret: 'desktop-secret' };
function fixture(t, changes = {}) {
  let selected = { mode: 'local', id: 2 };
  let saved;
  let url;
  let exchange;
  const store = { configured: async () => Boolean(await store.load()), load: async () => config, choose: async () => null, remember: async () => {} };
  const flow = calendarSignIn({
    router: {
      target: () => selected,
      async invokeKernel(id, method, value) {
        assert.equal(id, selected.id);
        if (method === 'saveCalendarConnection') saved = value;
        return { connected: Boolean(saved), managedExternally: false };
      },
    },
    store,
    openExternal: async link => { url = new URL(link); },
    fetchToken: async (endpoint, options) => {
      exchange = { endpoint, options };
      return Response.json({ refresh_token: 'refresh', scope: url.searchParams.get('scope') });
    },
    ...changes,
  });
  t.after(() => flow.dispose());
  return { flow, target: val => { selected = val; }, store,
    get url() { return url; }, get saved() { return saved; }, get exchange() { return exchange; } };
}

async function callback(f, params) {
  const url = new URL(f.url.searchParams.get('redirect_uri'));
  url.search = new URLSearchParams({ state: f.url.searchParams.get('state'), ...params });
  return fetch(url);
}

test('loopback sign-in exchanges only matching state and saves offline credentials once', async t => {
  const f = fixture(t);
  const started = await f.flow.connect(2);
  assert.deepEqual(started, { connected: false, managedExternally: false, clientConfigured: true, signingIn: true });
  assert.equal(f.url.origin, 'https://accounts.google.com');
  const q = f.url.searchParams;
  assert.equal(q.get('scope'), ['calendar.events.owned', 'calendar.freebusy'].map(s => 'https://www.googleapis.com/auth/' + s).join(' '));
  assert.equal(q.get('access_type'), 'offline');
  assert.match(q.get('redirect_uri'), /^http:\/\/127\.0\.0\.1:\d+/);
  assert.equal((await callback(f, { state: 'wrong', code: 'bad' })).status, 400);
  assert.equal(f.exchange, undefined);
  assert.equal((await callback(f, { code: 'code' })).status, 200);
  assert.equal(f.exchange.endpoint, 'https://oauth2.googleapis.com/token');
  const verifier = f.exchange.options.body.get('code_verifier');
  assert.equal(createHash('sha256').update(verifier).digest('base64url'), q.get('code_challenge'));
  assert.equal(f.exchange.options.redirect, 'error');
  assert.deepEqual(f.saved, { ...config, refreshToken: 'refresh' });
  assert.equal((await f.flow.status(2)).signingIn, false);
});

test('denial and partial grants are retryable and never save credentials', async t => {
  const f = fixture(t, { fetchToken: async () => Response.json({ refresh_token: 'secret', scope: 'partial' }) });
  await f.flow.connect(2);
  const first = f.url;
  await callback(f, { error: 'access_denied' });
  assert.match((await f.flow.status(2)).error, /отмен/i);
  await f.flow.connect(2);
  assert.notEqual(f.url.searchParams.get('state'), first.searchParams.get('state'));
  await callback(f, { code: 'code' });
  assert.match((await f.flow.status(2)).error, /разреш/i);
  assert.equal(f.saved, undefined);
});

test('remote targets and cancelled picker do not open browser', async t => {
  const f = fixture(t);
  f.store.load = async () => null;
  assert.equal((await f.flow.connect(2)).signingIn, false);
  f.target({ mode: 'remote', id: 3 });
  await assert.rejects(f.flow.connect(3), /локальн/i);
  assert.equal((await f.flow.status(3)).clientConfigured, false);
  assert.equal(f.url, undefined);
});

test('timeout clears pending attempt and allows retry', async t => {
  const f = fixture(t, { timeoutMs: 30 });
  await f.flow.connect(2);
  await new Promise(resolve => setTimeout(resolve, 60));
  assert.match((await f.flow.status(2)).error, /время/i);
  assert.equal((await f.flow.connect(2)).signingIn, true);
});

test('changing selected service during browser consent cannot transfer credentials', async t => {
  const f = fixture(t);
  await f.flow.connect(2);
  f.target({ mode: 'remote', id: 3 });
  assert.equal((await callback(f, { code: 'code' })).status, 400);
  assert.equal(f.saved, undefined);
  assert.equal(f.exchange, undefined);
});

test('connect resolves when browser opens without waiting for another kernel response', async t => {
  let reads = 0;
  const f = fixture(t, { router: {
    target: () => ({ mode: 'local', id: 2 }),
    async invokeKernel() {
      if (++reads !== 1) throw Error('unexpected status fetch');
      return { connected: false, managedExternally: false };
    },
  } });
  assert.equal((await f.flow.connect(2)).signingIn, true);
});
