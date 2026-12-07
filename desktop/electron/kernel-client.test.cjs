const assert = require('node:assert/strict');
const { once } = require('node:events');
const { createServer } = require('node:http');
const { test } = require('node:test');
const { createKernelClient } = require('./kernel-client.cjs');

const projectId = 'c0eff9fc-fca1-4376-8120-d7e92b90cf75';
const token = 'remote-kernel-token';

test('removes a project by ID on the selected service without passing a filesystem path', async (t) => {
  const client = await fixture(t, (request, response) => {
    assert.equal(request.method, 'DELETE');
    assert.equal(request.url, '/api/v1/kernel/projects/' + projectId);
    response.writeHead(204).end();
  });
  await client.removeProject(projectId);
});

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

test('explains unavailable preset resources when starting work', async t => {
  const client = await fixture(t, (_request, response) => {
    response.writeHead(409);
    response.end(JSON.stringify({ code: 'preset_reference_unresolved', message: 'Entry agent has unresolved preset references' }));
  });
  await assert.rejects(client.startRun(projectId, 'c0eff9fc-fca1-4376-8120-d7e92b90cf76', 'Fix heading', ['Heading is correct']),
    error => error.code === 'preset_reference_unresolved' && error.message.includes('допуск проекта'));
});

test('starts a supervised run with explicit criteria and reads its result without resubmitting', async t => {
  const commandId = 'c0eff9fc-fca1-4376-8120-d7e92b90cf76';
  const input = { commandId: 'c0eff9fc-fca1-4376-8120-d7e92b90cf79', dispatcherId: 'entry',
    agentId: 'dev', testerId: 'reviewer' };
  const solo = { commandId, agentId: 'dev', checkScript: 'sh check.sh' };
  const calls = [];
  const client = await fixture(t, async (request, response) => {
    let body = '';
    for await (const chunk of request) body += chunk;
    calls.push([request.method, request.url, body ? JSON.parse(body) : null]);
    response.end(JSON.stringify({ state: 'queued' }));
  });
  await client.startRun(projectId, commandId, 'Fix heading', ['Heading is correct']);
  await client.startDelegation(projectId, 'run', input);
  await client.delegation(projectId, 'run');
  await client.startDelegation(projectId, 'solo', solo);
  await client.startGraphDelegation(projectId, 'graph', { commandId });
  await client.retryGraphDelegation(projectId, 'graph', commandId);
  const runs = `/api/v1/kernel/projects/${projectId}/runs`;
  assert.deepEqual(calls, [
    ['POST', runs, { commandId, goal: 'Fix heading', criteria: ['Heading is correct'] }],
    ['POST', runs + '/run/delegation/team', input],
    ['GET', runs + '/run/delegation', null],
    ['POST', runs + '/solo/delegation', solo],
    ['POST', runs + '/graph/delegation/graph', { commandId }],
    ['POST', runs + '/graph/delegation/graph/retry', { commandId }],
  ]);
});

test('asks to update an older service without starting a single agent on its legacy endpoint', async t => {
  const calls = [];
  const client = await fixture(t, (request, response) => {
    calls.push(request.url);
    if (request.url.endsWith('/delegation')) response.end(JSON.stringify({ state: 'queued' }));
    else response.writeHead(404).end();
  });
  const team = { commandId: 'start', dispatcherId: 'entry', agentId: 'dev', testerId: 'qa', checkScript: 'sh test.sh' };
  await assert.rejects(client.startDelegation(projectId, 'run', team), /[Оо]бновите службу/);
  await assert.rejects(client.startGraphDelegation(projectId, 'run', { commandId: 'start' }), /[Оо]бновите службу/);
  const base = `/api/v1/kernel/projects/${projectId}/runs/run/delegation`;
  assert.deepEqual(calls, [base + '/team', base + '/graph']);
});

test('creates a personal conversation and scopes its calendar reads and confirmations to the new session', async (t) => {
  const sessionId = 'c0eff9fc-fca1-4376-8120-d7e92b90cf76';
  const session = { id: sessionId, agentId: 'entry', runId: null };
  const calls = [];
  const client = await fixture(t, async (request, response) => {
    let body = '';
    for await (const chunk of request) body += chunk;
    calls.push([request.method, request.url, body ? JSON.parse(body) : null]);
    response.end(JSON.stringify(calls.length === 1 ? session : []));
  });
  const commandId = 'f7f55666-714b-46c2-9512-f71431240093';
  assert.deepEqual(await client.createPersonalSession?.(projectId, commandId), session);
  await client.calendarProposals(sessionId);
  await client.confirmCalendarProposal('draft', sessionId);
  assert.deepEqual(calls, [
    ['POST', `/api/v1/kernel/projects/${projectId}/personal-sessions`, { commandId }],
    ['GET', `/api/v1/kernel/personal/calendar/proposals?sessionId=${sessionId}`, null],
    ['POST', `/api/v1/kernel/personal/calendar/proposals/draft/confirm?sessionId=${sessionId}`, null],
  ]);
});

test('previews exact personal calendar proposals and submits only the selected ID', async (t) => {
  const draft = { id: '92edbf2c-e287-4f2e-8a91-a4b587abdcb0', summary: 'Personal test',
    startsAt: '2026-12-07T08:30:00+03:00', endsAt: '2026-12-07T09:00:00+03:00', zone: 'Europe/Moscow' };
  const path = '/api/v1/kernel/personal/calendar/proposals';
  const client = await fixture(t, async (request, response) => {
    if (request.method === 'GET') {
      assert.equal(request.url, path);
      response.end(JSON.stringify([draft]));
    } else {
      assert.equal(request.method, 'POST');
      assert.equal(request.url, path + '/' + draft.id + '/confirm');
      let body = '';
      for await (const chunk of request) body += chunk;
      assert.equal(body, '');
      response.end(JSON.stringify({ id: 'calendar-event', summary: draft.summary }));
    }
  });
  assert.deepEqual(await client.calendarProposals(), [draft]);
  assert.deepEqual(await client.confirmCalendarProposal(draft.id), { id: 'calendar-event', summary: draft.summary });
});

test('lists pending session notes and retries confirmation of the same proposal after a gateway failure', async (t) => {
  const sessionId = 'c0eff9fc-fca1-4376-8120-d7e92b90cf76';
  const proposal = { id: 'proposal-1', sessionId, messageId: 'message-2', kind: 'finding', text: 'Наблюдение' };
  const finding = { id: proposal.id, text: proposal.text, sourceMessageId: proposal.messageId };
  const proposalsPath = `/api/v1/kernel/projects/${projectId}/sessions/${sessionId}/memory/proposals`;
  let gatewayReady = false;
  const client = await fixture(t, async (request, response) => {
    if (request.method === 'GET') {
      assert.equal(request.url, proposalsPath);
      response.end(JSON.stringify([proposal]));
      return;
    }
    assert.equal(request.method, 'POST');
    assert.equal(request.url, proposalsPath + '/proposal-1/confirm');
    let body = '';
    for await (const chunk of request) body += chunk;
    assert.deepEqual(JSON.parse(body), { confirmed: true });
    if (gatewayReady) response.end(JSON.stringify(finding));
    else response.writeHead(503).end(JSON.stringify({ message: 'Memory embedding gateway is not configured' }));
  });
  assert.deepEqual(await client.memoryProposals(projectId, sessionId), [proposal]);
  await assert.rejects(client.confirmMemoryProposal(projectId, sessionId, proposal.id), /503/);
  gatewayReady = true;
  assert.deepEqual(await client.confirmMemoryProposal(projectId, sessionId, proposal.id), finding);
});

test('confirms forgetting the selected draft in the owning conversation', async (t) => {
  const sessionId = 'owning-chat';
  const client = await fixture(t, async (request, response) => {
    assert.equal(request.url, `/api/v1/kernel/projects/${projectId}/sessions/${sessionId}/memory/proposals/draft-id/forget`);
    assert.equal(request.method, 'POST');
    let body = '';
    for await (const chunk of request) body += chunk;
    assert.deepEqual(JSON.parse(body), { confirmed: true });
    response.writeHead(204).end();
  });
  assert.equal(await client.forgetMemoryProposal(projectId, sessionId, 'draft-id'), null);
});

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

test('saves node coordinates separately from graph revisions', async (t) => {
  const agentId = 'agent-1';
  const position = { agentId, x: -40, y: 120 };
  const commandId = '99f38c9a-3c33-4b13-854b-a31e282e2238';
  const client = await fixture(t, async (request, response) => {
    assert.equal(request.method, 'PUT');
    assert.equal(request.url, `/api/v1/kernel/projects/${projectId}/layout/${agentId}`);
    let body = '';
    for await (const chunk of request) body += chunk;
    assert.deepEqual(JSON.parse(body), { commandId, x: -40, y: 120 });
    response.end(JSON.stringify(position));
  });

  assert.deepEqual(await client.savePosition(projectId, agentId, commandId, { x: -40, y: 120 }), position);
});

test('marks a message sent to the open chat as owner directed', async t => {
  const sessionId = 'c0eff9fc-fca1-4376-8120-d7e92b90cf76';
  const client = await fixture(t, async (request, response) => {
    let body = '';
    for await (const chunk of request) body += chunk;
    assert.equal(request.url, `/api/v1/kernel/projects/${projectId}/sessions/${sessionId}/turns`);
    response.end(body);
  });
  assert.deepEqual(await client.executeTurn(projectId, sessionId, 'ask', 'как запустить мне'),
    { commandId: 'ask', text: 'как запустить мне', ownerDirected: true });
});

test('saves a directed graph change with the current server revision', async (t) => {
  const change = {
    commandId: 'aa70d557-fdd5-4db4-b4b2-b8c0eb2cdc57',
    expectedRevision: 7,
    entryAgentId: 'first',
    agents: [{ id: 'first', name: 'Author', model: 'configured' }, { id: 'second', name: 'Reviewer' }],
    links: [{ fromAgentId: 'first', toAgentId: 'second', kind: 'consultation' }],
  };
  const keyedGraph = { ...change, revision: 8 };
  const client = await fixture(t, async (request, response) => {
    assert.equal(request.method, 'PUT');
    assert.equal(request.url, `/api/v1/kernel/projects/${projectId}/graph`);
    let body = '';
    for await (const chunk of request) body += chunk;
    assert.deepEqual(JSON.parse(body), change);
    response.end(JSON.stringify(keyedGraph));
  });

  assert.deepEqual(await client.saveGraph(projectId, change), keyedGraph);
});

test('reads the board belonging to the selected project', async (t) => {
  const board = { tasks: [{ id: 'task-from-server', status: 'accepted' }], cursor: `${projectId}:28` };
  const client = await fixture(t, (request, response) => {
    assert.equal(request.url, `/api/v1/kernel/projects/${projectId}/board`);
    response.end(JSON.stringify(board));
  });

  assert.deepEqual(await client.board(projectId), board);
});

test('reads acceptance from the selected project and run without changing state', async (t) => {
  const runId = 'c08f21b3-cdb3-49d5-9690-2be023623605';
  const acceptance = { criteria: [], patches: [], reports: [], rounds: [], admission: 'waiting' };
  const client = await fixture(t, (request, response) => {
    assert.equal(request.method, 'GET');
    assert.equal(request.url, `/api/v1/kernel/projects/${projectId}/runs/${runId}/acceptance`);
    response.end(JSON.stringify(acceptance));
  });

  assert.deepEqual(await client.acceptance(projectId, runId), acceptance);
});

test('reads, renames and versions the exact preset ID over the selected service', async (t) => {
  const calls = [];
  const client = await fixture(t, async (request, response) => {
    let body = '';
    for await (const chunk of request) body += chunk;
    calls.push([request.method, request.url, body ? JSON.parse(body) : undefined]);
    response.end(JSON.stringify({ id: 'artel', name: 'Пара', version: 1 }));
  });
  const configuration = { entryAgentId: null, agents: [], links: [] };

  await client.preset('artel', 1);
  await client.renamePreset('artel', 'Пара');
  await client.savePresetVersion('artel', { expectedVersion: 1, configuration });
  assert.deepEqual(calls, [
    ['GET', '/api/v1/kernel/presets/artel?version=1', undefined],
    ['PATCH', '/api/v1/kernel/presets/artel', { name: 'Пара' }],
    ['POST', '/api/v1/kernel/presets/artel/versions', { expectedVersion: 1, configuration }],
  ]);
});

test('previews and starts comparisons on the selected project', async (t) => {
  const calls = [];
  const comparisonId = 'c08f21b3-cdb3-49d5-9690-2be023623605';
  const client = await fixture(t, async (request, response) => {
    let body = '';
    for await (const chunk of request) body += chunk;
    calls.push([request.method, request.url, body ? JSON.parse(body) : undefined]);
    response.end(JSON.stringify({ id: comparisonId }));
  });
  const input = {
    commandId: 'compare',
    left: { presetId: 'artel', version: 1 },
    right: { presetId: 'specialists', version: 2 },
    scenario: { goal: 'Fix form', base: 'a'.repeat(40), standVersion: 'gh16-form-v1', criteria: [], initialContext: [] },
    perSide: { tokens: 1000 },
  };
  const path = '/api/v1/kernel/projects/' + projectId + '/comparisons';
  await client.comparisons(projectId);
  await client.previewComparison(projectId, input);
  await client.startComparison(projectId, input);
  await client.comparison(projectId, comparisonId);
  assert.deepEqual(calls, [
    ['GET', path, undefined],
    ['POST', path + '/preview', input],
    ['POST', path, input],
    ['GET', path + '/' + comparisonId, undefined],
  ]);
});

test('scopes observability to the selected run and query parameters', async (t) => {
  const runId = 'c08f21b3-cdb3-49d5-9690-2be023623605';
  const client = await fixture(t, (request, response) => {
    const url = new URL(request.url, 'http://127.0.0.1');
    assert.equal(url.pathname, '/api/v1/kernel/observability/summary');
    assert.equal(url.searchParams.get('projectId'), projectId);
    assert.equal(url.searchParams.get('runId'), runId);
    assert.equal(url.searchParams.get('connectionId'), 'fixture-connection');
    assert.equal(url.searchParams.has('token'), false);
    response.end(JSON.stringify({ summary: { calls: 2 } }));
  });

  assert.deepEqual(await client.usageSummary({ projectId, runId, connectionId: 'fixture-connection', token: 'ignored' }),
    { summary: { calls: 2 } });
});

test('reports the server state after one owner decision on the scoped command', async (t) => {
  const review = 'f7a4af74-63c5-4588-a2b9-9b9ba97ffb67';
  const client = await fixture(t, async (request, response) => {
    assert.equal(request.url, `/api/v1/kernel/projects/${projectId}/command-reviews/${review}/decision`);
    assert.equal(request.method, 'POST');
    let body = '';
    for await (const chunk of request) body += chunk;
    assert.deepEqual(JSON.parse(body), { approve: false });
    response.end(JSON.stringify({ id: review, state: 'executing' }));
  });

  assert.deepEqual(await client.decideCommand(projectId, review, false), { id: review, state: 'executing' });
});

test('memory source uses the server route in the current project and session', async (t) => {
  const sessionId = 'c0eff9fc-fca1-4376-8120-d7e92b90cf76';
  const finding = '01d687e4-438d-4c36-ab65-d3ba35778a4c';
  const client = await fixture(t, (request, response) => {
    assert.equal(request.url, `/api/v1/kernel/projects/${projectId}/sessions/${sessionId}/memory/${finding}/source`);
    response.end(JSON.stringify({ sessionId, message: { id: 'existing', text: 'Confirmed origin' } }));
  });

  assert.equal((await client.memorySource(projectId, sessionId, finding)).message.text, 'Confirmed origin');
});

test('reads the selected session work state without claiming work', async (t) => {
  const sessionId = 'selected-session';
  const client = await fixture(t, (request, response) => {
    assert.equal(request.method, 'GET');
    assert.equal(request.url, `/api/v1/kernel/projects/${projectId}/sessions/${sessionId}/work`);
    response.end(JSON.stringify({ sessionId, status: 'waiting', leaseId: null }));
  });
  assert.equal(typeof client.sessionWork, 'function');
  assert.equal((await client.sessionWork(projectId, sessionId)).status, 'waiting');
});

test('loads and revises owner budgets for the exact selected scope and handles an unset policy', async (t) => {
  const runId = 'c0eff9fc-fca1-4376-8120-d7e92b90cf76';
  const calls = [];
  const client = await fixture(t, async (request, response) => {
    let body = '';
    for await (const chunk of request) body += chunk;
    calls.push([request.method, request.url, body ? JSON.parse(body) : undefined]);
    if (request.method === 'GET' || request.url.endsWith('comparison-budget')) response.writeHead(204).end();
    else response.end(JSON.stringify({ version: 1 }));
  });
  assert.equal(await client.readBudget(projectId, runId), null);
  assert.deepEqual(await client.saveBudget(projectId, null, { expectedVersion: 0, tokenLimit: 700, moneyLimit: null }), { version: 1 });
  assert.equal(await client.registerComparisonBudget(projectId, runId), null);
  assert.deepEqual(calls, [
    ['GET', `/api/v1/kernel/gateway-usage/budget?projectId=${projectId}&runId=${runId}`, undefined],
    ['PUT', '/api/v1/kernel/gateway-usage/budget', { projectId, runId: null, expectedVersion: 0, tokenLimit: 700, moneyLimit: null }],
    ['PUT', '/api/v1/kernel/gateway-usage/comparison-budget', { projectId, runId }],
  ]);
});

test('distinguishes a missing capability on an older service from an empty owner queue', async (t) => {
  const client = await fixture(t, (_, response) => response.writeHead(404).end(JSON.stringify({status:404,error:'Not Found'})));
  await assert.rejects(client.commandReviews(projectId), /HTTP 404/);
});

test('saves templates and copies the previewed version to exactly the selected project', async (t) => {
  const calls = [];
  const client = await fixture(t, async (request, response) => {
    let body = '';
    for await (const chunk of request) body += chunk;
    calls.push([request.method, request.url, body ? JSON.parse(body) : undefined]);
    response.end(JSON.stringify({}));
  });
  const configuration = { name: 'Reviewer', instructions: 'Check the patch', permissions: ['read_goal'] };
  const selection = { templateId: 'reviewer', version: 3 };
  const add = { ...selection, expectedRevision: 7, commandId: 'copy-once' };
  const path = '/api/v1/kernel/projects/' + projectId;
  await client.listAgentTemplates();
  await client.createAgentTemplate(configuration);
  await client.editAgentTemplate('reviewer', { expectedVersion: 3, configuration });
  await client.previewAgentTemplate(projectId, selection);
  await client.addAgentTemplate(projectId, add);
  assert.throws(() => client.addAgentTemplate('../../foreign', add), /ID проекта/);
  assert.deepEqual(calls, [
    ['GET', '/api/v1/kernel/agent-templates', undefined],
    ['POST', '/api/v1/kernel/agent-templates', configuration],
    ['PUT', '/api/v1/kernel/agent-templates/reviewer', { expectedVersion: 3, configuration }],
    ['POST', path + '/agent-template-preview', selection],
    ['POST', path + '/agent-template', add],
  ]);
});

test('registers a project MCP URL and reads its exact tool catalog from the selected service', async (t) => {
  const endpoint = { id: 'notes', url: 'http://127.0.0.1:8809/mcp' };
  const path = `/api/v1/kernel/projects/${projectId}/mcp-servers`;
  const tools = [{ name: 'mcp_notes_find', description: 'Find a note' }];
  const client = await fixture(t, async (request, response) => {
    if (request.method === 'POST') {
      assert.equal(request.url, path);
      let body = '';
      for await (const chunk of request) body += chunk;
      assert.deepEqual(JSON.parse(body), endpoint);
      return response.end(JSON.stringify(tools));
    }
    assert.equal(request.method, 'GET');
    if (request.url === path) return response.end(JSON.stringify([endpoint]));
    assert.equal(request.url, path + '/notes/tools');
    response.end(JSON.stringify(tools));
  });
  assert.deepEqual(await client.registerMcpServer(projectId, endpoint), tools);
  assert.deepEqual(await client.listMcpServers(projectId), [endpoint]);
  assert.deepEqual(await client.discoverMcpTools(projectId, endpoint.id), tools);
});

test('reads and saves project documents using the authenticated selected service', async (t) => {
  const calls = [];
  const client = await fixture(t, async (request, response) => {
    let text = '';
    for await (const chunk of request) text += chunk;
    calls.push([request.method, request.url, text && JSON.parse(text)]);
    response.end('{}');
  });
  const edit = { expectedRevision: 'initial', skill: 'review-code', content: 'text' };
  const path = '/api/v1/kernel/projects/' + projectId;
  await client.documents(projectId);
  await client.document(projectId, null);
  await client.document(projectId, 'review-code');
  await client.saveDocument(projectId, edit);
  assert.deepEqual(calls, [
    ['GET', path + '/documents', ''],
    ['GET', path + '/document', ''],
    ['GET', path + '/document?skill=review-code', ''],
    ['PUT', path + '/document', edit],
  ]);
});

test('calendar connection IPC status strips secrets and redacts upstream errors', async t => {
  const calls = [];
  const replies = [
    Response.json({ connected: false, managedExternally: false, secret: 'private' }),
    Response.json({ connected: true, managedExternally: false, secret: 'private' }),
    Response.json({ message: 'private' }, { status: 403 }),
  ];
  t.mock.method(globalThis, 'fetch', async (url, options) => {
    calls.push({ url, options });
    return replies.shift();
  });
  const kernel = createKernelClient({ endpoint: async () => 'http://127.0.0.1:123', token: 'fixture' });
  assert.deepEqual(await kernel.calendarConnection(), { connected: false, managedExternally: false });
  const credentials = { clientId: 'id', clientSecret: 'secret', refreshToken: 'refresh' };
  assert.deepEqual(await kernel.saveCalendarConnection(credentials), { connected: true, managedExternally: false });
  assert.equal(calls[1].options.method, 'PUT');
  assert.equal(calls[1].url, 'http://127.0.0.1:123/api/v1/kernel/personal/calendar/connection');
  assert.deepEqual(JSON.parse(calls[1].options.body), credentials);
  await assert.rejects(kernel.saveCalendarConnection(credentials), error => !error.message.includes('private'));
});
