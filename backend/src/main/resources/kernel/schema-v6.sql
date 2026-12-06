CREATE TABLE builtin_preset_heads (
    preset_id TEXT PRIMARY KEY REFERENCES graph_presets(id),
    version INTEGER NOT NULL
);

CREATE TABLE builtin_preset_members (
    preset_id TEXT NOT NULL REFERENCES graph_presets(id),
    agent_id TEXT NOT NULL,
    template_id TEXT NOT NULL UNIQUE REFERENCES agent_templates(id) ON DELETE CASCADE,
    effort TEXT NOT NULL,
    PRIMARY KEY (preset_id, agent_id)
);
