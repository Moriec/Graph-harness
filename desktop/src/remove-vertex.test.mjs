import test from 'node:test';
import assert from 'node:assert/strict';
import { withoutVertex } from './remove-vertex.ts';

const graph = { revision: 3, entryAgentId: 'a', agents: ['a','b','c'].map(id => ({ id, name: id })),
  links: [['a','b'],['b','c'],['c','a']].map(([fromAgentId,toAgentId]) => ({fromAgentId,toAgentId})) };

test('removing a vertex preserves other agents and only their links', () => {
  const change = withoutVertex(graph, 'b', null);
  assert.deepEqual(change.agents, [graph.agents[0], graph.agents[2]]);
  assert.deepEqual(change.links, [graph.links[2]]);
  assert.equal(change.entryAgentId, 'a');
  assert.equal(graph.agents.length, 3);
});

test('removing the entry requires a remaining replacement, except for an empty graph', () => {
  for (const id of [null, 'a', 'unknown']) assert.throws(() => withoutVertex(graph, 'a', id));
  assert.equal(withoutVertex(graph, 'a', 'c').entryAgentId, 'c');
  assert.deepEqual(withoutVertex({ ...graph, agents: [graph.agents[0]], links: [] }, 'a', null),
    { agents: [], links: [], entryAgentId: null });
});
