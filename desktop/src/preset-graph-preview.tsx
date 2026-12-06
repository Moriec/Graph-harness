import { useMemo } from 'react';
import { Background, Controls, ReactFlow } from '@xyflow/react';
import type { Node } from '@xyflow/react';
import { agentConnections } from './graph-connections';
import { connectionEdge, connectionEdgeTypes, initialCardGeometry } from './connection-edges';
import type { PresetConfiguration } from './project-api';

export function PresetGraphPreview({ graph }: { graph: PresetConfiguration }) {
  const { agents, links, entryAgentId } = graph;
  const nodes = useMemo<Node[]>(() => agents.map((agent, index) => {
    const angle = 2 * Math.PI * index / agents.length;
    const radius = Math.max(130, agents.length * 38);
    return {
      ...initialCardGeometry, id: agent.id,
      data: { label: <span title={agent.instructions || agent.name}>{agent.name}
        {agent.id === entryAgentId && <small>Начало разговора</small>}</span> },
      className: 'graph-agent',
      position: { x: -radius * Math.cos(angle), y: radius * Math.sin(angle) },
    };
  }), [agents, entryAgentId]);
  const edges = agentConnections(links).map(pair => connectionEdge(pair, true));
  return <section aria-label="Граф пресета" className="preset-preview">
    <h4>Граф пресета</h4>
    {nodes.length ? <div className="graph-canvas preset-canvas">
      <ReactFlow key={JSON.stringify([nodes.map(node => node.id), entryAgentId])}
        nodes={nodes} edges={edges} edgeTypes={connectionEdgeTypes} fitView fitViewOptions={{ padding: 0.18, maxZoom: 1.15 }}
        minZoom={0.05} nodesConnectable={false} nodesDraggable={false} elementsSelectable={false}
        deleteKeyCode={null} zoomOnScroll={false} className="dark">
        <Background gap={20} /><Controls showInteractive={false} />
      </ReactFlow>
    </div> : <p>Пустой граф</p>}
  </section>;
}
