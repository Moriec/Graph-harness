import { Background, Controls, MarkerType, Position, ReactFlow } from '@xyflow/react';
import type { Edge, Node } from '@xyflow/react';
import type { PresetConfiguration } from './project-api';

export function PresetGraphPreview({ graph }: { graph: PresetConfiguration }) {
  const { agents, links, entryAgentId } = graph;
  const nodes: Node[] = agents.map((agent, index) => {
    const angle = 2 * Math.PI * index / agents.length;
    const radius = Math.max(130, agents.length * 38);
    return {
      id: agent.id,
      data: { label: <span title={agent.instructions || agent.name}>{agent.name}
        {agent.id === entryAgentId && <small>Начало разговора</small>}</span> },
      className: 'graph-agent',
      position: { x: -radius * Math.cos(angle), y: radius * Math.sin(angle) },
      sourcePosition: Position.Right, targetPosition: Position.Left,
    };
  });
  const arrows = { type: MarkerType.ArrowClosed, color: 'var(--accent)' };
  const edges: Edge[] = links.map(({ fromAgentId, toAgentId }, i) => ({
    id: String(i), source: fromAgentId, target: toAgentId, markerEnd: arrows,
    style: { stroke: 'var(--accent)', strokeWidth: 2 },
  }));
  return <section aria-label="Граф пресета" className="preset-preview">
    <h4>Граф пресета</h4>
    {nodes.length ? <div className="graph-canvas preset-canvas">
      <ReactFlow key={JSON.stringify([nodes.map(node => node.id), entryAgentId])}
        nodes={nodes} edges={edges} fitView fitViewOptions={{ padding: 0.18, maxZoom: 1.15 }}
        minZoom={0.05} nodesConnectable={false} nodesDraggable={false} elementsSelectable={false}
        deleteKeyCode={null} zoomOnScroll={false} className="dark">
        <Background gap={20} /><Controls showInteractive={false} />
      </ReactFlow>
    </div> : <p>Пустой граф</p>}
  </section>;
}
