const { app, BrowserWindow, ipcMain, safeStorage, shell } = require('electron');
const { mkdtempSync, rmSync } = require('node:fs');
const { tmpdir } = require('node:os');
const { join, resolve } = require('node:path');
const { pathToFileURL } = require('node:url');
const { connectLocalService } = require('./backend.cjs');
const { prepareLlmStorage } = require('./llm-storage.cjs');

const rendererPath = join(__dirname, '..', 'dist', 'index.html');
const rendererUrl = pathToFileURL(rendererPath).href;

async function createWindow(show = true) {
  const window = new BrowserWindow({
    width: 900,
    height: 640,
    show,
    webPreferences: {
      preload: join(__dirname, 'preload.cjs'),
      contextIsolation: true,
      sandbox: true,
    },
  });
  await window.loadFile(rendererPath);
  return window;
}

function registerLlmHandlers(llm) {
  function handle(channel, handler) {
    ipcMain.handle(channel, (event, ...args) => {
      const frame = event.senderFrame;
      if (!frame || frame !== event.sender.mainFrame || frame.url.split('#', 1)[0] !== rendererUrl) {
        throw new Error('Настройки LLM доступны только в окне Graph Harness.');
      }
      return handler(...args);
    });
  }

  handle('llm:settings', llm.getLlmSettings);
  handle('llm:add-openai-connection', llm.addOpenAiConnection);
  handle('llm:add-api-key-connection', llm.addApiKeyConnection);
  handle('llm:open-chatgpt-device-page', llm.openChatGptDevicePage);
  handle('llm:remove-connection', llm.removeLlmConnection);
  handle('llm:start-chatgpt-sign-in', llm.startChatGptSignIn);
  handle('llm:cancel-chatgpt-sign-in', llm.cancelChatGptSignIn);
  handle('llm:forget-chatgpt-registration', llm.forgetChatGptRegistration);
  handle('llm:list-models', llm.listLlmModels);
  handle('llm:save-role', llm.saveLlmRole);
  handle('llm:delete-role', llm.deleteLlmRole);
  handle('llm:respond-as-role', llm.respondAsLlmRole);
  handle('llm:test-role', llm.testLlmRole);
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
  if (smoke) app.on('will-quit', () => backend?.stopForSmoke());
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
    const storage = await prepareLlmStorage({ safeStorage, userDataPath: app.getPath('userData') });
    backend = await connectLocalService({
      packaged: app.isPackaged,
      resourcesPath: process.resourcesPath,
      userDataPath: app.getPath('userData'),
      storage,
      openExternal: (url) => shell.openExternal(url),
    });
    ipcMain.handle('backend:health', async () => {
      try {
        return (await backend.health()).status === 'ok';
      } catch {
        return false;
      }
    });
    registerLlmHandlers(backend.llm);

    const window = await createWindow(!smoke);
    if (smoke) {
      const healthy = await window.webContents.executeJavaScript('window.harness.getBackendHealth()');
      if (!healthy) throw new Error('Java backend is not ready');
      const llmReady = await window.webContents.executeJavaScript(`(async () => {
        const api = window.harness;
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
      console.log('HARNESS_SMOKE_OK');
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
    if (smoke) backend?.stopForSmoke();
    app.exit(1);
  }

  if (app.requestSingleInstanceLock()) {
    app.whenReady().then(start).catch(fail);
  } else {
    app.quit();
  }
}
