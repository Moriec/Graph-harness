CREATE TABLE IF NOT EXISTS project_connection_grants (
    project_id TEXT NOT NULL REFERENCES projects(id) ON DELETE CASCADE,
    connection_id TEXT NOT NULL,
    PRIMARY KEY (project_id, connection_id)
);
