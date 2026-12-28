const { windowChrome, installWindowMenu } = require('./window-chrome.cjs');
const { app, Menu, BrowserWindow, dialog, ipcMain, safeStorage, shell } = require('electron');
const { mkdtempSync, rmSync } = require('node:fs');
const { tmpdir } = require('node:os');
const { join, resolve } = require('node:path');
const { pathToFileURL } = require('node:url');
const { connectLocalService } = require('./backend.cjs');
const { createServiceRouter } = require('./service-router.cjs');
const { servicePreference } = require('./service-preference.cjs');
const { registerTelegramHandlers } = require('./telegram-settings.cjs');
const { calendarSignIn } = require('./calendar-oauth.cjs');
const { calendarClientStore } = require('./calendar-client-store.cjs');
const { prepareLlmStorage } = require('./llm-storage.cjs');

const rendererPath = join(__dirname, '..', 'dist', 'index.html');
const rendererUrl = pathToFileURL(rendererPath).href;

async function createWindow(show = true) {
  const window = new BrowserWindow({
    ...windowChrome,
    width: 900,
    height: 640,
    show: false,
    webPreferences: {
      preload: join(__dirname, 'preload.cjs'),
      contextIsolation: true,
      sandbox: true,
    },
  });
  installWindowMenu(window, Menu);
  await window.loadFile(rendererPath);
  if (show) {
    window.maximize();
    window.show();
  }
  return window;
}

function registerHandlers(router, calendar) {
  function handle(channel, handler) {
    ipcMain.handle(channel, (event, ...args) => {
      const frame = event.senderFrame;
      if (!frame || frame !== event.sender.mainFrame || frame.url.split('#', 1)[0] !== rendererUrl) {
        throw new Error('Подключение к службе доступно только в окне Graph Harness.');
      }
      return handler(...args);
    });
  }

  registerTelegramHandlers(handle, router, async target => {
    const destination = target.address ? `${target.label} (${target.address})` : target.label;
    const options = { title: `Выбрать токен Telegram для службы «${destination}»`, properties: ['openFile', 'showHiddenFiles'] };
    const window = BrowserWindow.getFocusedWindow();
    const result = window ? await dialog.showOpenDialog(window, options) : await dialog.showOpenDialog(options);
    return result.canceled ? null : result.filePaths[0];
  });
  handle('calendar:status', id => calendar.status(id));
  handle('calendar:connect', id => calendar.connect(id));
  handle('backend:health', router.health);
  handle('backend:target', router.target);
  handle('backend:select', router.select);
  const llmHandlers = {
    'llm:add-api-key-connection': 'addApiKeyConnection',
    'llm:open-chatgpt-device-page': 'openChatGptDevicePage',
    'llm:settings': 'getLlmSettings',
    'llm:add-openai-connection': 'addOpenAiConnection',
    'llm:remove-connection': 'removeLlmConnection',
    'llm:start-chatgpt-sign-in': 'startChatGptSignIn',
    'llm:cancel-chatgpt-sign-in': 'cancelChatGptSignIn',
    'llm:forget-chatgpt-registration': 'forgetChatGptRegistration',
    'llm:list-models': 'listLlmModels',
    'llm:save-role': 'saveLlmRole',
    'llm:delete-role': 'deleteLlmRole',
    'llm:respond-as-role': 'respondAsLlmRole',
    'llm:test-role': 'testLlmRole',
  };
  for (const [channel, method] of Object.entries(llmHandlers)) {
    handle(channel, (targetId, ...args) => router.invokeLlm(targetId, method, ...args));
  }
  handle('kernel:choose-folder', async (targetId) => {
    const target = router.target();
    if (target.mode !== 'local' || target.id !== targetId) throw Error('Выберите локальную службу для открытия папки.');
    const options = { title: 'Открыть папку проекта', properties: ['openDirectory'] };
    const window = BrowserWindow.getFocusedWindow();
    const result = window ? await dialog.showOpenDialog(window, options) : await dialog.showOpenDialog(options);
    if (result.canceled || !result.filePaths.length) return null;
    return router.invokeKernel(targetId, 'openProject', result.filePaths[0]);
  });
  const kernelHandlers = {
    'kernel:create-project': 'createProject',
    'kernel:budget-read': 'readBudget',
    'kernel:budget-save': 'saveBudget',
    'kernel:comparison-budget': 'registerComparisonBudget',
    'kernel:work-decisions': 'workDecisions',
    'kernel:command-review': 'commandReview',
    'kernel:command-reviews': 'commandReviews',
    'kernel:command-decision': 'decideCommand',
    'kernel:memory-proposals': 'memoryProposals',
    'kernel:confirm-memory-proposal': 'confirmMemoryProposal',
    'kernel:skip-memory-proposal': 'skipMemoryProposal',
    'kernel:forget-memory-proposal': 'forgetMemoryProposal',
    'kernel:conversation-saved-memory': 'savedConversationMemory',
    'kernel:delete-personal-session': 'deletePersonalSession',
    'kernel:memory-search': 'memorySearch',
    'kernel:memory-source': 'memorySource',
    'kernel:usage-summary': 'usageSummary',
    'kernel:run-traces': 'runTraces',
    'kernel:run-checks': 'runChecks',
    'kernel:agent-templates': 'listAgentTemplates',
    'kernel:agent-template-create': 'createAgentTemplate',
    'kernel:agent-template-edit': 'editAgentTemplate',
    'kernel:agent-template-remove': 'removeAgentTemplate',
    'kernel:agent-template-preview': 'previewAgentTemplate',
    'kernel:agent-template-add': 'addAgentTemplate',
    'kernel:mcp-servers': 'listMcpServers',
    'kernel:mcp-register': 'registerMcpServer',
    'kernel:mcp-tools': 'discoverMcpTools',
    'kernel:presets': 'listPresets',
    'kernel:preset-create': 'createPreset',
    'kernel:preset-read': 'preset',
    'kernel:preset-rename': 'renamePreset',
    'kernel:preset-version': 'savePresetVersion',
    'kernel:comparisons': 'comparisons',
    'kernel:comparison-preview': 'previewComparison',
    'kernel:comparison-start': 'startComparison',
    'kernel:comparison-read': 'comparison',
    'kernel:preset-preview': 'previewPreset',
    'kernel:preset-connection': 'allowPresetConnection',
    'kernel:preset-apply': 'applyPreset',
    'kernel:projects': 'listProjects',
    'kernel:remove-project': 'removeProject',
    'kernel:open': 'openProject',
    'kernel:snapshot': 'snapshot',
    'kernel:messages': 'messages',
    'kernel:changes': 'changes',
    'kernel:start-run': 'startRun',
    'kernel:start-graph-delegation': 'startGraphDelegation',
    'kernel:retry-graph-delegation': 'retryGraphDelegation',
    'kernel:start-delegation': 'startDelegation',
    'kernel:delegation': 'delegation',
    'kernel:acceptance': 'acceptance',
    'kernel:apply-patch': 'applyPatch',
    'kernel:execute-turn': 'executeTurn',
    'kernel:personal': 'openPersonal',
    'kernel:personal-session-create': 'createPersonalSession',
    'kernel:calendar-proposals': 'calendarProposals',
    'kernel:confirm-calendar-proposal': 'confirmCalendarProposal',
    'kernel:session-work': 'sessionWork',
    'kernel:board': 'board',
    'kernel:documents': 'documents',
    'kernel:document': 'document',
    'kernel:save-document': 'saveDocument',
    'kernel:save-graph': 'saveGraph',
    'kernel:save-position': 'savePosition',
    'kernel:publish-task': 'publishTask',
    'kernel:claim-task': 'claimTask',
    'kernel:complete-task': 'completeTask',
  };
  for (const [channel, method] of Object.entries(kernelHandlers)) {
    handle(channel, (targetId, ...args) => router.invokeKernel(targetId, method, ...args));
  }
}

if (require('electron-squirrel-startup')) {
  app.quit();
} else {
  const smoke = process.argv.includes('--smoke-test');
  if (smoke) {
    const profileRoot = app.commandLine.getSwitchValue('user-data-dir') || tmpdir();
    const profile = mkdtempSync(resolve(profileRoot, 'graph-harness-smoke-'));
    app.setPath('userData', profile);
    app.on('quit', () => {
      try {
        rmSync(profile, { recursive: true, force: true });
      } catch {
        // Chromium may still hold a file in this disposable profile.
      }
    });
  }

  let backend;
  if (smoke) app.on('will-quit', () => { void backend?.stopLocalForSmoke(); });
  app.on('second-instance', () => {
    const window = BrowserWindow.getAllWindows()[0];
    if (!window) return;
    if (window.isMinimized()) window.restore();
    window.focus();
  });
  app.on('window-all-closed', () => {
    if (process.platform !== 'darwin') app.quit();
  });

  async function start() {
    const userDataPath = app.getPath('userData');
    const openExternal = (url) => shell.openExternal(url);
    const preference = servicePreference(userDataPath);
    backend = createServiceRouter({
      openExternal,
      initialTarget: await preference.read(),
      saveTarget: preference.write,
      local: async () => connectLocalService({
        packaged: app.isPackaged,
        resourcesPath: process.resourcesPath,
        userDataPath,
        storage: await prepareLlmStorage({ safeStorage, userDataPath }),
        openExternal,
      }),
    });
    const calendar = calendarSignIn({ router: backend, openExternal,
      store: calendarClientStore({ safeStorage, userDataPath,
        overridePath: process.env.GRAPH_HARNESS_GOOGLE_DESKTOP_CLIENT_FILE,
        packagedPath: app.isPackaged ? join(process.resourcesPath, 'google-calendar-desktop-client.json') : undefined,
        selectFile: async () => {
          const options = { title: 'Выбрать JSON OAuth-клиента Google типа Desktop app',
            properties: ['openFile'], filters: [{ name: 'Google Desktop client', extensions: ['json'] }] };
          const window = BrowserWindow.getFocusedWindow();
          const result = window ? await dialog.showOpenDialog(window, options) : await dialog.showOpenDialog(options);
          return result.canceled ? null : result.filePaths[0];
        },
      }),
    });
    app.on('will-quit', calendar.dispose);
    registerHandlers(backend, calendar);

    const window = await createWindow(!smoke);
    if (smoke) {
      const healthy = await window.webContents.executeJavaScript('window.harness.getBackendHealth()');
      if (!healthy) throw new Error('Java backend is not ready');
      const llmReady = await window.webContents.executeJavaScript(`(async () => {
        const harness = window.harness;
        const api = harness.forTarget((await harness.getServiceTarget()).id);
        const id = '8ddd7948-3558-49d5-80e2-62b5b2e8e0e7';
        const role = await api.saveLlmRole(id, {
          name: 'Smoke role', connectionId: null, model: null,
        });
        const settings = await api.getLlmSettings();
        await api.deleteLlmRole(id);
        return role.id === id && settings.roles.some((entry) => entry.id === id)
          && Array.isArray(settings.connections) && typeof settings.storagePersistent === 'boolean';
      })()`);
      if (!llmReady) throw new Error('LLM settings IPC did not round-trip a draft role');
      const calendarReady = await window.webContents.executeJavaScript(`(async () => {
        const api = window.harness;
        const status = await api.getCalendarConnection((await api.getServiceTarget()).id);
        return typeof status.connected === 'boolean' && typeof status.managedExternally === 'boolean'
          && typeof status.clientConfigured === 'boolean' && status.signingIn === false;
      })()`);
      if (!calendarReady) throw new Error('Calendar settings IPC did not return the owner connection status');
      console.log('HARNESS_CALENDAR_SMOKE_OK');
      console.log('HARNESS_SMOKE_OK');
      await backend.stopLocalForSmoke();
      window.close();
      app.quit();
      return;
    }

    app.on('activate', () => {
      if (BrowserWindow.getAllWindows().length === 0) void createWindow().catch(fail);
    });
  }

  function fail(error) {
    console.error(error);
    if (smoke) void backend?.stopLocalForSmoke();
    app.exit(1);
  }

  if (app.requestSingleInstanceLock()) {
    app.whenReady().then(start).catch(fail);
  } else {
    app.quit();
  }
}
