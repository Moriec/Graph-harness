import test from 'node:test';
import assert from 'node:assert/strict';
import { agentConnections, connectAgents } from './graph-connections.ts';
import { browserRegression } from '../scripts/tests/browser-regression.mjs';

const link = (fromAgentId, toAgentId, ...permissions) => ({ fromAgentId, toAgentId, permissions });

test('creates mutual questions and grants additional rights only in the selected direction', () => {
  const unrelated = link('c', 'a', 'handoff');
  const existing = { ...link('b', 'a', 'task'), note: 'retained' };
  const before = [unrelated, existing];
  const saved = connectAgents(before, 'a', 'b');
  assert.deepEqual(saved, [unrelated, { ...existing, permissions: ['task', 'question'] }, link('a', 'b', 'question')]);
  assert.deepEqual(existing.permissions, ['task']);
  assert.equal(connectAgents(saved, 'b', 'a'), saved);
  assert.equal(connectAgents(saved, 'a', 'a'), saved);
  assert.deepEqual(connectAgents(saved, 'a', 'b', 'handoff'), [
    unrelated, { ...existing, permissions: ['task', 'question'] }, link('a', 'b', 'question', 'handoff'),
  ]);
});

test('groups opposite directions by endpoint pair without rewriting distinct grants', () => {
  const links = [link('b', 'a', 'task'), link('a', 'b', 'question'), link('b', 'a', 'question'), link('b', 'c', 'handoff')];
  const [mutual, directed] = agentConnections(links);
  assert.equal(mutual.reciprocal, true);
  assert.deepEqual(mutual.directions, links.slice(0, 3));
  assert.equal(directed.reciprocal, false);
  assert.deepEqual([directed.source, directed.target], ['b', 'c']);
  assert.equal(connectAgents(links, 'b', 'a'), links);
});

browserRegression('connects cards and keeps directed and reciprocal edges distinct in editor and preset', 'graph-connections.html');
