import test from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';
import { once } from 'node:events';
import { createHmac } from 'node:crypto';
import { mkdtemp, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { relay } from './miniapp-relay.mjs';

async function listen(t, server) {
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  t.after(() => { server.closeAllConnections(); server.close(); });
  return server.address().port;
}

test('relay serves only Mini App routes from the proven service and follows a port change', async t => {
  const profile = await mkdtemp(join(tmpdir(), 'miniapp-test-'));
  t.after(() => rm(profile, { recursive: true, force: true }));
  await writeFile(join(profile, 'client-token'), 'test-token');
  let calls = 0;
  let authenticatedSocket;
  const service = http.createServer((req, res) => {
    if (req.url === '/api/v1/service/challenge') {
      authenticatedSocket = req.socket;
      const hash = createHmac('sha256', 'test-token').update(req.headers['x-harness-challenge']).digest('hex');
      res.writeHead(200, { 'Content-Length': 64 }).end(hash);
      return;
    }
    assert.equal(req.socket, authenticatedSocket);
    assert.equal(req.headers.authorization, undefined);
    assert.equal(req.headers.cookie, undefined);
    calls++;
    res.setHeader('content-type', 'application/json');
    req.pipe(res);
  });
  const marker = join(profile, 'service.port');
  await writeFile(marker, String(await listen(t, service)));
  const base = 'http://127.0.0.1:' + await listen(t, relay(profile));
  const options = { method: 'POST', body: '{}', headers: { 'Content-Type': 'application/json', authorization: 'private', cookie: 'private=1' } };
  const published = await fetch(base + '/miniapp/message', options);
  assert.equal(published.status, 200);
  assert.equal(await published.text(), '{}');
  assert.equal((await fetch(base + '/api/v1/kernel/projects')).status, 404);
  assert.equal((await fetch(base + '/miniapp/message')).status, 404);
  assert.equal((await fetch(base + '/miniapp/conversation', { ...options, body: 'x'.repeat(32769) })).status, 413);
  let privateDataReached = false;
  await writeFile(marker, String(await listen(t, http.createServer((req, res) => {
    if (req.url !== '/api/v1/service/challenge') privateDataReached = true;
    res.end('incorrect identity');
  }))));
  assert.equal((await fetch(base + '/miniapp/message', options)).status, 503);
  assert.equal(privateDataReached, false);
  assert.equal(calls, 1);
});
