CREATE TABLE IF NOT EXISTS detached_projects (
    project_id TEXT PRIMARY KEY NOT NULL REFERENCES projects(id)
);

CREATE VIEW IF NOT EXISTS active_projects AS
SELECT p.rowid AS registration_order, p.id, p.kind, p.directory, p.content FROM projects p
WHERE NOT EXISTS (SELECT 1 FROM detached_projects d WHERE d.project_id=p.id);
