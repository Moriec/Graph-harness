import { browserRegression } from '../scripts/tests/browser-regression.mjs';
import test from 'node:test';
import assert from 'node:assert/strict';
import { delegationTeam, singleDevelopers } from './delegation-api.ts';

browserRegression('delegates from the work form and restores the verified patch and failure', 'delegation.html');
browserRegression('wraps review feedback and keeps code scrolling inside the narrow run panel', 'delegation-layout.html');
browserRegression('restores collective responses and only presents the bound tester approval', 'collective-work.html');

const route = { connectionId: 'connection', model: 'model' };
const agent = (id, permissions) => ({ id, name: id, route, permissions });
const handoff = (fromAgentId, toAgentId, permission = 'handoff') => ({ fromAgentId, toAgentId, permissions: [permission] });
const dev = ['file_read', 'file_edit'], review = ['file_read', 'review'];

test('chooses a complete directed path in a custom graph, including separate role sessions', () => {
  const graph = { entryAgentId: 'front', agents: [
    agent('front', dev), agent('writer1', dev), agent('reader', review), agent('writer2', dev),
  ], links: [handoff('front', 'writer1'), handoff('reader', 'writer1'), handoff('writer1', 'reader', 'question'),
    handoff('front', 'writer2'), handoff('writer2', 'reader')] };
  const team = delegationTeam(graph, '', '');
  assert.deepEqual([team.dispatcher.id, team.developer.id, team.tester.id], ['front', 'writer2', 'reader']);
  assert.equal(team.preferred, true);
  assert.deepEqual(team.problems, []);
  assert.match(delegationTeam(graph, 'writer1', 'reader').problems.join(' '), /writer1.*→.*reader/);
});

test('keeps named specialists selected when a different agent has broader file grants', () => {
  const graph = { entryAgentId: 'in', agents: [
    agent('in', []), agent('other', [...dev, 'review']),
    { ...agent('v2', review), name: 'Тестировщик', fileRoots: ['src'] },
    { ...agent('v1', dev), name: 'Разработчик', fileRoots: [] },
  ], links: [handoff('in', 'v1'), handoff('in', 'other'), handoff('v1', 'v2'), handoff('v1', 'other')] };
  const team = delegationTeam(graph, '', '');
  assert.deepEqual([team.developer.id, team.tester.id], ['v1', 'v2']);
  assert.equal(team.preferred, true);
  assert.match(team.problems.join(' '), /Разработчик.*изменение/);
  assert.match(team.problems.join(' '), /Тестировщик.*всего проекта/);
  assert.deepEqual(singleDevelopers(graph.agents).map(agent => agent.id), ['other']);
  graph.agents[2].fileRoots = ['.'];
  graph.agents[3].fileRoots = ['src'];
  assert.deepEqual(delegationTeam(graph, '', '').problems, []);
});
