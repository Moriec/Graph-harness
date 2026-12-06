CREATE TABLE agent_templates (
    id TEXT PRIMARY KEY,
    version INTEGER NOT NULL,
    configuration TEXT NOT NULL
);
CREATE TABLE agent_template_copies (
    project_id TEXT NOT NULL REFERENCES projects(id),
    agent_id TEXT NOT NULL,
    PRIMARY KEY (project_id, agent_id)
);
