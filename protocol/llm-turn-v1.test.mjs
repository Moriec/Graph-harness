import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import test from 'node:test';

const example = JSON.parse(await readFile(new URL('./llm-turn-v1.examples.json', import.meta.url), 'utf8'));
const [first, next] = example.steps;

// Scripted conversation, not an implementation of the gateway. The provider double
// expects a private item as well as the dialog the kernel is allowed to see.
function scriptedGateway(policies = example.budgetPolicies) {
  const records = new Map();
  const continuations = new Map();
  const vendorCalls = [];

  function complete(request) {
    const saved = records.get(request.requestId);
    if (saved) {
      assert.deepEqual(request, saved.request, 'id_conflict');
      return saved.reply;
    }

    for (const runId of [null, request.scope.runId]) {
      const policy = policies.find(item => item.projectId === request.scope.projectId && item.runId === runId);
      assert.ok(policy, 'budget_policy_missing');
      // These fixtures have no price and only exercise an explicitly unlimited money budget.
      assert.equal(policy.moneyLimit, null, 'budget_unverifiable');
    }

    const vendorInput = [];
    for (const message of request.messages) {
      if (message.role === 'assistant' && message.continuationRef) {
        const item = continuations.get(message.continuationRef);
        assert.ok(item, 'continuation_unavailable');
        assert.deepEqual(request.scope, item.scope, 'continuation_unavailable');
        assert.deepEqual(request.route, item.route, 'continuation_unavailable');
        assert.deepEqual(message, item.message, 'continuation_unavailable');
        vendorInput.push(item.vendorItem);
      }
      const {continuationRef, ...visible} = message;
      vendorInput.push(visible);
    }

    const step = vendorCalls.length === 0 ? first : next;
    assert.deepEqual(request, step.request);
    if (step === next) {
      assert.deepEqual(vendorInput[2], {type: 'provider_private', value: 'sample-reasoning-item'});
      assert.equal(vendorInput.at(-1).callId, vendorInput.at(-2).toolCalls[0].callId);
    }
    vendorCalls.push(vendorInput);

    const message = step.reply.message;
    if (message.continuationRef) {
      continuations.set(message.continuationRef, {
        scope: structuredClone(request.scope), route: structuredClone(request.route),
        message: structuredClone(message), vendorItem: {type: 'provider_private', value: 'sample-reasoning-item'},
      });
    }
    records.set(request.requestId, {request: structuredClone(request), reply: step.reply});
    return step.reply;
  }
  return {complete, vendorCalls, continuations};
}

test('two model turns share a session and one local tool result', () => {
  const gateway = scriptedGateway();
  const assistant = gateway.complete(first.request).message;
  assert.deepEqual(assistant.toolCalls, [{callId: 'call-1', name: 'list_peers', arguments: {}}]);
  const result = {
    role: 'tool', callId: assistant.toolCalls[0].callId, status: 'ok',
    content: JSON.stringify([{agentId: 'tester', name: 'Тестировщик'}]),
  };
  const followup = {...next.request, messages: [...first.request.messages, assistant, result]};
  assert.deepEqual(gateway.complete(followup), next.reply);
  assert.deepEqual(next.reply.message.toolCalls, []);
  assert.equal(gateway.vendorCalls.length, 2);
  assert.equal(first.reply.telemetry.usage.cachedInputTokens, 20);
  assert.equal(next.reply.telemetry.usage.cachedInputTokens, null);
});

test('retry of the same delivered request replays the response', () => {
  const gateway = scriptedGateway();
  const original = gateway.complete(first.request);
  assert.deepEqual(gateway.complete(structuredClone(first.request)), original);
  assert.throws(() => gateway.complete({...first.request, maxOutputTokens: 1}), /id_conflict/);
  assert.equal(gateway.vendorCalls.length, 1);
});

test('unknown, modified or foreign continuation is rejected before dispatch', () => {
  const otherProject = example.budgetPolicies.map(policy => ({...policy, projectId: 'other-project'}));
  const gateway = scriptedGateway([...example.budgetPolicies, ...otherProject]);
  gateway.complete(first.request);
  const tampered = structuredClone(next.request);
  tampered.messages[2].text = 'Changed';
  for (const request of [
    tampered,
    {...next.request, scope: {...next.request.scope, projectId: 'other-project'}},
    {...next.request, scope: {...next.request.scope, sessionId: 'other-session'}},
    {...next.request, route: {...next.request.route, model: 'other-model'}},
  ]) {
    assert.throws(() => gateway.complete(request), /continuation_unavailable/);
  }
  gateway.continuations.clear();
  assert.throws(() => gateway.complete(next.request), /continuation_unavailable/);
  assert.equal(gateway.vendorCalls.length, 1);
});

test('missing policy and unpriced money cap stop the sample before dispatch', () => {
  const [project, run] = example.budgetPolicies;
  const cases = [
    {policies: [project], expected: 'budget_policy_missing'},
    {policies: [run], expected: 'budget_policy_missing'},
    {policies: [project, {...run, moneyLimit: {currency: 'USD', amountMicros: 5000}}], expected: 'budget_unverifiable'},
  ];
  for (const {policies, expected} of cases) {
    const gateway = scriptedGateway(policies);
    assert.throws(() => gateway.complete(first.request), new RegExp(expected));
    assert.equal(gateway.vendorCalls.length, 0);
    const error = example.errorExamples.find(item => item.body.code === expected);
    assert.equal(error.httpStatus, 409);
    assert.equal(error.body.dispatch, 'not_sent');
  }
});
