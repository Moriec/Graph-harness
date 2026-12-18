const { _electron } = require('playwright-core');
const assert = require('node:assert/strict');
const { spawn, execFileSync } = require('node:child_process');
const { once } = require('node:events');
const { randomUUID, randomBytes } = require('node:crypto');
const { mkdtempSync, mkdirSync, writeFileSync, rmSync } = require('node:fs');
const { tmpdir } = require('node:os');
const { join, resolve } = require('node:path');
const { createInterface } = require('node:readline');

async function run() {
  const root = mkdtempSync(join(tmpdir(), 'graph-java-'));
  const directory = join(root, 'test-workspace');
  const profile = join(root, 'profile');
  const token = randomBytes(32).toString('base64url');
  let child, app;
  try {
    mkdirSync(profile);
    mkdirSync(directory);
    const git = (...args) => execFileSync('git', args, { cwd: directory, windowsHide: true });
    git('init', '-q', '-b', 'main');
    git(
      '-c',
      'user.name=Test',
      '-c',
      'user.email=test@example.invalid',
      '-c',
      'commit.gpgSign=false',
      'commit',
      '--allow-empty',
      '-qm',
      'Initial fixture',
    );
    const java = process.env.JAVA_HOME ? join(process.env.JAVA_HOME, 'bin', 'java') : 'java';
    child = spawn(
      java,
      ['--enable-native-access=ALL-UNNAMED', '-jar', resolve('../backend/target/harness-backend.jar')],
      {
        cwd: root,
        windowsHide: true,
        stdio: ['ignore', 'pipe', 'inherit'],
        env: {
          PATH: process.env.PATH,
          SERVER_PORT: '0',
          SERVER_ADDRESS: '127.0.0.1',
          HARNESS_DEMO_TURNS: 'true',
          HARNESS_API_TOKEN: token,
          HARNESS_DATA_DIR: root,
          HARNESS_KERNEL_DB_FILE: join(root, 'kernel.sqlite'),
        },
      },
    );
    const port = await new Promise((ok, fail) => {
      const timer = setTimeout(() => fail(Error('Service timeout')), 30000);
      child.on('error', fail);
      child.on('exit', () => {
        clearTimeout(timer);
        fail(Error('Service exited'));
      });
      createInterface({ input: child.stdout }).on('line', (line) => {
        const ready = /^HARNESS_READY (\d+)$/.exec(line);
        if (ready) {
          clearTimeout(timer);
          ok(ready[1]);
        }
      });
    });
    const address = '127.0.0.1:' + port;
    async function request(path, method = 'GET', body) {
      const response = await fetch('http://' + address + '/api/v1/kernel' + path, {
        method,
        headers: { authorization: 'Bearer ' + token, 'content-type': 'application/json' },
        body: body && JSON.stringify(body),
        signal: AbortSignal.timeout(10000),
      });
      assert.ok(response.ok, path + ' ' + response.status);
      return response.json();
    }
    const project = await request('/projects', 'POST', { directory });
    const base = '/projects/' + project.id;
    const { graph } = await request(base + '/snapshot');
    const agent = {
      id: randomUUID(),
      name: 'Координатор',
      customField: 'preserved',
      permissions: [],
      route: { connectionId: 'fixture', model: 'demo' },
    };
    const peer = { ...agent, id: randomUUID(), name: 'Дизайнер' };
    await request(base + '/graph', 'PUT', {
      commandId: randomUUID(),
      expectedRevision: graph.revision,
      entryAgentId: agent.id,
      agents: [agent, peer],
      links: [{ fromAgentId: agent.id, toAgentId: peer.id, permissions: ['question'] }],
    });
    const run = await request(base + '/runs', 'POST', {
      commandId: randomUUID(),
      goal: 'Проверить переходы',
      criteria: [],
    });
    writeFileSync(
      join(profile, 'service-target.json'),
      JSON.stringify({ mode: 'remote', label: 'Тестовая служба', address }),
    );
    const packaged = process.env.PACKAGED_EXE;
    app = await _electron.launch({
      executablePath: packaged || require('electron'),
      args: [...(packaged ? [] : ['.']), '--user-data-dir=' + profile],
    });
    const page = await app.firstWindow();
    page.setDefaultTimeout(12000);
    if (process.platform === 'win32') {
      await app.evaluate(({ BrowserWindow }) => BrowserWindow.getAllWindows()[0].setContentSize(1440, 900));
    } else await page.setViewportSize({ width: 1440, height: 900 });
    await page.getByRole('button',{name:'Настроить подключение',exact:true}).click();
    await page.locator('#service-token').fill(token);
    const click = (name) => page.getByRole('button', { name, exact: true }).click();
    await click('Подключиться');
    await click('Граф агентов');
    await page.locator('.map-bar:visible').waitFor();
    await require('./window-hit-test.cjs')(app, page);
    await click('Открыть навигацию');
    await click('Поручения');
    await page.locator('.work-overview:visible').waitFor();
    await click('Граф агентов');
    await click('Свернуть навигацию');
    console.log('PASS graph sidebar and work navigation');
    assert.equal(await page.locator('.project-header:visible').getByText('Пресет проекта', { exact: true }).count(), 0);
    await page.locator('.react-flow__node[data-id="' + agent.id + '"]').click();
    const reply = page.locator('textarea[name=reply]:visible');
    const text = 'Какие инструменты доступны?';
    await reply.fill(text);
    await page.screenshot({ path: 'out/java-route/graph.png' });
    await click('Открыть разговор →');
    const input = page.locator('textarea[name=prompt]:visible');
    assert.equal(await input.inputValue(), text);
    await click('Отправить');
    await page.getByText('Инструменты не выбраны.', { exact: true }).waitFor();
    await page.screenshot({ path: 'out/java-route/chat.png' });
    await click('Граф');
    assert.equal(await reply.inputValue(), '');
    const messages = await request(base + '/sessions/' + run.entrySessionId + '/messages');
    assert.equal(messages.filter((message) => message.text === text).length, 1);
    assert.ok(
      messages.some((message) => message.role === 'assistant' && message.text === 'Инструменты не выбраны.'),
    );
    console.log('PASS Electron IPC → Java → demo gateway → same session');
    const before = await request(base + '/snapshot');
    await click('Упорядочить');
    await click('Применить позиции');
    await page.getByText('Отменить раскладку').waitFor();
    const aligned = await request(base + '/snapshot');
    assert.deepEqual(aligned.graph, before.graph);
    assert.ok(aligned.layout.length > 0);
    await click('Отменить раскладку');
    await page.getByText('Отменить раскладку').waitFor({ state: 'hidden' });
    const restored = await request(base + '/snapshot');
    assert.deepEqual(restored.graph, before.graph);
    assert.notDeepEqual(restored.layout, aligned.layout);
    console.log('PASS layout changes preserve graph revision');
    await page.locator('.node-settings:visible summary').first().click();
    await click('Доступ');
    await page.locator('select[name=scope]:visible').selectOption('folders');
    await page.locator('textarea[name=folders]:visible').fill('tests');
    await page.locator('form.agent-profile:visible button[type=submit]').click();
    await page
      .locator('.profile-identity small')
      .getByText('Ревизия ' + (before.graph.revision + 1), { exact: true })
      .waitFor();
    const saved = await request(base + '/snapshot');
    const updated = saved.graph.agents.find((item) => item.id === agent.id);
    assert.deepEqual(updated.fileRoots, ['tests']);
    assert.equal(updated.customField, 'preserved');
    assert.deepEqual(updated.route, agent.route);
    await page.locator('.direction-rights input[value=task]').check();
    await click('Сохранить права направления');
    await page
      .locator('.profile-identity small')
      .getByText('Ревизия ' + (before.graph.revision + 2), { exact: true })
      .waitFor();
    const directed = await request(base + '/snapshot');
    assert.equal(directed.graph.links.length, 1);
    assert.deepEqual(directed.graph.links[0].permissions, ['question', 'task']);
    console.log('PASS file scope, unknown fields, route and single-direction grant');
    await click('Профиль');
    const name = page.locator('.agent-profile:visible input[name=name]');
    await name.fill('Мой черновик');
    await request(base + '/graph', 'PUT', {
      commandId: randomUUID(),
      expectedRevision: directed.graph.revision,
      entryAgentId: agent.id,
      agents: directed.graph.agents.map((item) =>
        item.id === agent.id ? { ...item, name: 'Новая версия' } : item,
      ),
      links: directed.graph.links,
    });
    await page.getByText('Профиль изменён на службе').waitFor();
    assert.equal(await name.inputValue(), 'Мой черновик');
    assert.equal(await page.locator('form.agent-profile:visible button[type=submit]').isDisabled(), true);
    await page.screenshot({ path: 'out/java-route/conflict.png' });
    await click('Сбросить ввод и загрузить профиль');
    assert.equal(await name.inputValue(), 'Новая версия');
    console.log('PASS concurrent profile revision keeps draft and blocks overwrite');
    await page.locator('.node-settings > summary').click();
    await page.getByRole('button',{name:/создать вершину/i}).click();
    const create = page.locator('.graph-workspace > form.agent-profile');
    await create.locator('input[name=name]').fill('Новый агент');
    await create.locator('input[name=entry]').check();
    await click('Добавить вершину');
    await page.locator('.session-inspection h3').filter({ hasText: 'Новый агент' }).waitFor();
    const added = await request(base + '/snapshot');
    assert.equal(added.graph.agents.length, 3);
    assert.equal(added.graph.entryAgentId, added.graph.agents.find((item) => item.name === 'Новый агент').id);
    await page.locator('.node-settings > summary').click();
    await click('Удалить агента из графа');
    await page.locator('select[name=replacement]').selectOption(agent.id);
    await click('Подтвердить удаление');
    await page.locator('.session-inspection h3').filter({ hasText: 'Новая версия' }).waitFor();
    const removed = await request(base + '/snapshot');
    assert.equal(removed.graph.entryAgentId, agent.id);
    assert.equal(removed.graph.agents.length, 2);
    assert.deepEqual(removed.graph.links, directed.graph.links);
    await click('Восстановить агента');
    await click('Подтвердить восстановление');
    await page.locator('.react-flow__node[data-id="' + added.graph.entryAgentId + '"]').waitFor();
    const undone = await request(base + '/snapshot');
    assert.equal(undone.graph.entryAgentId, added.graph.entryAgentId);
    assert.deepEqual(undone.graph.agents, added.graph.agents);
    assert.deepEqual(undone.graph.links, added.graph.links);
    console.log('PASS create, change entry, delete with replacement and restore');
    await app.close();
    app = await _electron.launch({
      executablePath: packaged || require('electron'),
      args: [...(packaged ? [] : ['.']), '--user-data-dir=' + profile],
    });
    const reopened = await app.firstWindow();
    reopened.setDefaultTimeout(15000);
    await reopened.getByRole('button',{name:'Настроить подключение',exact:true}).click();
    await reopened.locator('#service-token').fill(token);
    await reopened.getByRole('button',{name:'Подключиться',exact:true}).click();
    await reopened.getByRole('button',{name:'Граф агентов',exact:true}).click();
    await reopened.locator('.react-flow__node[data-id="' + agent.id + '"]').click();
    await reopened.locator('.session-history-link:visible').click();
    await reopened.getByText('Инструменты не выбраны.',{exact:true}).waitFor();
    assert.equal(await reopened.locator('.conversation-messages:visible li[data-role=user]').count(),1);
    console.log('PASS restart with same profile, history and no duplicate turn');
  } finally {
    if (app) await app.close();
    if (child && child.exitCode === null) {
      const closed = once(child, 'close');
      child.kill();
      await closed;
    }
    rmSync(root, { recursive: true, force: true, maxRetries: 5 });
  }
}
run().catch((error) => {
  console.error(error.message);
  process.exitCode = 1;
});
