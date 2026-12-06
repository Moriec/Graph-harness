// Run with Electron after building desktop/dist and backend/target/harness-backend.jar.
const assert = require('node:assert/strict');
const { app, BrowserWindow } = require('electron');
const { spawn } = require('node:child_process');
const { randomUUID, randomBytes } = require('node:crypto');
const { once } = require('node:events');
const { mkdtempSync, writeFileSync, rmSync, mkdirSync } = require('node:fs');
const { createServer } = require('node:http');
const { tmpdir } = require('node:os');
const { join } = require('node:path');
const { createInterface } = require('node:readline');
const { setTimeout: delay } = require('node:timers/promises');

const root = mkdtempSync(join(tmpdir(), 'harness-personal-memory-'));
const profile = join(root, 'profile');
mkdirSync(profile);
app.setPath('userData', profile);
app.setPath('crashDumps', join(profile, 'crashes'));
const token = randomBytes(32).toString('base64url');
const embeddingToken = randomBytes(32).toString('base64url');
const gateway = createServer(async (req, res) => {
  if (req.url !== '/api/v1/embeddings' || req.headers.authorization !== 'Bearer ' + embeddingToken) {
    res.writeHead(403).end();
    return;
  }
  let body = '';
  for await (const chunk of req) body += chunk;
  const { requestId, model } = JSON.parse(body);
  res.setHeader('content-type', 'application/json');
  res.end(JSON.stringify({ requestId, model, embedding: [1, 0] }));
});
let child, childExit, port;
async function request(path, method = 'GET', body) {
  const res = await fetch('http://127.0.0.1:' + port + '/api/v1/kernel' + path, {
    method, headers: { authorization: 'Bearer ' + token, 'content-type': 'application/json' },
    body: body === undefined ? undefined : JSON.stringify(body), signal: AbortSignal.timeout(10000),
  });
  assert.ok(res.ok, method + ' ' + path + ' → ' + res.status);
  return res.status === 204 ? null : res.json();
}

async function wait(read, description) {
  for (let attempt = 0; attempt < 160; attempt++) {
    const value = await read();
    if (value) return value;
    await delay(100);
  }
  throw Error('Timed out waiting for ' + description);
}

async function run() {
  gateway.listen(0, '127.0.0.1');
  await once(gateway, 'listening');
  const java = process.env.JAVA_HOME ? join(process.env.JAVA_HOME, 'bin', 'java') : 'java';
  child = spawn(java, ['--enable-native-access=ALL-UNNAMED', '-jar', join(__dirname, '../../../backend/target/harness-backend.jar')], {
    cwd: root, env: { PATH: process.env.PATH, SERVER_PORT: '0', SERVER_ADDRESS: '127.0.0.1',
      HARNESS_API_TOKEN: token, HARNESS_DATA_DIR: root, HARNESS_KERNEL_DB_FILE: join(root, 'kernel.sqlite'),
      HARNESS_MEMORY_GATEWAY_URL: 'http://127.0.0.1:' + gateway.address().port,
      HARNESS_MEMORY_GATEWAY_TOKEN: embeddingToken, HARNESS_MEMORY_EMBEDDING_MODEL: 'test-vector' },
    stdio: ['ignore', 'pipe', 'inherit'],
  });
  childExit = once(child, 'close');
  createInterface({input: child.stdout}).on('line', line => {
    const found = /^HARNESS_READY (\d+)$/.exec(line);
    if (found) port = Number(found[1]);
  });
  await wait(() => port, 'isolated service');
  const personal = await request('/personal', 'POST');
  const projectPath = '/projects/' + personal.id;
  const sessionPath = id => projectPath + '/sessions/' + id;
  const source = sessionPath(personal.personalSessionId);
  const retained = 'Расписание консультаций публикуют в пятницу.';
  const forgotten = 'Временный код рабочего прототипа.';
  const skipped = 'Черновое предположение.';
  const proposals = [];
  for (const text of [retained, forgotten, skipped]) {
    const message = await request(source + '/messages', 'POST', { commandId: randomUUID(), role: 'user', text: 'Обсудим: ' + text });
    proposals.push(await request(source + '/memory/proposals', 'POST', {
      commandId: randomUUID(), messageId: message.id, kind: 'finding', text,
    }));
  }
  writeFileSync(join(profile, 'service-target.json'), JSON.stringify({mode: 'remote', label: 'Тестовая служба', address: '127.0.0.1:' + port}));
  require('../../electron/main.cjs');
  const win = await wait(() => BrowserWindow.getAllWindows()[0], 'Electron window');
  const evaluate = expression => win.webContents.executeJavaScript(expression);
  const until = (expression, description) => wait(() => evaluate(expression), description);
  await until("document.getElementById('service-token') !== null", 'service form');
  await evaluate(`(() => {
    const field = document.getElementById('service-token');
    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set.call(field, ${JSON.stringify(token)});
    field.dispatchEvent(new Event('input', { bubbles: true }));
    field.form.requestSubmit();
  })()`);
  const count = 'document.querySelectorAll(".inline-memory").length';
  await until(count + ' === 3', 'three inline memory proposals');
  assert.equal(await evaluate('Array.from(document.querySelectorAll("nav button")).some(el => el.textContent === "Память")'), false);
  await screenshot('inline-proposals');

  async function screenshot(name) {
    if (process.env.HARNESS_TEST_SCREENSHOTS) {
      writeFileSync(join(process.env.HARNESS_TEST_SCREENSHOTS, name + '.png'), (await win.webContents.capturePage()).toPNG());
    }
  }
  for (const [i, proposal] of proposals.entries()) {
    const label = i < 2 ? 'Сохранить в памяти' : 'Пропустить';
    await until(`(() => {
      const row = [...document.querySelectorAll('.inline-memory')].find(el => el.querySelector('p').textContent === ${JSON.stringify(proposal.text)});
      if (!row?.parentElement.textContent.includes('Обсудим: ' + ${JSON.stringify(proposal.text)})) return false;
      const button = [...row.querySelectorAll('button')].find(el => el.textContent === ${JSON.stringify(label)});
      if (button.disabled) return false;
      button.click();
      return true;
    })()`, label);
    await until(count + ' === ' + (2 - i), 'decision persisted');
  }
  assert.deepEqual(await request(source + '/memory/proposals'), []);
  assert.deepEqual((await request(source + '/memory/saved')).map(item => item.id).sort(), proposals.slice(0, 2).map(item => item.id).sort());
  console.log('PASS inline save and skip on the source message');

  async function openDeletion() {
    await evaluate("document.querySelector('.chat-menu summary').click(); document.querySelector('.chat-menu button').click()");
    await until("document.querySelectorAll('dialog[open] input[type=checkbox]').length === 2", 'deletion preview');
    assert.equal(await evaluate("document.querySelectorAll('dialog :checked').length"), 0);
    await evaluate(`[...document.querySelectorAll('dialog label')].find(el => el.textContent === ${JSON.stringify(forgotten)}).querySelector('input').click()`);
  }
  await openDeletion();
  await evaluate("document.querySelector('dialog .actions button').click()");
  await until("!document.querySelector('dialog[open]')", 'cancellation');
  assert.equal((await request(source + '/messages')).length, 3);
  assert.equal((await request(source + '/memory/saved')).length, 2);
  await openDeletion();
  await screenshot('selective-deletion');
  await evaluate("document.querySelector('dialog .danger').click()");
  await until(`(() => {
    const picker = document.querySelector('.session-select select');
    return picker?.value && picker.value !== ${JSON.stringify(personal.personalSessionId)}
      && ![...picker.options].some(option => option.value === ${JSON.stringify(personal.personalSessionId)});
  })()`, 'replacement conversation');
  const project = (await request(projectPath + '/snapshot')).project;
  assert.notEqual(project.personalSessionId, personal.personalSessionId);
  function search(filter) {
    return evaluate(`(async () => {
      const current = document.querySelector('.session-select select').value;
      const target = await window.harness.getServiceTarget();
      return window.harness.searchMemory(target.id, ${JSON.stringify(project.id)}, current, ${JSON.stringify(filter)});
    })()`);
  }
  const hits = await search({query: 'Когда публикуют расписание?'});
  assert.deepEqual(hits.map(hit => hit.finding.id), [proposals[0].id]);
  assert.equal(hits[0].finding.sourceUrl, null);
  assert.deepEqual(await search({id: proposals[1].id}), []);
  assert.deepEqual(await search({id: proposals[2].id}), []);
  console.log('PASS cancellation, selective deletion and search from the replacement conversation');
}

run().then(() => finish(0), async error => { console.error(error); await finish(1); });
async function finish(code) {
  for (const window of BrowserWindow.getAllWindows()) window.destroy();
  if (child) { child.kill(); await childExit; }
  gateway.close();
  app.once('quit', () => rmSync(root, {recursive: true, force: true, maxRetries: 3}));
  app.exit(code);
}
