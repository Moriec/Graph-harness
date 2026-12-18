import type { KernelGraph } from './project-api';

function linkCost(dx: number, dy: number) {
  // A long straight link can look like several unrelated short ones.
  const span = Math.max(dx, dy);
  return dx * dx + dy * dy + (span <= 1 ? 0 : dx === 0 || dy === 0 ? 14 : 6);
}

// Fill a bounded grid from the entry agent outwards. Place each new neighbor
// near already placed peers. Only the initial view uses this heuristic.
function densePositions(adjacency: Map<string, Set<string>>, entry: string) {
  const count = adjacency.size;
  const columns = count <= 20 ? 5 : Math.round(Math.sqrt(count * 0.9));
  const rows = Math.ceil(count / columns);
  const cells = Array.from({length: rows * columns}, (_, i) => ({
    x: i % columns - Math.floor(columns / 2),
    y: Math.floor(i / columns) - Math.floor(rows / 2),
  }));
  const positions = new Map<string, {x:number; y:number}>();
  const queue = new Set<string>();
  for (const root of [entry, ...adjacency.keys()]) {
    if (positions.has(root)) continue;
    queue.add(root);
    for (const id of queue) {
      const peers = [...adjacency.get(id)!].flatMap(key => positions.get(key) ?? []);
      let best = 0;
      let cost = Infinity;
      cells.forEach(({x,y}, index) => {
        let score = (x*x + y*y) * 0.03;
        for (const p of peers) score += linkCost(Math.abs(x - p.x), Math.abs(y - p.y));
        if (score < cost) { cost = score; best = index; }
      });
      positions.set(id, cells.splice(best, 1)[0]);
      for (const peer of adjacency.get(id)!) if (!positions.has(peer)) queue.add(peer);
    }
    queue.clear();
  }
  // A greedy traversal can strand the last branch on the opposite side.
  // Exchange cells only if this reduces the total cost of incident links.
  const movable = [...positions.keys()].filter(id => id !== entry);
  function cost(id: string, except: string, at: {x:number; y:number}) {
    let total = 0;
    for (const peer of adjacency.get(id)!) {
      if (peer === except) continue;
      const p = positions.get(peer)!;
      total += linkCost(Math.abs(at.x - p.x), Math.abs(at.y - p.y));
    }
    return total;
  }
  for (let pass = 0; pass < 3; pass++) {
    let changed = false;
    for (const [i, a] of movable.entries()) {
      for (let j = i + 1; j < movable.length; j++) {
        const b = movable[j];
        const left = positions.get(a)!, right = positions.get(b)!;
        if (cost(a,b,right) + cost(b,a,left) >= cost(a,b,left) + cost(b,a,right)) continue;
        positions.set(a, right);
        positions.set(b, left);
        changed = true;
      }
    }
    if (!changed) break;
  }
  for (const p of positions.values()) { p.x *= 288; p.y *= count <= 15 ? 186 : 137; }
  return positions;
}

// Position unplaced agents only. The first visit must never cause layout writes.
export function initialPositions(graph: KernelGraph) {
  const adjacency = new Map(graph.agents.map((agent) => [agent.id, new Set<string>()]));
  for (const { fromAgentId: from, toAgentId: to } of graph.links) {
    if (!adjacency.has(from) || !adjacency.has(to) || from === to) continue;
    adjacency.get(from)!.add(to);
    adjacency.get(to)!.add(from);
  }
  const positions = new Map<string, { x: number; y: number }>();
  const root = graph.entryAgentId;
  if (adjacency.size >= 15 && adjacency.size <= 120 && root && adjacency.has(root)) {
    return densePositions(adjacency, root);
  }
  const columns = new Map<number, string[]>();
  if (root && adjacency.has(root)) {
    const queue = [{ id: root, column: 0 }];
    const seen = new Set([root]);
    let branch = 0;
    for (const { id, column } of queue) {
      const row = columns.get(column) ?? [];
      row.push(id);
      columns.set(column, row);
      for (const next of adjacency.get(id)!) {
        if (seen.has(next)) continue;
        seen.add(next);
        // Keep the first subtree on its own side when the entry has three branches.
        const direction = !column && adjacency.get(root)!.size === 3 ? (branch === 0 ? -1 : 1) : branch % 2 ? 1 : -1;
        if (!column) branch++;
        queue.push({ id: next, column: column + (Math.sign(column) || direction) });
      }
    }
  }

  const limit = Math.ceil(Math.sqrt(graph.agents.length));
  if (
    columns.size > 1 &&
    columns.size <= 2 * limit &&
    [...columns.values()].every((group) => group.length <= 3 * limit)
  ) {
    // Expand dense levels outwards without moving the root or mixing branches.
    const maxRows = Math.max(6, Math.ceil(limit * 1.25));
    positions.set(root!, { x: 0, y: 0 });
    for (const side of [-1, 1]) {
      let x = 0;
      for (let depth = 1; columns.has(depth * side); depth++) {
        const group = columns.get(depth * side)!;
        const width = Math.ceil(group.length / maxRows);
        const rows = Math.ceil(group.length / width);
        for (let offset = 0; offset < group.length; offset += rows) {
          x += side * 292;
          const part = group.slice(offset, offset + rows);
          part.forEach((id, row) => positions.set(id, { x, y: (row - (part.length - 1) / 2) * 148 }));
        }
      }
    }
  }
  const bottom = positions.size ? Math.max(...[...positions.values()].map((point) => point.y)) + 170 : 0;
  let index = 0;
  for (const { id } of graph.agents) {
    if (positions.has(id)) continue;
    positions.set(id, { x: (index % limit) * 276, y: bottom + Math.floor(index / limit) * 144 });
    index++;
  }
  return positions;
}
