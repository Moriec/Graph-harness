import test from 'node:test';
import assert from 'node:assert/strict';
import { initialPositions } from './graph-layout.ts';

test('initial positions are deterministic and distinct for disconnected, cyclic and large graphs', () => {
  for (const size of [0, 1, 15, 30, 50]) {
    const agents = Array.from({ length: size }, (_, i) => ({ id: String(i) }));
    const links = agents
      .slice(1, -1)
      .map(({ id }, i) => ({ fromAgentId: String(Math.floor(i / 3)), toAgentId: id }));
    links.push({ fromAgentId: '2', toAgentId: '0' }, { fromAgentId: '1', toAgentId: '1' });
    const graph = { agents, links, entryAgentId: agents[0]?.id };
    const positions = initialPositions(graph);
    assert.deepEqual(initialPositions(graph), positions);
    if (size >= 30) {
      const points = [...positions.values()];
      assert.ok(Math.max(...points.map(p => p.y)) - Math.min(...points.map(p => p.y)) <= 7 * 137);
      assert.equal(new Set(points.map(p => p.x)).size, size === 30 ? 5 : 7);
      assert.deepEqual(positions.get('0'), { x: 0, y: 0 });
    }
    assert.equal(new Set([...positions.values()].map((point) => JSON.stringify(point))).size, size);
  }
});
