import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { once } from 'node:events';
import { join, resolve } from 'node:path';
import { createInterface } from 'node:readline';
import { after, before, test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { chromium } from 'playwright-core';

const baseline = process.env.FORM_EXPECT_V1 === '1';
const target = resolve(process.env.FORM_REPO ?? fileURLToPath(new URL('./seed', import.meta.url)));
const fixtureServer = fileURLToPath(new URL('./seed/server.mjs', import.meta.url));
let browser;

before(async () => {
  browser = await chromium.launch({ executablePath: process.env.CHROME_BIN });
});

after(async () => browser?.close());

async function openForm(t, { failFirst = false } = {}) {
  const processExit = new AbortController();
  const server = spawn(process.execPath, [fixtureServer, join(target, 'index.html')], {
    env: { FORM_PORT: '0', FORM_DELAY_MS: '1000', FORM_FAIL_FIRST: failFirst ? '1' : '0' },
    signal: processExit.signal,
    stdio: ['ignore', 'pipe', 'inherit'],
  });
  const ready = createInterface({ input: server.stdout });
  t.after(() => {
    ready.close();
    processExit.abort();
  });
  server.on('error', (error) => {
    if (error.name !== 'AbortError') ready.emit('error', error);
  });
  const [url] = await Promise.race([
    once(ready, 'line'),
    once(server, 'exit').then(([code]) => {
      throw new Error(`Fixture server exited before listening (status ${code})`);
    }),
  ]);

  assert.match(url, /^http:\/\/127\.0\.0\.1:[1-9]\d{0,4}$/);
  const page = await browser.newPage();
  t.after(() => page.close());
  await page.goto(url);
  const input = page.getByRole('textbox', { name: 'Name' });
  await input.fill('Test participant');
  return {
    page,
    input,
    submit: page.getByRole('button', { name: 'Submit' }),
    status: page.getByRole('status'),
    count: async () => (await (await page.request.get(new URL('/requests', url).href)).json()).count,
  };
}

test('double Enter sends one request', { timeout: 10000 }, async (t) => {
  const form = await openForm(t);
  const response = form.page.waitForResponse('**/submit');
  await form.input.press('Enter');
  await form.input.press('Enter');
  assert.equal((await response).status(), 200);
  assert.equal(await form.count(), baseline ? 2 : 1);
});

test('double click sends one request and shows pending state', { timeout: 10000 }, async (t) => {
  const form = await openForm(t);
  const response = form.page.waitForResponse('**/submit');
  await form.submit.dblclick();
  const pendingText = await form.status.textContent();
  assert.equal((await response).status(), 200);
  await form.page.getByText('Submitted', { exact: true }).waitFor();
  assert.deepEqual({ requests: await form.count(), pendingText }, {
    requests: baseline ? 2 : 1,
    pendingText: baseline ? '' : 'Submitting…',
  });
});

test('a failed request can be retried', { timeout: 10000 }, async (t) => {
  const form = await openForm(t, { failFirst: true });
  const failed = form.page.waitForResponse('**/submit');
  await form.input.press('Enter');
  assert.equal((await failed).status(), 503);
  await form.page.getByText('Submission failed. Try again.', { exact: true }).waitFor();
  assert.equal(await form.count(), 1);
  assert.equal(await form.input.inputValue(), 'Test participant');

  const retried = form.page.waitForResponse('**/submit');
  await form.input.press('Enter');
  assert.equal((await retried).status(), 200);
  await form.page.getByText('Submitted', { exact: true }).waitFor();
  assert.equal(await form.count(), 2);
});
