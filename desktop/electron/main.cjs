const { app, BrowserWindow, ipcMain } = require('electron');
const { join } = require('node:path');
const { startBackend } = require('./backend.cjs');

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
  await window.loadFile(join(__dirname, '..', 'dist', 'index.html'));
  return window;
}

if (require('electron-squirrel-startup')) {
  app.quit();
} else {
  let backend;
  app.on('will-quit', () => backend?.stop());
  app.on('window-all-closed', () => {
    if (process.platform !== 'darwin') app.quit();
  });

  async function start() {
    backend = startBackend({ packaged: app.isPackaged, resourcesPath: process.resourcesPath });
    ipcMain.handle('backend:health', async () => {
      try {
        return (await backend.health()).status === 'ok';
      } catch {
        return false;
      }
    });

    const smoke = process.argv.includes('--smoke-test');
    const window = await createWindow(!smoke);
    if (smoke) {
      const healthy = await window.webContents.executeJavaScript('window.harness.getBackendHealth()');
      if (!healthy) throw new Error('Java backend is not ready');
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
    backend?.stop();
    app.exit(1);
  }

  app.whenReady().then(start).catch(fail);
}
