import { BaseEdge, MarkerType, Position, useInternalNode } from '@xyflow/react';
import type { Edge, EdgeProps, InternalNode, Node, XYPosition } from '@xyflow/react';
import type { AgentConnection } from './graph-connections';

// Match the card's CSS dimensions until React Flow measures wrapped names.
export const initialCardGeometry: Pick<Node, 'initialWidth' | 'initialHeight' | 'handles'> = {
  initialWidth: 166, initialHeight: 59,
  handles: [
    { type: 'target', position: Position.Top, x: 83, y: 0 },
    { type: 'source', position: Position.Bottom, x: 83, y: 59 },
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

function ConnectionEdge({ source, target, style, markerEnd }: EdgeProps) {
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
  const to = nodeBounds(targetNode);
  const start = borderPoint(from, to);
  const end = borderPoint(to, from);
  return <BaseEdge path={`M ${start.x},${start.y} L ${end.x},${end.y}`} style={style} markerEnd={markerEnd} />;
}

export const connectionEdgeTypes = { connection: ConnectionEdge };

export function connectionEdge(pair: AgentConnection, highlighted: boolean): Edge {
  const stroke = highlighted ? 'var(--accent)' : 'var(--edge)';
  return {
    id: pair.id, source: pair.source, target: pair.target, type: 'connection',
    markerEnd: pair.reciprocal ? undefined : { type: MarkerType.ArrowClosed, color: stroke },
    style: { stroke, strokeWidth: highlighted ? 2 : 1.5 },
  };
}
