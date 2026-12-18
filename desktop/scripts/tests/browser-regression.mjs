import assert from 'node:assert/strict';
import { execFile } from 'node:child_process';
import { existsSync } from 'node:fs';
import { mkdtemp, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';
import { promisify } from 'node:util';
import { createServer } from 'vite';

const chrome = process.env.CHROME_BIN ?? [
  '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
  '/usr/bin/google-chrome',
  '/usr/bin/chromium',
  join(process.env.ProgramFiles ?? '', 'Google/Chrome/Application/chrome.exe'),
].find(path => existsSync(path));

export function browserRegression(name, htmlFile) {
  test(name, { skip: chrome ? false : 'Set CHROME_BIN to run the browser regression' }, async t => {
    const workspace = await mkdtemp(join(tmpdir(), 'harness-browser-test-'));
    t.after(() => rm(workspace, { recursive: true, force: true, maxRetries: 3 }));
    const server = await createServer({
      root: fileURLToPath(new URL('../../', import.meta.url)),
      cacheDir: join(workspace, 'vite'),
      logLevel: 'error',
      // Packaged Java and Python trees can contain tens of thousands of files.
      optimizeDeps: { entries: ['scripts/tests/' + htmlFile] },
      server: { host: '127.0.0.1', port: 0, hmr: false, watch: null },
    });
    t.after(() => server.close());
    await server.listen();
    const url = new URL('scripts/tests/' + htmlFile, server.resolvedUrls.local[0]);
    const { stdout } = await promisify(execFile)(chrome, [
      '--headless', '--disable-gpu', '--disable-background-networking', '--user-data-dir=' + join(workspace, 'chrome'),
      '--virtual-time-budget=12000', '--dump-dom', url.href,
    ], { timeout: 45000 });
    assert.equal(stdout.match(/<output id="result">([^<]*)<\/output>/)?.[1], 'PASS');
  });
}
