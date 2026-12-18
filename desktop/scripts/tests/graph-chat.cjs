const { _electron, chromium } = require('playwright-core');
const assert = require('node:assert/strict');
const { mkdtempSync, rmSync, writeFileSync, mkdirSync } = require('node:fs');
const { tmpdir } = require('node:os');
const { resolve, join } = require('node:path');
const { pathToFileURL } = require('node:url');
const out = process.env.SHOTS || 'out/route';
const url = (file) => pathToFileURL(resolve(file)).href;
function fixture(count) {
  const projects = [
    { id: 'repo', directory: 'C:/test/Платформа', kind: 'repository' },
    { id: 'private', directory: null, kind: 'personal', personalSessionId: 'personal' },
  ];
  const agents = Array.from({ length: count }, (_, i) => ({
    id: 'a' + i,
    name:
      ['Координатор', 'Фронтенд', 'Аналитик', 'Дизайнер', 'Редактор', 'Архитектор', 'Тестировщик', 'Документация'][i] ||
      'Агент ' + (i + 1),
    permissions: [],
    route: { model: 'test', connectionId: 'test' },
  }));
  const links = agents
    .slice(1)
    .map((a, i) => ({ fromAgentId: agents[Math.floor(i / 3)].id, toAgentId: a.id, permissions: ['task'] }));
  const messages = new Map();
  window.turns = [];
  window.online = true;
  window.positions = [];
  window.layout = {};
  window.decisions = [];
  window.version = 1;
  window.applied = [];
  window.acceptanceReads = 0;
  let approved = false;
  const command = () => ({
    id: 'ticket',
    scope: { agentId: 'a0', sessionId: 'sa0', runId: 'run', projectId: 'repo' },
    operation: { script: 'npm test', cwd: 'C:/test/Платформа', shell: 'pwsh' },
    graphRevision: 1,
    policyVersion: 1,
    state: approved ? 'approved' : 'owner',
  });
  let oauth = { status: 'IDLE' };
  const connections = [{ id: 'test', connected: true, kind: 'ANTHROPIC_API_KEY', label: 'Стенд' }];
  const modelApi = {
    startChatGptSignIn: async () => {
      oauth = { status: 'PENDING', verificationUrl: 'https://example.invalid/', userCode: 'TEST-ONLY' };
    },
    cancelChatGptSignIn: async () => {
      oauth = { status: 'IDLE' };
    },
    addApiKeyConnection: async ({ provider, label, apiKey }) => {
      if (provider !== 'ANTHROPIC' || apiKey !== 'fixture-only') throw Error('Unexpected request');
      connections.push({ id: 'extra', connected: true, kind: 'ANTHROPIC_API_KEY', label });
    },
    getLlmSettings: async () => ({
      roles: [],
      connections: [...connections],
      oauth,
    }),
    listLlmModels: async () => [{ id: 'test', label: 'Модель стенда' }],
  };
  window.harness = {
    listProjectMcpServers: async () => window.servers ?? [],
    discoverProjectMcpTools: async () => [{name:'list_docs',description:'Список документов'}],
    searchMemory: async (_, project, session, filter) => [
      {
        finding: {
          id: 'f1',
          sourceSessionId: session,
          sourceMessageId: 'm1',
          text: 'Найдено · ' + filter.query,
        },
      },
    ],
    getMemorySource: async () => ({ message: { text: 'Исходное сообщение' } }),
    listKernelPresets: async () => [],
    listAgentTemplates: async () => [],
    listKernelComparisons: async () => [],
    forTarget: () => modelApi,
    getTelegramStatus: async () => ({
      configured: false,
      bound: false,
      botUsername: null,
      modelReplies: false,
      managedExternally: false,
    }),
    getCalendarConnection: async () => ({
      connected: false,
      managedExternally: false,
      clientConfigured: false,
      signingIn: false,
    }),
    getProjectDocument: async () => ({revision:'test',branch:'main',content:null}),
    getCommandReviews: async () => [command()],
    getProjectDocuments: async () => ({ revision: 'test', branch: 'main', skills: [] }),
    saveKernelGraph: async (_, project, change) => {
      if (change.expectedRevision !== 1) throw Error('Unexpected revision');
      window.savedGraph = { ...change, revision: 2 };
      return window.savedGraph;
    },
    saveKernelPosition: async (_, project, id, commandId, position) => {
      if (window.failAt === window.positions.length + 1) throw Error('Сбой записи');
      window.layout[id] = { agentId: id, ...position };
      window.positions.push([project, id, position]);
      return position;
    },
    getCommandReview: async () => command(),
    decideCommand: async (_, project, id, allow) => {
      window.decisions.push([project, id, allow]);
      approved = allow;
      return command();
    },
    selectService: async () => ({ id: 2, mode: 'remote', label: 'Второй стенд', address: '127.0.0.1:17342' }),
    getServiceTarget: async () => ({ id: 1, mode: 'local', label: 'Локальная служба' }),
    getBackendHealth: async () => window.online,
    listKernelProjects: async () => projects,
    getKernelSnapshot: async (_, id) => {
      const personal = id === 'private';
      const team = personal ? [{ ...agents[0], id: 'owner', name: 'Помощник' }] : agents;
      return {
        project: projects.find((p) => p.id === id),
        cursor: id + ':1',
        layout: personal ? [] : Object.values(window.layout),
        graph: { revision: 1, agents: team, entryAgentId: team[0]?.id, links: personal ? [] : links },
        sessions: team.map((a) => ({
          agentId: a.id,
          id: personal ? 'personal' : 's' + a.id,
          runId: personal ? null : 'run',
        })),
        runs:
          personal || !count
            ? []
            : [{ id: 'run', goal: 'Проверить форму входа', entrySessionId: 'sa0', responsibleAgentId: 'a0' }],
      };
    },
    getKernelChanges: async (_, id, after) => {
      const nextCursor = id + ':' + window.version;
      const events =
        after === id + ':1' && window.version > 1 ? [{ cursor: nextCursor, type: 'acceptance.updated' }] : [];
      return { page: { events, nextCursor } };
    },
    getGatewayBudget: async () => ({ version: 1, policy:{tokenLimit:null,moneyLimit:null},remaining:{} }),
    startKernelRun: async (_, project, commandId, goal) => {
      window.created = { id: 'run', goal, entrySessionId: 'sa0', responsibleAgentId: 'a0' };
      return window.created;
    },
    startGraphDelegation: async (_, project, run, body) => {
      window.delegated = { project, run, body };
      return { sessionId: 'sa1' };
    },
    getKernelBoard: async () => ({
      tasks: !count
        ? []
        : ['open', 'accepted', 'completed'].map((status, i) => ({
            id: 'task' + i,
            status,
            title: ['Подготовить отчёт', 'Проверить форму входа', 'Обновить документацию'][i],
            runId: 'run',
            expectedResult: 'Отчёт о проверке',
            authorAgentId: 'a0',
            authorSessionId: 'sa0',
            targetAgentId: 'a1',
            assigneeAgentId: i ? 'a1' : null,
            sessionId: i ? 'sa1' : null,
            dependencies: i ? [] : ['task1'],
          })),
    }),
    getWorkDecisions: async () => ({
      commands: [{ id: 'ticket', runId: 'run', agentId: 'a0', sessionId: 'sa0', scriptPreview: 'npm test' }],
      patches: [{ runId: 'run', roundId: 'r' + window.version, patchVersion: window.version, criteriaVersion: 1 }],
    }),
    getSessionWork: async (_, p, sessionId) => ({ sessionId, status: 'ready' }),
    getMemoryProposals: async () => [],
    getCalendarProposals: async () => [],
    applyKernelPatch: async (_, project, run, body) => {
      window.applied.push([project, run, body]);
      throw Error('Нет ответа');
    },
    getKernelAcceptance: async () => {
      window.acceptanceReads++;
      const version = window.version;
      return {
        reviewedPair: {patchVersion: version, criteriaVersion: 1},
        patches: [
          {
            version,
            contentHash: 'hash' + version,
            base: 'main',
            authorIds: ['a1'],
            diff: '- old\n+ new' + '\n+ line'.repeat(5000),
          },
        ],
        criteria: [{ version: 1, items: [] }],
        reports: [],
        admission: 'admitted',
        rounds: [
          {
            id: 'r' + version,
            pair: { patchVersion: version, criteriaVersion: 1 },
            state: 'accepted',
            threshold: 1,
            votes: [],
          },
        ],
        application: window.applied.length
          ? { roundId: 'r' + version, message: 'Сверено со службой', state: 'applied' }
          : null,
      };
    },
    getUsageSummary: async () => ({
      gatewaySource: null, gatewayState:'not_configured', connections:[],
      summary: {calls:0, cache:{percentage:null,measured:0,total:0},money:[],unknownPrices:0,
        usage:{inputTokens:0,cachedInputTokens:0,outputTokens:0},byModel:[],byRun:[],providerQuotas:[],budgets:[]}
    }),
    getRunChecks: async () => [],
    getRunTraces: async () => [],
    getDelegation: async () => ({ state: 'idle' }),
    getKernelMessages: async (target, p, s) => {
      if (target === 2) return [{ id: 'remote', role: 'assistant', text: 'Беседа второго стенда' }];
      if (!messages.has(s))
        messages.set(
          s,
          Array.from({ length: 40 }, (_, i) => ({
            id: s + i,
            role: i === 37 && s === 'sa1' ? 'delegation_report' : i % 2 ? 'assistant' : 'user',
            text:
              i === 39
                ? 'Проверил валидацию полей.\n```ts\nconst ok = true;\n```'
                : (i % 2 ? 'Проверил валидацию полей.' : 'Как работает форма?') + ' · ' + (i + 1),
          })),
        );
      return [...messages.get(s)];
    },
    executeKernelTurn: async (t, p, s, id, text) => {
      if (text === 'Уточнить результат') {
        (window.retryIds ??= []).push(id);
        return { state: 'outcome_unknown' };
      }
      window.turns.push([t, p, s, text]);
      await new Promise((resolve) => (window.finishTurn = resolve));
      messages.get(s).push({ role: 'user', text, id }, { role: 'assistant', text: 'Ответ для ' + s, id: id + 'a' });
      return { state: 'completed' };
    },
  };
}
async function run() {
  if (process.env.DESIGN) {
    const browser = await chromium.launch({ channel: 'msedge' });
    try {
      const page = await browser.newPage({ viewport: { width: 1440, height: 900 } });
      for (const path of [
        'index',
        'editor',
        'graph',
        'chat',
        'chat#friday',
        'chat#release',
        'work',
        'work#board',
        'work#history',
        'agents',
        'agents?id=11#access',
        'settings',
        'settings#mcp',
        'states',
        'states#unknown',
        'states#offline',
      ]) {
        await page.goto('about:blank');
        await page.goto(url('../docs/design/concept-c/' + path.split(/[?#]/)[0] + '.html') + path.replace(/^\w+/, ''));
        await page.screenshot({ path: out + '/ref-' + path.replace(/[^a-z0-9]/g, '-') + '.png' });
      }
    } finally {
      await browser.close();
    }
  }
  const profile = mkdtempSync(join(tmpdir(), 'gh-route-'));
  const app = await _electron.launch({
    executablePath: require('electron'),
    args: ['scripts/tests/renderer-main.cjs', '--user-data-dir=' + profile,
      ...(process.env.DESIGN_SCALE === '1' ? ['--force-device-scale-factor=1'] : [])],
  });
  try {
    const p = await app.firstWindow();
    p.setDefaultTimeout(8500);
    async function resize(width, height) {
      if (process.platform !== 'win32') return p.setViewportSize({ width, height });
      // Emulating only a viewport leaves Windows caption buttons at their old coordinates.
      await app.evaluate(({ BrowserWindow }, [w, h]) => {
        BrowserWindow.getAllWindows()[0].setContentSize(w, h);
      }, [width, height]);
      await p.waitForFunction(([w, h]) => innerWidth === w && innerHeight === h, [width, height]);
    }
    async function checkCaption() {
      if (process.platform !== 'win32') return;
      assert.equal(await app.evaluate(({ BrowserWindow }) => BrowserWindow.getAllWindows()[0].isMenuBarVisible()), false);
      await p.waitForFunction(() => {
        const overlay = navigator.windowControlsOverlay;
        const bounds = overlay?.getTitlebarAreaRect();
        const actions = document.querySelector('.project-details:not([hidden]) .overview-nav');
        return overlay?.visible && bounds.width < innerWidth && actions?.getBoundingClientRect().right <= bounds.right;
      });
    }
    const errors = [];
    p.on('crash', () => console.error('renderer crashed'));
    p.on('pageerror', (e) => {
      errors.push(e.message);
      console.error(e.message);
    });
    await resize(1440, 900);
    await p.addInitScript(fixture, Number(process.env.COUNT || 15));
    await p.goto(url('dist/index.html'));
    const click = (name) => p.getByRole('button', { name, exact: true }).click();
    if (process.env.AXE) await p.evaluate(require('axe-core').source);
    const shot = async (name) => {
      // Chromium's emulated screenshot clips the client at zoom factors above one.
      const windowShot = await app.evaluate(async ({ BrowserWindow }) => {
        const window = BrowserWindow.getAllWindows()[0];
        if (window.webContents.getZoomFactor() === 1) return null;
        return (await window.capturePage()).toPNG().toString('base64');
      });
      const file = join(out, name + '.png');
      if (windowShot) {
        mkdirSync(out, { recursive: true });
        writeFileSync(file, Buffer.from(windowShot, 'base64'));
      } else await p.screenshot({ path: file, scale: 'css' });
      if (process.env.AXE) {
        const issues = await p.evaluate(async () => {
          const result = await window.axe.run(document, {runOnly:{type:'tag',values:['wcag2a','wcag2aa','wcag21a','wcag21aa']}});
          return result.violations.map(v => [v.id,v.impact,v.nodes.length,v.nodes[0].target,v.nodes[0].failureSummary]);
        });
        console.log('Accessibility', name, JSON.stringify(issues));
        assert.deepEqual(issues, [], 'Accessibility · ' + name);
      }
    };
    await click('Платформа');
    await p.getByText('npm test', { exact: false }).first().waitFor();
    await shot('overview');
    if (process.env.EXTENDED) {
      await click('Новое поручение');
      await p.locator('.new-work textarea[name=goal]').fill('Проверить форму входа');
      await shot('new-work');
      await click('Поручить и начать');
      await p.locator('textarea[name=prompt]:visible').waitFor();
      assert.equal(await p.evaluate(() => window.delegated.run), 'run');
      await click('← К обзору');
      await p.locator('[data-work-id=ticket]').click();
      const consent = p.getByRole('checkbox', { name: /Разрешаю/ });
      await consent.check();
      await shot('command');
      await p.evaluate(() => (window.online = false));
      await p.waitForFunction(() => document.querySelector('.command-review input')?.disabled);
      assert.equal(await consent.isChecked(), false);
      await p.locator('.service-feedback:visible').getByText('Нет связи со службой').waitFor();
      await shot('offline');
      await p.evaluate(() => (window.online = true));
      await p.waitForFunction(() => document.querySelector('.command-review input')?.disabled === false);
      assert.equal(await p.getByRole('button', { name: 'Разрешить команду' }).isDisabled(), true);
      await consent.check();
      await click('Разрешить команду');
      assert.deepEqual(await p.evaluate(() => window.decisions), [['repo', 'ticket', true]]);
      await click('← К обзору');
      await p.locator('[data-work-id=r1]').click();
      const accept = p.getByRole('checkbox', { name: /Подтверждаю применение/ });
      await accept.check();
      await p.evaluate(() => (window.version = 2));
      await p.getByText('Решение по этой версии больше не требуется.').waitFor();
      assert.equal(await accept.count(), 0);
      await click('← К обзору');
      await p.locator('[data-work-id=r2]').click();
      await accept.waitFor();
      assert.equal(await accept.isChecked(), false);
      await accept.check();
      await p.locator('.patch-preview:visible summary').click();
      await click('Далее');
      await p.getByText('201–400 из 5002').waitFor();
      await shot('patch');
      await p.locator('.patch-preview:visible summary').click();
      await click('Применить патч');
      await p.getByText('Сверено со службой').waitFor();
      const writes = await p.evaluate(() => window.applied);
      assert.equal(writes.length, 1);
      assert.equal(writes[0][2].roundId, 'r2');
      await click('← К обзору');
      await click('История');
      await shot('runs');
      await click('Доска');
      await shot('board');
      const filter = p.getByLabel('Фильтр по исполнителю');
      await filter.selectOption('a1');
      assert.equal(await p.locator('.board-column button').count(), 2);
      await filter.selectOption('a0');
      await p.getByText('Поручений по запросу нет.').waitFor();
      await filter.selectOption('');
      await p.locator('.board-column button').first().click();
      assert.equal(await p.getByRole('button', { name: 'Принять задачу' }).isDisabled(), true);
      await p
        .locator('.selected-task .dependencies')
        .getByRole('button', { name: /Проверить форму/ })
        .click();
      await p.locator('.selected-task h3').filter({ hasText: 'Проверить форму' }).waitFor();
      await shot('task');
      await p.locator('.task-progress').getByRole('button',{name:/Обновить документацию/}).click();
      await p.locator('.selected-task h3').filter({hasText:'Обновить документацию'}).waitFor();
      await click('Закрыть поручение');
      await p.getByLabel('Поиск поручений').fill('нет результата');
      await p.getByText('Поручений по запросу нет.').waitFor();
      await p.getByLabel('Поиск поручений').fill('');
      await p.locator('.shell-settings summary').click();
      await click('Модели');
      await p.locator('.model-browser select').selectOption('test');
      await p.getByText('Модель стенда', { exact: false }).first().waitFor();
      await shot('catalog');
      await click('Подключить');
      await shot('connections');
      await p.getByRole('dialog').getByRole('button',{name:/ChatGPT Plus/}).click();
      await p.getByRole('button',{name:'Войти в ChatGPT'}).waitFor();
      await click('Подключить');
      await p.getByRole('dialog').getByRole('button',{name:/Anthropic/}).click();
      await shot('anthropic');
      await p.keyboard.press('Escape');
      assert.equal(await p.getByRole('dialog').count(), 0);
      await click('Войти в ChatGPT');
      await p.getByText('TEST-ONLY').waitFor();
      await click('Отменить вход');
      await p.getByText('TEST-ONLY').waitFor({ state: 'hidden' });
      await click('Подключить');
      await p.getByRole('dialog').getByRole('button',{name:/Anthropic/}).click();
      await p.locator('#key-label').fill('Тестовое подключение');
      await p.locator('#api-key').fill('fixture-only');
      await click('Добавить ключ');
      await p
        .locator('.keys')
        .getByText(/Тестовое подключение/)
        .waitFor();
      assert.equal(await p.locator('#api-key').inputValue(), '');
      await click('Telegram');
      await p.getByText('Бот не подключён').waitFor();
      await shot('telegram');
      await click('Google Calendar');
      await p.getByText('Календарь не подключён').waitFor();
      await shot('calendar');
      await click('Служба');
      await shot('service');
      await click('Шаблоны агентов');
      await p.locator('.role-list:visible').first().waitFor();
      await shot('templates');
      await click('Интерфейс');
      await p.getByLabel('Увеличенный текст').check();
      await p.getByLabel('Компактные списки').check();
      await shot('interface');
      await p.getByLabel('Увеличенный текст').uncheck();
      await p.getByLabel('Компактные списки').uncheck();
      await click('Навыки и инструкции');
      await shot('documents');
      await click('Серверы MCP');
      await p.getByText('В проекте пока нет серверов MCP.').waitFor();
      await shot('mcp-empty');
      await p.evaluate(() => window.servers = [
        {id:'research',url:'http://127.0.0.1:8809/mcp'},
        {id:'docs',url:'http://127.0.0.1:8810/mcp'}
      ]);
      await click('Обновить список серверов');
      await p.getByRole('button',{name:'Инструменты docs'}).waitFor();
      await shot('mcp');
      await p.getByRole('button',{name:'Инструменты docs'}).click();
      await p.getByText('list_docs').waitFor();
      await shot('mcp-tools');
      await p.getByRole('button',{name:'Инструменты docs'}).click();
      await p.evaluate(() => window.servers = []);
      await click('Память');
      await p.getByLabel('Поиск по памяти').fill('Работа');
      await click('Найти записи');
      await p.getByText('Найдено · Работа').waitFor();
      await click('Источник');
      await p.getByText('Исходное сообщение').waitFor();
      await shot('memory');
      await click('Graph Harness');
      for (const [label, name] of [['Бюджет','budget'],['Пресеты','presets'],['Сравнение','comparison'],['Команды','commands']]) {
        await p.locator('.project-header:visible .workspace-tools summary').click();
        await click(label);
        await shot(name);
      }
    }
    await click('Граф агентов');
    assert.equal(await p.locator('.project-header:visible').getByText('Пресет проекта', { exact: true }).count(), 0);
    const card = p.locator('.react-flow__node[data-id="a1"]');
    if (process.env.COUNT === '0') {
      await p.locator('.map-empty').waitFor();
      await shot('empty');
      assert.deepEqual(errors, []);
      return;
    }
    await p.waitForFunction(
      (count) => document.querySelectorAll('.react-flow__node').length === count,
      Number(process.env.COUNT || 15),
    );
    await click('Вписать граф');
    await p.waitForFunction(() => {
      const area = document.querySelector('.graph-canvas').getBoundingClientRect();
      const controls = document.querySelector('.react-flow__controls').getBoundingClientRect();
      return [...document.querySelectorAll('.react-flow__node')].every(node => {
        const rect = node.getBoundingClientRect();
        return rect.top >= area.top && rect.bottom < controls.top;
      });
    });
    await checkCaption();
    await shot('editor');
    if (process.env.EXTENDED) {
      await require('./window-hit-test.cjs')(app, p);
      await click('Открыть навигацию');
      await p.locator('.workspace-nav:visible').waitFor();
      await shot('graph-navigation');
      await click('Поручения');
      await p.locator('.work-overview:visible').waitFor();
      await click('Граф агентов');
      await click('Свернуть навигацию');
      await p.locator('.workspace-nav').waitFor({state:'hidden'});
    }
    if (process.platform === 'win32' && process.env.EXTENDED) {
      const shown = await app.evaluate(({ BrowserWindow, Menu }) => new Promise(resolve => {
        const win = BrowserWindow.getAllWindows()[0];
        const menu = Menu.getApplicationMenu();
        const timeout = setTimeout(() => resolve(false), 3000);
        menu.once('menu-will-show', () => {
          clearTimeout(timeout);
          setImmediate(() => { menu.closePopup(); resolve(true); });
        });
        win.focus();
        win.webContents.focus();
        for (const type of ['keyDown', 'keyUp']) win.webContents.sendInputEvent({ type, keyCode: 'F10' });
      }));
      assert.ok(shown, 'F10 opens the native application menu');
    }
    if (process.env.EXTENDED) {
      await click('В работе');
      await p.getByText('Нет агентов с выбранной активностью').waitFor();
      await click('Все');
      await card.waitFor();
      await click('Вписать граф');
      const opener = await p.evaluateHandle(() => document.activeElement);
      await p.keyboard.press('Control+k');
      const find = p.getByRole('searchbox',{name:'Имя агента'});
      await find.fill('Ничего не найдено XYZ');
      await p.getByText('Агенты не найдены').waitFor();
      await find.fill('Подготовить отчёт');
      await p.locator('.agent-search button').filter({hasText:'Фронтенд'}).waitFor();
      await p.keyboard.press('Escape');
      // Chromium consumes Escape to clear a populated search input first.
      if (await find.isVisible()) {
        assert.equal(await find.inputValue(), '');
        await p.keyboard.press('Escape');
      }
      await p.getByRole('dialog').waitFor({state:'hidden'});
      await p.waitForFunction(el => el === document.activeElement, opener);
      await opener.dispose();
    }
    await card.click({ button: 'right' });
    await p.getByRole('button', { name: 'Связанный агент' }).waitFor();
    await shot('context-menu');
    await p.keyboard.press('Escape');
    assert.equal(await p.getByRole('dialog').count(), 0);
    await card.click();
    await p.locator('.session-inspection h3').filter({ hasText: 'Фронтенд' }).waitFor();
    await click('Вписать граф');
    await p.waitForFunction(() => {
      const area = document.querySelector('.graph-canvas').getBoundingClientRect();
      return [...document.querySelectorAll('.react-flow__node')].every((node) => {
        const rect = node.getBoundingClientRect();
        return rect.left >= area.left - 1 && rect.right <= area.right + 1;
      });
    });
    await shot('graph');
    assert.ok(await p.evaluate(() => {
      const inspector = document.querySelector('.graph-agent-card').getBoundingClientRect();
      return [...document.querySelectorAll('.map-bar button')].every(button => {
        const rect = button.getBoundingClientRect();
        return rect.bottom <= inspector.top || rect.right <= inspector.left;
      });
    }), 'Inspector must not cover the graph toolbar');
    if (process.env.EXTENDED) {
      await click('Упорядочить');
      await shot('layout');
      await p.keyboard.press('Escape');
      assert.equal(await p.getByText('Предпросмотр раскладки').count(), 0);
      assert.deepEqual(await p.evaluate(() => window.positions), []);
      await click('Упорядочить');
      await click('Применить позиции');
      await p.getByText('Отменить раскладку').waitFor();
      const writesBeforeUndo = await p.evaluate(() => window.positions.length);
      assert.ok(writesBeforeUndo > 0);
      await click('Отменить раскладку');
      await p.waitForFunction((count) => window.positions.length === count * 2, writesBeforeUndo);
      await p.evaluate(() => {
        window.failAt = window.positions.length + 2;
      });
      await click('Упорядочить');
      await click('Применить позиции');
      await p.getByText(/Сохранение прервано/).waitFor();
      assert.equal(await p.evaluate(() => window.positions.length), writesBeforeUndo * 2 + 1);
      await p.evaluate(() => {
        window.failAt = 0;
      });
      await click('Упорядочить');
      await click('Применить позиции');
      await p.getByText('Отменить раскладку').waitFor();
      const saved = await p.evaluate(() => {
        window.layout.a1.x += 75;
        return window.positions.length;
      });
      await click('Отменить раскладку');
      await p.getByText(/Позиции изменены другим клиентом/).waitFor();
      assert.equal(await p.evaluate(() => window.positions.length), saved);
      await click('Закрыть уведомление');
      await card.focus();
      const prior = await p.evaluate(() => window.layout.a1.x);
      await card.press('ArrowRight');
      await p.getByText('Отменить перемещение').waitFor();
      assert.notEqual(await p.evaluate(() => window.layout.a1.x), prior);
      await card.press('Control+z');
      await p.waitForFunction((x) => window.layout.a1.x === x, prior);
      await p.keyboard.press('Control+k');
      const search = p.getByRole('searchbox', { name: 'Имя агента' });
      await search.fill('Фронтенд');
      await search.press('Enter');
      await p.locator('.node-settings:visible summary').first().click();
      await p.locator('.agent-profile:visible input[name=name]').waitFor();
      await shot('profile');
      const profileName = p.locator('.agent-profile:visible input[name=name]');
      await profileName.fill('Локальное имя');
      await p.locator('.profile-list:visible').getByRole('button', { name: 'Координатор' }).click();
      assert.equal(await profileName.inputValue(), 'Координатор');
      await p.locator('.profile-list:visible').getByRole('button', { name: 'Фронтенд' }).click();
      assert.equal(await profileName.inputValue(), 'Локальное имя');
      await click('Сбросить');
      await click('Модель');
      await p.locator('.agent-profile:visible select[name=connectionId]').selectOption('extra');
      await p.locator('.agent-profile:visible select[name=model]').selectOption('test');
      await p.locator('.agent-profile:visible button[type=submit]').click();
      await p.locator('.profile-identity').getByText('Ревизия 2').waitFor();
      await p.locator('.node-settings > summary').click();
      await p.locator('.node-settings > summary').click();
      await click('Модель');
      assert.equal(await p.locator('.agent-profile:visible select[name=connectionId]').inputValue(), 'extra');
      assert.equal(await p.locator('.agent-profile:visible select[name=model]').inputValue(), 'test');
      await shot('model');
      await click('Доступ');
      await shot('access');
      await click('Инструменты');
      await shot('tools');
      await click('Память');
      await shot('agent-memory');
      await click('Доступ');
      await p.locator('.agent-profile:visible select[name=scope]').selectOption('folders');
      const folders = p.locator('.agent-profile:visible textarea[name=folders]');
      await folders.fill('../x');
      assert.equal(await folders.getAttribute('aria-invalid'), 'true');
      await folders.fill('tests');
      assert.equal(await folders.getAttribute('aria-invalid'), 'false');
      await p.locator('.node-settings:visible summary').first().click();
      await p.locator('.peer-list:visible button').first().click();
      await p.waitForFunction(() => document.activeElement?.hasAttribute('data-pair'));
      await shot('connection-rights');
      await click('Изменить права');
      await p.waitForFunction(() => document.activeElement?.matches('.connection-list [data-pair]'));
      await shot('edit-rights');
      await p.keyboard.press('Escape');
      await p.locator('.session-inspection:visible').first().waitFor();
    }
    await click('Соседи');
    await click('Приблизить');
    const reply = p.locator('textarea[name=reply]:visible');
    await reply.fill('Проверить отправку');
    const camera = () =>
      p
        .locator('.react-flow__viewport')
        .first()
        .evaluate((el) => el.style.transform);
    const expectedNeighbors = 2 + Math.max(0, Math.min(3, Number(process.env.COUNT || 15) - 4));
    await p.waitForFunction(count => document.querySelectorAll('.react-flow__node').length === count, expectedNeighbors);
    const transform = await camera();
    const open = () => p.locator('.session-history-link:visible').click();
    await open();
    const input = p.locator('textarea[name=prompt]:visible');
    assert.equal(await input.inputValue(), 'Проверить отправку');
    await input.evaluate((el) =>
      el.dispatchEvent(new KeyboardEvent('keydown', { bubbles: true, key: 'Enter', ctrlKey: true, isComposing: true })),
    );
    assert.equal(await p.evaluate(() => window.turns.length), 0);
    await shot('chat');
    if (process.env.EXTENDED) {
      await p.locator('.route-info:visible summary').click();
      await click('Настроить модель агента');
      await p.locator('.agent-profile:visible select[name=model]').waitFor();
      assert.equal(await p.locator('.profile-picker').first().inputValue(), 'a1');
      await p.locator('.node-settings:visible > summary').click();
      await input.waitFor();
      assert.equal(await input.inputValue(), 'Проверить отправку');
      await p.locator('.review-link:visible').first().click();
      await shot('chat-diff');
      await click('Закрыть изменения');
      await p.locator('.timeline:visible').evaluate(area => area.scrollTop = area.scrollHeight);
    }
    if (process.env.EXTENDED) {
      const recipient = p.getByLabel('Собеседник в запуске');
      await recipient.selectOption('sa0');
      assert.equal(await input.inputValue(), '');
      await input.fill('Другому агенту');
      await recipient.selectOption('sa1');
      assert.equal(await input.inputValue(), 'Проверить отправку');
      await input.fill('@');
      await input.press('ArrowDown');
      await input.press('Enter');
      assert.equal(await input.inputValue(), '@Фронтенд ');
      assert.equal(await p.evaluate(() => window.turns.length), 0);
      await input.fill('');
      await input.evaluate(field => {
        const transfer = new DataTransfer();
        transfer.items.add(new File(['проверка'], 'check.txt'));
        field.dispatchEvent(new DragEvent('drop', {bubbles:true, cancelable:true, dataTransfer:transfer}));
      });
      await p.waitForFunction(() => document.querySelector('textarea[name=prompt]')?.value.includes('проверка'));
      await input.fill('');
      await p.locator('.composer:visible input[type=file]').setInputFiles({
        name: 'notes.txt',
        mimeType: 'text/plain',
        buffer: Buffer.from('Пример текста'),
      });
      await p.waitForFunction(() => document.querySelector('textarea[name=prompt]').value.includes('Пример текста'));
      assert.equal(await p.getByRole('button', { name: 'Скопировать код' }).count(), 1);
      await input.fill('я'.repeat(32000));
      assert.equal((await input.inputValue()).length, 32000);
      await input.fill('Проверить отправку');
    }
    await input.press('Control+Enter');
    await input.press('Control+Enter');
    await input.fill('Следующий вопрос');
    const area = p.locator('.timeline:visible');
    await area.evaluate((el) => (el.scrollTop = 310));
    await p.getByText('К последним сообщениям ↓').waitFor();
    await click('Граф');
    assert.equal(await reply.inputValue(), 'Следующий вопрос');
    assert.equal(await camera(), transform);
    await p.getByRole('button', { name: 'Весь граф' }).waitFor();
    await open();
    await click('Личное пространство');
    await p.locator('.conversation-messages:visible li').first().waitFor();
    await shot('personal');
    assert.equal(await input.inputValue(), '');
    await input.fill('Личный черновик');
    assert.deepEqual(await p.evaluate(() => window.turns), [[1, 'repo', 'sa1', 'Проверить отправку']]);
    await p.evaluate(() => window.finishTurn());
    assert.equal(await input.inputValue(), 'Личный черновик');
    assert.equal(await p.getByText('Ответ для sa1').count(), 0);
    await click('Платформа');
    await p.getByText('Ответ для sa1').waitFor();
    assert.equal(await input.inputValue(), 'Следующий вопрос');
    assert.ok(Math.abs((await area.evaluate((el) => el.scrollTop)) - 310) < 2);
    await click('Граф');
    assert.equal(await camera(), transform);
    assert.equal(await reply.inputValue(), 'Следующий вопрос');
    for (const [width, height] of [
      [1280, 800],
      [900, 640],
    ]) {
      await resize(width, height);
      await checkCaption();
      await shot('graph-' + width);
      if (process.env.EXTENDED) await require('./window-hit-test.cjs')(app, p);
      assert.ok(await p.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
    }
    if (process.env.EXTENDED) {
      for (const zoom of [1.25, 1.5]) {
        await app.evaluate(({ BrowserWindow }, factor) => BrowserWindow.getAllWindows()[0].webContents.setZoomFactor(factor), zoom);
        await p.waitForFunction(factor => Math.abs(innerWidth - 900 / factor) < 2, zoom);
        await checkCaption();
        await shot('compact-map-' + zoom * 100);
        assert.ok(await p.evaluate(() => {
          const controls = document.querySelector('.react-flow__controls').getBoundingClientRect();
          return controls.bottom <= innerHeight && controls.left >= 0;
        }), 'Zoom controls must stay on the canvas');
        await p.locator('.node-settings:visible > summary').click();
        const picker = p.locator('.profile-picker:visible');
        await picker.selectOption('a0');
        await picker.selectOption('a1');
        await shot('compact-profile-' + zoom * 100);
        await p.locator('.node-settings:visible > summary').click();
        await open();
        await input.waitFor();
        await shot('compact-chat-' + zoom * 100);
        assert.equal(await p.locator('.overview-nav:visible .open-map:visible').count(), 0);
        assert.equal(await input.inputValue(), 'Следующий вопрос');
        await click('Граф');
      }
      await app.evaluate(({ BrowserWindow }) => BrowserWindow.getAllWindows()[0].webContents.setZoomFactor(1));
      await resize(1440, 900);
      await p.emulateMedia({ reducedMotion: 'reduce' });
      await open();
      await input.fill('Уточнить результат');
      await input.press('Control+Enter');
      await p.getByText('Результат неизвестен. Сверьте историю беседы перед повтором.').waitFor();
      assert.equal(await input.inputValue(), 'Уточнить результат');
      await shot('unknown');
      await click('Проверить историю');
      await p.getByRole('button',{name:'Проверить историю'}).waitFor();
      assert.equal(await p.evaluate(() => window.retryIds.length), 1);
      await input.press('Control+Enter');
      const attempts = await p.evaluate(() => window.retryIds);
      assert.equal(attempts.length, 2);
      assert.equal(attempts[0], attempts[1]);
      await input.fill('Отложенный запрос');
      await input.press('Control+Enter');
      await p.waitForFunction(() => window.turns.length === 2);
      await p.locator('.shell-settings summary').click();
      await click('Служба');
      await p.locator('#service-mode').selectOption('remote');
      await p.locator('.remote-service:visible').waitFor();
      await p.keyboard.press('Escape');
      await p.locator('.remote-service').waitFor({state:'hidden'});
      await p.locator('#service-mode').selectOption('remote');
      await p.locator('#service-address').fill('127.0.0.1:17342');
      await p.locator('#service-label').fill('Второй стенд');
      await shot('remote');
      await p.locator('#service-token').fill('fixture-only');
      await click('Подключиться');
      await p.getByText('Второй стенд', { exact: false }).first().waitFor();
      await click('Личное пространство');
      await p.getByText('Беседа второго стенда').waitFor();
      await p.evaluate(() => window.finishTurn());
      assert.equal(await input.inputValue(), '');
      assert.equal(await p.getByText('Ответ для sa1').count(), 0);
      for (const zoom of [1.25, 1.5, 1]) {
        await app.evaluate(
          ({ BrowserWindow }, factor) => BrowserWindow.getAllWindows()[0].webContents.setZoomFactor(factor),
          zoom,
        );
        await shot('personal-' + zoom * 100);
        assert.ok(await p.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
      }
    }
    console.log('Graph → conversation → graph passed');
    assert.deepEqual(errors, []);
  } finally {
    await app.close();
    rmSync(profile, { recursive: true, force: true, maxRetries: 3 });
  }
}
run().catch((e) => {
  console.error(e);
  process.exitCode = 1;
});
