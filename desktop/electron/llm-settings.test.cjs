const assert = require('node:assert/strict');
const { createServer } = require('node:http');
const { mkdtemp, readFile, readdir, rm, writeFile } = require('node:fs/promises');
const { tmpdir } = require('node:os');
const { join } = require('node:path');
const { test } = require('node:test');

async function backend(t, handle, openExternal = async () => {}) {
  const { createLlmGateway } = require('./llm-gateway.cjs');
  const server = createServer(handle);
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  t.after(() => new Promise((resolve) => server.close(resolve)));
  return createLlmGateway({
    baseUrl: Promise.resolve(`http://127.0.0.1:${server.address().port}`),
    token: 'private-local-token',
    openExternal,
    storageMessage: 'Only stored for this session.',
  });
}

function json(response, body, status = 200) {
  response.writeHead(status, { 'Content-Type': 'application/json' });
  response.end(JSON.stringify(body));
}

test('settings use the private backend token and project the public fields', async (t) => {
  let requestDetails;
  const api = await backend(t, (request, response) => {
    requestDetails = [request.method, request.url, request.headers.authorization];
    json(response, {
      connections: [
        { id: 'a', label: 'Work', kind: 'OPENAI_API_KEY', connected: true, apiKey: 'private' },
      ],
      roles: [
        { id: 'r', name: 'Review', connectionId: null, model: null, internal: 'private' },
      ],
      oauth: { status: 'IDLE', message: null, authorizationUrl: 'private' },
      storagePersistent: false,
      internal: 'private',
    });
  });

  assert.deepEqual(await api.getLlmSettings(), {
    connections: [{ id: 'a', label: 'Work', kind: 'OPENAI_API_KEY', connected: true }],
    roles: [{ id: 'r', name: 'Review', connectionId: null, model: null }],
    oauth: { status: 'IDLE', message: null, verificationUrl: null, userCode: null },
    storagePersistent: false,
    storageMessage: 'Only stored for this session.',
  });
  assert.deepEqual(requestDetails, ['GET', '/api/v1/llm/settings', 'Bearer private-local-token']);
});

test('model catalog exposes verified effort levels and keeps older responses compatible', async (t) => {
  const api = await backend(t, (request, response) => {
    assert.equal(request.url, '/api/v1/llm/connections/chatgpt-plus/models');
    assert.equal(request.headers.authorization, 'Bearer private-local-token');
    json(response, [
      { id: 'known', label: 'Known', reasoningEfforts: ['low', 'ultra', 'low', {}],
        defaultReasoningEffort: 'low', privateMetadata: 'discarded' },
      { id: 'old', label: 'Old' },
      { id: 'partial', label: 'Partial', reasoningEfforts: ['high'], defaultReasoningEffort: 'unsupported' },
    ]);
  });
  assert.deepEqual(await api.listLlmModels('chatgpt-plus'), [
    { id: 'known', label: 'Known', reasoningEfforts: ['low', 'ultra'], defaultReasoningEffort: 'low' },
    { id: 'old', label: 'Old' },
    { id: 'partial', label: 'Partial', reasoningEfforts: ['high'] },
  ]);
});

test('a backend error cannot echo the API key into an IPC error', async (t) => {
  let sent;
  const api = await backend(t, async (request, response) => {
    let body = '';
    for await (const chunk of request) body += chunk;
    sent = [request.method, request.url, JSON.parse(body)];
    json(response, { code: 'openai_auth_failed', message: 'provider echoed private-key' }, 401);
  });

  await assert.rejects(api.addOpenAiConnection({ label: 'Work', apiKey: 'private-key' }), {
    message: /^((?!private-key).)*$/,
  });
  assert.deepEqual(sent, ['POST', '/api/v1/llm/connections/openai', {
    label: 'Work', apiKey: 'private-key',
  }]);
});

test('rejects path segments that could escape the intended endpoint', async (t) => {
  let requested = false;
  const api = await backend(t, (_request, response) => {
    requested = true;
    json(response, []);
  });

  for (const value of ['../settings', '%2e%2e', 'foo/bar', 'foo?bar', '']) {
    await assert.rejects(api.listLlmModels(value), /идентификатор/);
  }
  assert.equal(requested, false);
});

test('device sign-in begins without opening a browser, which requires an explicit action', async (t) => {
  const url = 'https://auth.openai.com/codex/device';
  const opened = [];
  const api = await backend(t, (request, response) => {
    if (request.method === 'POST') {
      assert.equal(request.url, '/api/v1/llm/chatgpt/sign-in');
      response.writeHead(204).end();
      return;
    }
    json(response, { connections: [], roles: [], oauth: {
      status: 'PENDING', message: null, verificationUrl: url, userCode: 'TEST-1234',
      deviceAuthId: 'private',
    } });
  }, async (target) => { opened.push(target); });

  assert.equal(await api.startChatGptSignIn(), undefined);
  assert.deepEqual(opened, []);
  assert.deepEqual((await api.getLlmSettings()).oauth, {
    status: 'PENDING', message: null, verificationUrl: url, userCode: 'TEST-1234',
  });
  await api.openChatGptDevicePage();
  assert.deepEqual(opened, [url]);
});

test('does not expose device codes paired with a different verification address', async (t) => {
  const api = await backend(t, (_request, response) => {
    json(response, { connections: [], roles: [], oauth: {
      status: 'PENDING', message: null, verificationUrl: 'https://auth.openai.com/codex/device?redirect=external',
      userCode: 'TEST-1234',
    } });
  });
  assert.deepEqual((await api.getLlmSettings()).oauth, {
    status: 'PENDING', message: null, verificationUrl: null, userCode: null,
  });
});

for (const provider of ['GEMINI', 'ZAI']) {
  test(`routes ${provider} API keys to the provider endpoint and rejects unknown providers`, async (t) => {
    const requests = [];
    const api = await backend(t, async (request, response) => {
      let body = '';
      for await (const chunk of request) body += chunk;
      requests.push([request.method, request.url, JSON.parse(body)]);
      json(response, { id: 'a', label: 'Work', kind: `${provider}_API_KEY`, connected: true, apiKey: 'private' });
    });

    assert.deepEqual(await api.addApiKeyConnection({ provider, label: 'Work', apiKey: 'private', extra: 'ignored' }), {
      id: 'a', label: 'Work', kind: `${provider}_API_KEY`, connected: true,
    });
    await assert.rejects(api.addApiKeyConnection({ provider: 'UNKNOWN', label: 'Work', apiKey: 'private' }), /Проверьте/);
    assert.deepEqual(requests, [['POST', '/api/v1/llm/connections/api-key', {
      provider, label: 'Work', apiKey: 'private',
    }]]);
  });
}

async function temporaryDirectory(t) {
  const path = await mkdtemp(join(tmpdir(), 'harness-llm-test-'));
  t.after(() => rm(path, { recursive: true, force: true }));
  return path;
}

const safeStorage = {
  isAsyncEncryptionAvailable: async () => true,
  encryptStringAsync: async (value) => Buffer.from(`sealed:${value}`, 'utf8'),
  decryptStringAsync: async (encrypted) => ({
    result: encrypted.toString('utf8').startsWith('sealed:')
      ? encrypted.toString('utf8').slice('sealed:'.length)
      : '',
  }),
};

test('persists the OS-sealed master key separately from the Java vault and reuses it', async (t) => {
  const { prepareLlmStorage } = require('./llm-storage.cjs');
  const userDataPath = await temporaryDirectory(t);
  const first = await prepareLlmStorage({ safeStorage, userDataPath, platform: 'win32' });
  const second = await prepareLlmStorage({ safeStorage, userDataPath, platform: 'win32' });
  const key = first.env.HARNESS_LLM_STORAGE_KEY;
  const files = await readdir(userDataPath);

  assert.equal(first.message, null);
  assert.match(key, /^[A-Za-z0-9_-]{43}$/);
  assert.equal(first.env.HARNESS_LLM_STORAGE_FILE, join(userDataPath, 'llm-vault.json'));
  assert.equal(files.length, 1);
  assert.equal(await readFile(join(userDataPath, files[0]), 'utf8'), `sealed:${key}`);
  assert.deepEqual(second, first);
});

test('does not write a Linux master key with the basic_text fallback', async (t) => {
  const { prepareLlmStorage } = require('./llm-storage.cjs');
  const userDataPath = await temporaryDirectory(t);
  const result = await prepareLlmStorage({
    safeStorage: { ...safeStorage, getSelectedStorageBackend: () => 'basic_text' },
    userDataPath,
    platform: 'linux',
  });

  assert.deepEqual(result.env, {});
  assert.match(result.message, /до остановки службы/);
  assert.deepEqual(await readdir(userDataPath), []);
});

test('leaves an existing vault intact when its master key is missing', async (t) => {
  const { prepareLlmStorage } = require('./llm-storage.cjs');
  const userDataPath = await temporaryDirectory(t);
  await writeFile(join(userDataPath, 'llm-vault.json'), 'encrypted-data');
  const result = await prepareLlmStorage({ safeStorage, userDataPath, platform: 'win32' });

  assert.deepEqual(result.env, {});
  assert.match(result.message, /до остановки службы/);
  assert.deepEqual(await readdir(userDataPath), ['llm-vault.json']);
  assert.equal(await readFile(join(userDataPath, 'llm-vault.json'), 'utf8'), 'encrypted-data');
});

test('does not replace an existing corrupted master key', async (t) => {
  const { prepareLlmStorage } = require('./llm-storage.cjs');
  const userDataPath = await temporaryDirectory(t);
  await prepareLlmStorage({ safeStorage, userDataPath, platform: 'win32' });
  const [file] = await readdir(userDataPath);
  const path = join(userDataPath, file);
  await writeFile(path, 'corrupted-key');
  const result = await prepareLlmStorage({ safeStorage, userDataPath, platform: 'win32' });

  assert.deepEqual(result.env, {});
  assert.match(result.message, /до остановки службы/);
  assert.equal(await readFile(path, 'utf8'), 'corrupted-key');
});
