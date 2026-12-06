import assert from 'node:assert/strict';
import { execFile } from 'node:child_process';
import { existsSync } from 'node:fs';
import { mkdtemp, readFile, rm } from 'node:fs/promises';
import { createServer } from 'node:http';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';
import { promisify } from 'node:util';

const chrome = process.env.CHROME_BIN || [
  '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome', '/usr/bin/google-chrome', '/usr/bin/chromium',
  join(process.env.ProgramFiles || '', 'Google/Chrome/Application/chrome.exe'),
].find(existsSync);
const assets = new URL('../../backend/src/main/resources/static/miniapp/', import.meta.url);

const browserTest = { skip: chrome ? false : 'Set CHROME_BIN for the mobile browser regression' };

async function runMobilePage(t, driverFile, handleApi) {
  const page = await readFile(new URL('index.html', assets), 'utf8');
  const driver = await readFile(new URL('../scripts/tests/' + driverFile, import.meta.url));
  const workspace = await mkdtemp(join(tmpdir(), 'graph-harness-miniapp-'));
  t.after(() => rm(workspace, { recursive: true, force: true, maxRetries: 3 }));
  const server = createServer(async (req, res) => {
    const path = req.url;
    if (path === '/') return res.writeHead(200, { 'Content-Type': 'text/html;charset=utf-8' }).end(driver);
    if (path === '/miniapp/') {
      const fixturePage = page.replace(/https:\/\/telegram\.org\/js\/telegram-web-app\.js[^"]*/, '/fixture-sdk.js');
      return res.writeHead(200, { 'Content-Type': 'text/html;charset=utf-8' }).end(fixturePage);
    }
    if (path === '/fixture-sdk.js') return res.writeHead(200, { 'Content-Type': 'text/javascript' }).end(
      "window.Telegram={WebApp:{initData:'fixture',ready(){},expand(){},BackButton:{show(){},hide(){},onClick(fn){window.fixtureBack=fn}}}};"
    );
    if (path === '/miniapp/app.js' || path === '/miniapp/style.css') {
      const name = path.slice('/miniapp/'.length);
      return res.writeHead(200, { 'Content-Type': name.endsWith('.js') ? 'text/javascript' : 'text/css' })
        .end(await readFile(new URL(name, assets)));
    }
    if (req.method !== 'POST' || !['/miniapp/overview', '/miniapp/conversation', '/miniapp/message'].includes(path)) {
      return res.writeHead(404).end();
    }
    let body = '';
    for await (const chunk of req) body += chunk;
    const input = JSON.parse(body);
    res.setHeader('Content-Type', 'application/json');
    handleApi(path, input, res);
  });
  t.after(() => new Promise(resolve => server.close(resolve)));
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  const { stdout } = await promisify(execFile)(chrome, [
    '--headless', '--disable-gpu', '--disable-background-networking', '--user-data-dir=' + workspace,
    '--virtual-time-budget=20000', '--dump-dom', 'http://127.0.0.1:' + server.address().port + '/',
  ], { timeout: 45000 });
  assert.equal(stdout.match(/<output id="result">([^<]*)<\/output>/)?.[1], 'PASS');
}

test('mobile overview opens the exact task conversation, handles back and clears revoked data', browserTest, async t => {
  const requests = [];
  let overviewCalls = 0;
  let conversationCalls = 0;
  await runMobilePage(t, 'miniapp.html', (path, input, res) => {
    requests.push({ path, ...input });
    if (path === '/miniapp/conversation') {
      conversationCalls++;
      if (conversationCalls === 2) return res.writeHead(404).end('{}');
      return res.end(JSON.stringify({ projectName: 'Книга', title: 'Вычитать главу',
        messages: [{ role: 'user', text: 'Издание Б' }, { role: 'assistant', text: '<img src=x onerror=alert(1)>' }],
        truncated: false }));
    }
    overviewCalls++;
    if (overviewCalls === 4) return res.writeHead(503).end('{}');
    if (overviewCalls === 6) return res.writeHead(401).end('{}');
    if (overviewCalls === 5) return res.end('{"tasks":[],"decisions":[],"truncated":false}');
    const tasks = ['p-a', 'p-b'].map(projectId => ({ projectId, projectName: projectId === 'p-a' ? 'Архив' : 'Книга',
      taskId: 'task-1', title: 'Вычитать главу', status: 'accepted', agentName: 'Редактор', canOpen: true }));
    tasks.push({ projectId: 'p-b', projectName: 'Книга', taskId: 'task-2', title: 'Найти иллюстрации',
      status: 'open', agentName: null, canOpen: false });
    res.end(JSON.stringify({ decisions: [{ projectId: 'p-b', projectName: 'Книга', title: 'Разрешение на команду',
      goal: 'Выпустить издание' }], tasks, truncated: true }));
  });
  assert.deepEqual(requests.filter(({ path }) => path.endsWith('conversation')).map(({ projectId, taskId }) =>
    [projectId, taskId]), [['p-b', 'task-1'], ['p-a', 'task-1']]);
  assert.ok(requests.every(input => input.initData === 'fixture'));
});

test('mobile owner keeps the right draft and retries the same turn until the real reply is visible', browserTest, async t => {
  const sends = [];
  const task = { projectName: 'Книга', taskId: 'task-1', title: 'Вычитать главу',
    status: 'accepted', agentName: 'Редактор', canOpen: true };
  await runMobilePage(t, 'miniapp-message.html', (path, input, res) => {
    if (path === '/miniapp/overview') return res.end(JSON.stringify({ decisions: [], tasks: [
      { ...task, projectId: 'p-a' }, { ...task, projectId: 'p-b' },
    ] }));
    if (path === '/miniapp/conversation') return res.end(JSON.stringify({
      ...task, canWrite: input.projectId === 'p-b',
      messages: sends.length >= 3 ? [{ role: 'user', text: 'Проверь главу' },
        { role: 'assistant', text: 'Глава проверена.' }] : [],
    }));
    sends.push(input);
    if (sends.length === 1) return res.writeHead(503).end('{}');
    return res.end(JSON.stringify({ state: ['running', 'completed', 'budget_exhausted'][sends.length - 2] }));
  });
  assert.equal(sends.length, 4);
  const first = sends[0];
  assert.match(first.commandId, /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i);
  assert.deepEqual(first, { initData: 'fixture', projectId: 'p-b', taskId: 'task-1',
    commandId: first.commandId, text: 'Проверь главу' });
  assert.deepEqual(sends.slice(1, 3), [first, first]);
  assert.notEqual(sends[3].commandId, first.commandId);
  assert.equal(sends[3].text, 'Проверь главу');
});
