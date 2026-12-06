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

test('mobile overview opens the exact task conversation, handles back and clears revoked data', {
  skip: chrome ? false : 'Set CHROME_BIN for the mobile browser regression',
}, async t => {
  const page = await readFile(new URL('index.html', assets), 'utf8');
  const driver = await readFile(new URL('../scripts/tests/miniapp.html', import.meta.url));
  const workspace = await mkdtemp(join(tmpdir(), 'graph-harness-miniapp-'));
  t.after(() => rm(workspace, { recursive: true, force: true, maxRetries: 3 }));
  const requests = [];
  let overviewCalls = 0;
  let conversationCalls = 0;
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
    if (req.method !== 'POST' || !['/miniapp/overview', '/miniapp/conversation'].includes(path)) {
      return res.writeHead(404).end();
    }
    let body = '';
    for await (const chunk of req) body += chunk;
    const input = JSON.parse(body);
    requests.push({ path, ...input });
    res.setHeader('Content-Type', 'application/json');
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
  t.after(() => new Promise(resolve => server.close(resolve)));
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  const { stdout } = await promisify(execFile)(chrome, [
    '--headless', '--disable-gpu', '--disable-background-networking', '--user-data-dir=' + workspace,
    '--virtual-time-budget=20000', '--dump-dom', 'http://127.0.0.1:' + server.address().port + '/',
  ], { timeout: 45000 });
  assert.equal(stdout.match(/<output id="result">([^<]*)<\/output>/)?.[1], 'PASS');
  assert.deepEqual(requests.filter(({ path }) => path.endsWith('conversation')).map(({ projectId, taskId }) =>
    [projectId, taskId]), [['p-b', 'task-1'], ['p-a', 'task-1']]);
  assert.ok(requests.every(input => input.initData === 'fixture'));
});
