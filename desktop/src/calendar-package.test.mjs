import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, writeFileSync, readFileSync, statSync, existsSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { stageGoogleClient } from '../scripts/stage-google-client.mjs';

test('provisions only the desktop registration and omits it on the next unconfigured build', t => {
  const dir = mkdtempSync(join(tmpdir(), 'harness-client-'));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  const registration = join(dir, 'registration.json');
  const destination = join(dir, 'google-calendar-desktop-client.json');
  const client = { client_id: '123-demo.apps.googleusercontent.com', client_secret: 'demo' };
  writeFileSync(registration, JSON.stringify({ installed: { ...client, auth_uri: 'unused' } }));
  stageGoogleClient(dir, registration);
  assert.deepEqual(JSON.parse(readFileSync(destination, 'utf8')), { installed: client });
  if (process.platform !== 'win32') assert.equal(statSync(destination).mode & 0o777, 0o644);
  stageGoogleClient(dir);
  assert.equal(existsSync(destination), false);
  writeFileSync(registration, JSON.stringify({ ...client, refresh_token: 'fixture-only' }));
  assert.throws(() => stageGoogleClient(dir, registration));
  assert.equal(existsSync(destination), false);
});
