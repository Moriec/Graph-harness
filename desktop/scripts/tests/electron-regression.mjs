import { app, BrowserWindow } from 'electron';
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { setTimeout as delay } from 'node:timers/promises';

const profile = process.env.HARNESS_TEST_PROFILE || mkdtempSync(join(tmpdir(), 'harness-electron-test-'));
app.setPath('userData', profile);
app.setPath('crashDumps', join(profile, 'crashes'));
app.on('window-all-closed', () => {});
app.disableHardwareAcceleration();
const fixtures = process.argv.slice(2);
const screenshotDir = process.env.HARNESS_UI_EVIDENCE_DIR;
void app.whenReady().then(async () => {
  let server;
  let status = 0;
  try {
    if (!fixtures.length || fixtures.some(file => !/^[a-z0-9-]+\.html$/.test(file))) {
      throw Error('Pass fixture filenames from desktop/scripts/tests');
    }
    const { createServer } = await import('vite');
    server = await createServer({
      root: fileURLToPath(new URL('../../', import.meta.url)), cacheDir: join(profile, 'vite'),
      optimizeDeps: { entries: fixtures.map(name => 'scripts/tests/' + name) },
      logLevel: 'error', server: { host: '127.0.0.1', port: 0, hmr: false, watch: null },
    });
    await server.listen();
    for (const fixture of fixtures) {
      const window = new BrowserWindow({ show: false, width: 1100, height: 900, webPreferences: { sandbox: true } });
      try {
        await window.loadURL(new URL('scripts/tests/' + fixture, server.resolvedUrls.local[0]).href);
        const deadline = Date.now() + 15000;
        let result;
        do {
          result = await window.webContents.executeJavaScript("document.querySelector('#result')?.textContent");
          if (result === 'PASS' || result?.startsWith('FAIL')) break;
          await delay(50);
        } while (Date.now() < deadline);
        if (result !== 'PASS') throw Error(fixture + ': ' + (result || 'fixture not loaded'));
        if (screenshotDir) {
          mkdirSync(screenshotDir, { recursive: true });
          const capture = await window.webContents.capturePage();
          writeFileSync(join(screenshotDir, fixture.replace(/\.html$/, '.png')), capture.toPNG());
        }
        console.log('PASS ' + fixture + ' (Electron ' + process.versions.electron + ')');
      } finally {
        window.destroy();
      }
    }
  } catch (error) {
    console.error(error);
    status = 1;
  } finally {
    await server?.close();
    // Chromium still holds its profile open while the application is running on Windows.
    if (!process.env.HARNESS_TEST_PROFILE) app.once('quit', () => {
      try { rmSync(profile, { recursive: true, force: true, maxRetries: 3 }); }
      catch (error) { console.warn('Could not remove temporary test profile', error.code); }
    });
    app.exit(status);
  }
});
