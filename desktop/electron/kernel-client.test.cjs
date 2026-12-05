const assert = require('node:assert/strict');
const { once } = require('node:events');
const { createServer } = require('node:http');
const { test } = require('node:test');
const { createKernelClient } = require('./kernel-client.cjs');

const projectId = 'c0eff9fc-fca1-4376-8120-d7e92b90cf75';
const token = 'remote-kernel-token';

async function fixture(t, handle) {
  const server = createServer((request, response) => {
    assert.equal(request.headers.authorization, `Bearer ${token}`);
    response.setHeader('content-type', 'application/json');
    handle(request, response);
  });
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  t.after(() => new Promise((resolve) => server.close(resolve)));
  return createKernelClient({
    endpoint: async () => `http://127.0.0.1:${server.address().port}`,
    token,
  });
}

test('reads missed events from the exact cursor without changing the selected project', async (t) => {
  const cursor = `${projectId}:42`;
  const page = { nextCursor: `${projectId}:43`, events: [{ cursor: `${projectId}:43`, type: 'session.message' }] };
  const client = await fixture(t, (request, response) => {
    const url = new URL(request.url, 'http://127.0.0.1');
    assert.equal(url.pathname, `/api/v1/kernel/projects/${projectId}/events`);
    assert.equal(url.searchParams.get('after'), cursor);
    response.end(JSON.stringify(page));
  });

  assert.deepEqual(await client.changes(projectId, cursor), { page });
});

test('loads a fresh snapshot after the server rejects an expired cursor', async (t) => {
  const snapshot = { project: { id: projectId }, cursor: `${projectId}:15` };
  const paths = [];
  const client = await fixture(t, (request, response) => {
    paths.push(request.url);
    if (request.url.includes('/events?')) {
      response.writeHead(410).end(JSON.stringify({ code: 'cursor_unavailable', message: 'Expired cursor' }));
    } else {
      response.end(JSON.stringify(snapshot));
    }
  });

  assert.deepEqual(await client.changes(projectId, 'older-cursor'), { snapshot });
  assert.equal(paths.length, 2);
  assert.match(paths[1], /\/snapshot$/);
});

test('forwards a repository path verbatim to the Linux service without local file access', async (t) => {
  const directory = '/srv/fixtures/server-only-path';
  const client = await fixture(t, async (request, response) => {
    assert.equal(request.url, '/api/v1/kernel/projects');
    assert.equal(request.method, 'POST');
    let body = '';
    for await (const chunk of request) body += chunk;
    assert.deepEqual(JSON.parse(body), { directory });
    response.end(JSON.stringify({ id: projectId, directory }));
  });

  assert.deepEqual(await client.openProject(directory), { id: projectId, directory });
});
