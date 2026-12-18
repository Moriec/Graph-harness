import { BaseEdge, MarkerType, Position, useInternalNode } from '@xyflow/react';
import type { Edge, EdgeProps, InternalNode, Node, XYPosition } from '@xyflow/react';
import type { AgentConnection } from './graph-connections';

// Match the card's CSS dimensions until React Flow measures wrapped names.
export const initialCardGeometry: Pick<Node, 'initialWidth' | 'initialHeight' | 'handles'> = {
  initialWidth: 210, initialHeight: 80,
  handles: [
    { type: 'target', position: Position.Top, x: 105, y: 0 },
    { type: 'source', position: Position.Bottom, x: 105, y: 80 },
  ],
};

// Draw along the line between node centers and end at each card's border.
function nodeBounds(node: InternalNode) {
  const { x, y } = node.internals.positionAbsolute;
  const halfWidth = (node.measured.width ?? node.initialWidth ?? 0) / 2;
  const halfHeight = (node.measured.height ?? node.initialHeight ?? 0) / 2;
  return { x: x + halfWidth, y: y + halfHeight, halfWidth, halfHeight };
}

function borderPoint(node: ReturnType<typeof nodeBounds>, toward: XYPosition) {
  const dx = toward.x - node.x;
  const dy = toward.y - node.y;
  const scale = Math.max(Math.abs(dx) / node.halfWidth, Math.abs(dy) / node.halfHeight);
  return scale > 0 ? { x: node.x + dx / scale, y: node.y + dy / scale } : node;
}

// Use the gap between rows or columns when a straight line would run
// through the next card on the grid. Recompute from actual bounds on drag.
function connectionPath(from: ReturnType<typeof nodeBounds>, to: ReturnType<typeof nodeBounds>) {
  const dx = to.x - from.x, dy = to.y - from.y;
  if (Math.abs(dy) < 12 && Math.abs(dx) >= 500) {
    const x = from.x + Math.sign(dx) * 62, end = to.x - Math.sign(dx) * 62;
    const top = from.y - from.halfHeight, bottom = to.y - to.halfHeight;
    const lane = Math.min(top, bottom) - 25;
    const r = Math.sign(dx) * 25;
    return `M ${x},${top} Q ${x},${lane} ${x+r},${lane} H ${end-r} Q ${end},${lane} ${end},${bottom}`;
  }
  if (Math.abs(dx) < 12 && Math.abs(dy) >= 250) {
    const y = from.y + Math.sign(dy) * 14, end = to.y - Math.sign(dy) * 14;
    const left = from.x + from.halfWidth, right = to.x + to.halfWidth;
    const lane = Math.max(left, right) + 35;
    const r = Math.sign(dy) * 35;
    return `M ${left},${y} Q ${lane},${y} ${lane},${y+r} V ${end-r} Q ${lane},${end} ${right},${end}`;
  }
  const sign = Math.sign(dx);
  const side = Math.abs(dx) > from.halfWidth + to.halfWidth + 32;
  const start = side ? { x: from.x + sign * from.halfWidth, y: from.y } : borderPoint(from, to);
  const end = side ? { x: to.x - sign * to.halfWidth, y: to.y } : borderPoint(to, from);
  const middle = (start.x + end.x) / 2;
  return Math.abs(start.x - end.x) < 20
    ? `M ${start.x},${start.y} L ${end.x},${end.y}`
    : `M ${start.x},${start.y} C ${middle},${start.y} ${middle},${end.y} ${end.x},${end.y}`;
}

function ConnectionEdge({ source, target, style, markerStart, markerEnd }: EdgeProps) {
  const sourceNode = useInternalNode(source);
  const targetNode = useInternalNode(target);
  if (!sourceNode || !targetNode) return null;
  const from = nodeBounds(sourceNode);
  if (source === target) {
    const x = from.x + from.halfWidth;
    const y = from.y;
    return <BaseEdge path={`M ${x},${y - 10} C ${x + 48},${y - 42} ${x + 48},${y + 42} ${x},${y + 10}`}
      style={style} markerEnd={markerEnd} />;
  }
  const path = connectionPath(from, nodeBounds(targetNode));
  return <BaseEdge path={path} interactionWidth={22} style={style} markerStart={markerStart} markerEnd={markerEnd} />;
}

export const connectionEdgeTypes = { connection: ConnectionEdge };

export function connectionEdge(pair: AgentConnection, highlighted: boolean): Edge {
  const stroke = highlighted ? 'var(--focus)' : 'var(--edge)';
  return {
    id: pair.id, source: pair.source, target: pair.target, type: 'connection', selectable: false, focusable: false,
    markerStart: pair.reciprocal ? { type: MarkerType.ArrowClosed, color: stroke, orient: "auto-start-reverse" } : undefined,
    markerEnd: { type: MarkerType.ArrowClosed, color: stroke },
    style: { stroke, strokeWidth: highlighted ? 2.2 : 1.6 },
  };
}
