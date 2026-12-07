const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const { tmpdir } = require('node:os');
const { join } = require('node:path');
const { calendarClientStore } = require('./calendar-client-store.cjs');

async function fixture(t) {
  const dir = await fs.mkdtemp(join(tmpdir(), 'harness-calendar-test-'));
  t.after(() => fs.rm(dir, { recursive: true, force: true }));
  const file = join(dir, 'selected.json');
  const app = { client_id: '123.apps.googleusercontent.com', client_secret: 'fixture-only',
    auth_uri: 'https://other.invalid', token_uri: 'https://other.invalid' };
  await fs.writeFile(file, JSON.stringify({ installed: app }));
  const sealed = Buffer.from('fake ciphertext');
  let protectedText;
  const options = { platform: 'darwin', userDataPath: dir, selectFile: async () => file,
    safeStorage: {
      isAsyncEncryptionAvailable: async () => true,
      encryptStringAsync: async text => { protectedText = text; return sealed; },
      decryptStringAsync: async buffer => { assert.deepEqual(buffer, sealed); return { result: protectedText }; },
    },
  };
  return { dir, file, options, app };
}

test('remembers only installed desktop client fields in OS-protected storage', async t => {
  const { dir, options, app } = await fixture(t);
  const store = calendarClientStore(options);
  assert.equal(await store.configured(), false);
  assert.equal(await store.load(), null);
  const config = await store.choose();
  assert.deepEqual(config, { clientId: app.client_id, clientSecret: app.client_secret });
  await store.remember(config);
  const other = calendarClientStore(options);
  assert.equal(await other.configured(), true);
  assert.deepEqual(await other.load(), config);
  assert.equal(await fs.readFile(join(dir, 'google-calendar-client.bin'), 'utf8'), 'fake ciphertext');
});

test('rejects web client JSON, unsupported OS storage and invalid override', async t => {
  const { file, options, app } = await fixture(t);
  await fs.writeFile(file, JSON.stringify({ web: app }));
  await assert.rejects(calendarClientStore(options).choose(), /Desktop/);
  await assert.rejects(calendarClientStore({ ...options, overridePath: file }).load(), /Desktop/);
  options.safeStorage.isAsyncEncryptionAvailable = async () => false;
  await fs.writeFile(file, JSON.stringify({ installed: app }));
  await assert.rejects(calendarClientStore(options).choose(), /хранилище/i);
});
