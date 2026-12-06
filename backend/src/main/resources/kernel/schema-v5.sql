CREATE TABLE IF NOT EXISTS project_mcp_servers (
    project_id TEXT NOT NULL REFERENCES projects(id),
    id TEXT NOT NULL,
    url TEXT NOT NULL,
    PRIMARY KEY (project_id, id)
);
